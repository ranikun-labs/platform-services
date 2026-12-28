package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link CredentialPort}의 DynamoDB 구현(YOU-CORE 항목 6). 계약 §3.10 보충 자격증명 확인.
 *
 * <p>읽기는 ConsistentRead GetItem 정확히 3회(로그인 ID, 자격증명, 실패 카운터)다. 없는 로그인 ID도 같은 3회를 하고,
 * 자격증명 자리는 더미 계정으로 읽는다. {@code matches}는 모든 분기에서 정확히 1회다.
 *
 * <p>계정별 연속 실패 제한(RPL-446): 시도 1회를 bcrypt 전에 조건부 쓰기로 예약한다. 카운터가 읽은 값과 같을 때만 1 증가시키는
 * CAS라서 동시 요청이 몇 건이든 잠금 전에 bcrypt까지 가는 시도는 한도(limit)를 넘지 못한다. 한도에 닿는 예약은 같은 쓰기에서
 * {@code lockedUntil}도 정한다. 잠금 중이거나 예약이 끝까지 어긋나면 bcrypt는 더미로 1회 돌리고 같은 401을 준다.
 * 잠금 만료 뒤 첫 예약은 카운터를 1부터 다시 센다. 로그인이 성공하면 카운터를 0으로 되돌린다.
 *
 * <p>없는 로그인 ID의 카운터는 이메일 인덱스 HMAC 키를 도메인 접두("devai-loginfail-anon")로 나눠 HMAC한 행에 둔다. 모든 인스턴스가
 * 같은 설정 비밀에서 같은 키를 얻으므로, 없는 ID와 있는 계정이 같은 방식으로 경쟁하고 잠긴다. 평문 로그인 ID는 키·로그에 쓰지 않는다.
 * 쓰기 충돌이 {@link #MAX_RESERVE_ATTEMPTS}회 넘게 나면 예약하지 않고 저장소 장애(503)로 끝낸다. 우회하지 않는다.
 *
 * <p>ACTIVE 확인은 여기서 하지 않는다. Use Case가 ConsistentRead로 account-status를 읽어 판정한다.
 */
public class DynamoCredentialAdapter implements CredentialPort {

    /** 자격증명 행의 정렬 키와 버전 속성. 버전이 없는 기존 행은 0으로 본다(부록 P.5). */
    static final String CREDENTIAL_SK = "CRED#PASSWORD";
    static final String VERSION = "credentialRevision";
    static final int MAX_LOGIN_ID_LENGTH = 255;
    static final int MAX_PASSWORD_BYTES = 72;
    /** 실패 카운터 행의 정렬 키. 계정 행(pk = ACCT#id) 옆에 둔다. */
    static final String FAILURE_SK = "LOGINFAIL";
    /** 없는 로그인 ID의 카운터 행 pk 접두. 뒤에는 프로세스 키로 HMAC한 값이 붙는다. */
    static final String ANON_FAILURE_PREFIX = "LOGINFAIL-ANON#";
    /** 실패 카운터 행 TTL(마지막 기록 뒤 1일, 잠금이 더 길면 잠금 해제 뒤 1일). */
    static final long FAILURE_ROW_TTL_SECONDS = 86_400;
    /** 잠금 시간 상한. 이보다 길면 TTL이 잠금보다 먼저 지워 해제 판정이 된다(MINOR-1). */
    public static final long MAX_LOCKOUT_SECONDS = 86_400;
    /** 예약 조건부 쓰기 재시도 상한. 넘으면 예약하지 않고 장애로 끝낸다. */
    static final int MAX_RESERVE_ATTEMPTS = 5;
    /** 계정이 없을 때 자격증명을 읽을 자리 계정. 실제 계정과 겹치지 않도록 무작위로 만든다. */
    private static final UUID DUMMY_ACCOUNT = SecureTokenGenerator.uuidV4();

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final PasswordEncoder encoder;
    private final String dummyHash;
    private final Clock clock;
    private final int failureLimit;
    private final long lockoutSeconds;
    /** 없는 로그인 ID 카운터 키의 출처(이메일 인덱스 HMAC 키). 없으면 생성자가 거부한다(fail-closed). */
    private final EmailIndexKeyProvider anonymousKeys;
    /** 이메일 로그인의 EMAIL# 키 출처. null이면 이메일 로그인은 모두 거부한다. */
    private final EmailIndexKeyer emailIndex;

    /**
     * @param encoder 운영에서는 cost 10 BCrypt를 넣는다. 더미 해시도 같은 encoder로 만들어 비용을 맞춘다.
     * @param failureLimit 연속 실패 상한(기본 10). 1 이상이어야 한다. 0이면 제한이 없어 우회 경로가 되므로 거부한다.
     * @param lockoutSeconds 상한에 닿은 뒤 잠금 시간(기본 900). 1 이상 {@link #MAX_LOCKOUT_SECONDS} 이하여야 한다.
     * @param anonymousKeys 없는 로그인 ID 카운터 키의 출처. 인스턴스 사이에 같은 값이어야 한다(무작위 키 대체 금지).
     */
    public DynamoCredentialAdapter(DynamoDbClient dynamo, String identityTable, PasswordEncoder encoder,
                                   Clock clock, int failureLimit, long lockoutSeconds,
                                   EmailIndexKeyProvider anonymousKeys) {
        this(dynamo, identityTable, encoder, clock, failureLimit, lockoutSeconds, anonymousKeys, null);
    }

    /**
     * @param emailIndex 이메일 소유 행(EMAIL#) 키의 출처. null이면 이메일 로그인({@link #verifyEmail})을 모두 거부한다(RPL-673).
     */
    public DynamoCredentialAdapter(DynamoDbClient dynamo, String identityTable, PasswordEncoder encoder,
                                   Clock clock, int failureLimit, long lockoutSeconds,
                                   EmailIndexKeyProvider anonymousKeys, EmailIndexKeyer emailIndex) {
        this.emailIndex = emailIndex;
        this.dynamo = Objects.requireNonNull(dynamo);
        this.anonymousKeys = Objects.requireNonNull(anonymousKeys, "anonymous counter key source is required");
        this.identityTable = Objects.requireNonNull(identityTable);
        this.encoder = Objects.requireNonNull(encoder);
        this.clock = Objects.requireNonNull(clock);
        if (failureLimit < 1) {
            throw new IllegalArgumentException("login failure limit must be positive");
        }
        if (lockoutSeconds < 1 || lockoutSeconds > MAX_LOCKOUT_SECONDS) {
            throw new IllegalArgumentException("login lockout seconds must be between 1 and " + MAX_LOCKOUT_SECONDS);
        }
        this.failureLimit = failureLimit;
        this.lockoutSeconds = lockoutSeconds;
        this.dummyHash = encoder.encode(SecureTokenGenerator.urlToken());
    }

    @Override
    public AuthenticatedIdentity authenticate(String loginId, String password) throws InvalidCredentialsException {
        AuthenticatedIdentity identity = verify(loginId, password);
        loginCompleted(identity);
        return identity;
    }

    @Override
    public void loginCompleted(AuthenticatedIdentity identity) {
        resetFailures("ACCT#" + identity.accountId(), clock.instant().getEpochSecond());
    }

    /** 예약한 시도를 되돌리지 않는다. 로그인이 끝까지 성공하면 호출자가 {@link #loginCompleted}로 되돌린다. */
    @Override
    public AuthenticatedIdentity verify(String loginId, String password) throws InvalidCredentialsException {
        if (!wellFormed(loginId, password)) {
            throw new InvalidCredentialsException();
        }
        Map<String, AttributeValue> login = getItem("LOGIN#" + loginId, "OWNER");
        boolean known = !login.isEmpty();
        UUID candidate = known ? parseAccountId(login) : null;
        Map<String, AttributeValue> credential = getItem("ACCT#" + (known ? candidate : DUMMY_ACCOUNT), CREDENTIAL_SK);
        // 키는 계정 존재 여부와 무관하게 항상 읽는다. 키 장애가 없는 ID에만 나면 응답으로 계정 존재가 드러난다(MINOR-4).
        String anonymousPk = ANON_FAILURE_PREFIX + anonymousId(loginId);
        String counterPk = known ? "ACCT#" + candidate : anonymousPk;

        boolean matched = known && !credential.isEmpty() && loginId.equals(optionalString(credential, "loginId"));
        String hash = matched ? requiredString(credential, "passwordHash") : dummyHash;
        long now = clock.instant().getEpochSecond();

        // bcrypt 전에 시도를 예약한다. 잠금 중이면 같은 비용의 더미 비교 뒤 같은 401이다.
        if (!reserve(counterPk, now)) {
            encoder.matches(password, dummyHash);
            throw new InvalidCredentialsException();
        }
        boolean passwordOk = encoder.matches(password, hash);
        if (matched && passwordOk) {
            return new AuthenticatedIdentity(candidate, loginId, numberOrZero(credential, VERSION));
        }
        // 여기서는 기록하지 않는다. 실패 로그는 Use Case가 이유 구분 없이 한 곳에서 남긴다(RPL-627).
        throw new InvalidCredentialsException();
    }

    /**
     * 이메일 로그인(RPL-673). 이메일 소유 행(EMAIL#, OWNER)을 찾고, verifiedAt이 있고 계정의 현재 이메일과 같을 때만
     * 그 계정의 비밀번호 행과 비교한다. 자격 비교는 계정 ID 기준이며, 실패 카운터는 아이디 로그인과 같은 계정 행을 쓴다.
     * 찾지 못한 경우에도 같은 횟수의 저장소 읽기와 같은 더미 비교를 한다. 실패는 모두 같은 예외다.
     */
    @Override
    public AuthenticatedIdentity verifyEmail(String normalizedEmail, String password) throws InvalidCredentialsException {
        if (emailIndex == null || normalizedEmail == null || normalizedEmail.isEmpty()
                || password == null || password.isEmpty() || password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new InvalidCredentialsException();
        }
        Map<String, AttributeValue> owner = getItem("EMAIL#" + emailIndex.indexKey(normalizedEmail), "OWNER");
        boolean owned = owner.containsKey("verifiedAt") && owner.get("accountId") != null;
        UUID candidate = owned ? parseAccountId(owner) : null;
        UUID target = owned ? candidate : DUMMY_ACCOUNT;
        Map<String, AttributeValue> profile = getItem("ACCT#" + target, "PROFILE");
        Map<String, AttributeValue> credential = getItem("ACCT#" + target, CREDENTIAL_SK);
        // 키는 계정 존재 여부와 무관하게 항상 읽는다(아이디 로그인과 같은 규칙).
        String anonymousPk = ANON_FAILURE_PREFIX + anonymousId(normalizedEmail);
        boolean matched = owned && normalizedEmail.equals(optionalString(profile, "primaryEmail"))
                && !credential.isEmpty() && optionalString(credential, "passwordHash") != null;
        String hash = matched ? requiredString(credential, "passwordHash") : dummyHash;
        // 로그인 조건을 모두 만족한 이메일만 계정 카운터를 쓴다. 나머지(없는 이메일, 인증 전, Google 전용)는 이메일별 익명 카운터다.
        String counterPk = matched ? "ACCT#" + candidate : anonymousPk;
        long now = clock.instant().getEpochSecond();

        if (!reserve(counterPk, now)) {
            encoder.matches(password, dummyHash);
            throw new InvalidCredentialsException();
        }
        boolean passwordOk = encoder.matches(password, hash);
        if (matched && passwordOk) {
            return new AuthenticatedIdentity(candidate, optionalString(credential, "loginId"), numberOrZero(credential, VERSION));
        }
        throw new InvalidCredentialsException();
    }

    private static boolean wellFormed(String loginId, String password) {
        if (loginId == null || loginId.isBlank() || loginId.length() > MAX_LOGIN_ID_LENGTH) {
            return false;
        }
        return password != null && !password.isEmpty()
                && password.getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_BYTES;
    }

    /**
     * 시도 1회를 예약한다. true면 bcrypt 비교를 해도 된다. false면 잠겨 있어 비교하지 않는다.
     * 예약은 카운터가 읽은 값과 같을 때만 쓴다(CAS). 어긋나면 다시 읽어 재시도한다.
     */
    private boolean reserve(String counterPk, long now) {
        for (int attempt = 0; attempt < MAX_RESERVE_ATTEMPTS; attempt++) {
            FailureState state = readFailureState(counterPk);
            if (state.locked(now)) {
                return false;
            }
            long next;
            long nextLockedUntil;
            if (state.lockExpired(now)) {
                // 잠금이 풀린 뒤의 첫 시도는 카운터를 1부터 다시 센다.
                next = 1;
                nextLockedUntil = 0;
            } else {
                next = state.count() + 1;
                nextLockedUntil = next >= failureLimit ? now + lockoutSeconds : 0;
            }
            if (writeFailureState(counterPk, state, next, nextLockedUntil, now)) {
                return true;
            }
        }
        throw new AccountStatusStoreException("login attempt reservation kept conflicting", new IllegalStateException("conflict"));
    }

    /** 읽은 상태 그대로일 때만 쓴다. 행이 없었으면 행이 아직 없어야 한다. 어긋나면 false. */
    private boolean writeFailureState(String counterPk, FailureState read, long next, long nextLockedUntil, long now) {
        Map<String, AttributeValue> values = new java.util.HashMap<>(Map.of(
                ":next", n(next), ":until", n(nextLockedUntil),
                ":ttl", n(Math.max(now, nextLockedUntil) + FAILURE_ROW_TTL_SECONDS)));
        String condition;
        if (read.exists()) {
            values.put(":expected", n(read.count()));
            values.put(":expectedUntil", n(read.lockedUntil()));
            condition = "#fc = :expected AND #lu = :expectedUntil";
        } else {
            condition = "attribute_not_exists(#fc)";
        }
        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", s(counterPk), "sk", s(FAILURE_SK)))
                    .updateExpression("SET #fc = :next, #lu = :until, #ttl = :ttl")
                    .conditionExpression(condition)
                    .expressionAttributeNames(Map.of("#fc", "failCount", "#lu", "lockedUntil", "#ttl", "ttl"))
                    .expressionAttributeValues(values)
                    .build());
            return true;
        } catch (ConditionalCheckFailedException raced) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("login attempt reservation write failed", failure);
        }
    }

    /** 성공하면 카운터를 되돌린다. 예약을 통과한 시도만 여기에 온다. */
    private void resetFailures(String counterPk, long now) {
        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", s(counterPk), "sk", s(FAILURE_SK)))
                    .updateExpression("SET #fc = :zero, #lu = :zero, #ttl = :ttl")
                    .expressionAttributeNames(Map.of("#fc", "failCount", "#lu", "lockedUntil", "#ttl", "ttl"))
                    .expressionAttributeValues(Map.of(":zero", n(0), ":ttl", n(now + FAILURE_ROW_TTL_SECONDS)))
                    .build());
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("login failure reset failed", failure);
        }
    }

    private FailureState readFailureState(String counterPk) {
        Map<String, AttributeValue> row = getItem(counterPk, FAILURE_SK);
        boolean exists = row.get("failCount") != null && row.get("failCount").n() != null;
        return new FailureState(exists, numberOrZero(row, "failCount"), numberOrZero(row, "lockedUntil"));
    }

    /** 도메인 접두로 이메일 인덱스·코드 해시와 입력을 분리한다. 평문 로그인 ID는 출력에 그대로 나가지 않는다(해시 값만). */
    private String anonymousId(String loginId) {
        byte[] key;
        try {
            key = anonymousKeys.hmacKey();
        } catch (RuntimeException keyUnavailable) {
            // 키 장애는 저장소 장애(503)와 같은 경로로 보낸다. 원인 메시지는 싣지 않는다.
            throw new AccountStatusStoreException("login counter key is unavailable", null);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(("devai-loginfail-anon\u0000" + loginId).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", null);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** 읽은 카운터 값. count는 예약된 시도 수, lockedUntil은 잠금 해제 시각(epoch seconds, 0이면 잠기지 않음). */
    private record FailureState(boolean exists, long count, long lockedUntil) {
        boolean locked(long now) {
            return lockedUntil > now;
        }

        boolean lockExpired(long now) {
            return lockedUntil > 0 && lockedUntil <= now;
        }
    }

    private Map<String, AttributeValue> getItem(String partitionKey, String sortKey) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", s(partitionKey), "sk", s(sortKey)))
                    .consistentRead(true)
                    .build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("credential lookup failed", failure);
        }
    }

    /** 자격증명 버전이 읽은 값과 같은지 보는 조건. 이름은 #cv, 값은 :cv를 쓴다. */
    static String versionCondition(long version) {
        return version == 0 ? "(attribute_not_exists(#cv) OR #cv = :cv)" : "#cv = :cv";
    }

    private static long numberOrZero(Map<String, AttributeValue> row, String name) {
        AttributeValue value = row.get(name);
        if (value == null || value.n() == null) {
            return 0;
        }
        try {
            return Long.parseLong(value.n());
        } catch (NumberFormatException malformed) {
            throw new AccountStatusStoreException("credential number is malformed", malformed);
        }
    }

    private static UUID parseAccountId(Map<String, AttributeValue> login) {
        try {
            return UUID.fromString(requiredString(login, "accountId"));
        } catch (IllegalArgumentException malformed) {
            throw new AccountStatusStoreException("login item has a malformed accountId", malformed);
        }
    }

    private static String requiredString(Map<String, AttributeValue> item, String name) {
        String value = optionalString(item, name);
        if (value == null) {
            throw new AccountStatusStoreException("identity item is missing " + name, null);
        }
        return value;
    }

    private static String optionalString(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
