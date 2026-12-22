package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * {@link DevAiIpRateLimiter}의 DynamoDB 구현(RPL-450). 기존 identity 테이블을 그대로 쓴다(새 인프라 없음).
 *
 * <p>항목: pk {@code RL#<bucket>#<ipKey>#<windowStart>}, sk {@code COUNT}, count(N), ttl(N).
 * <ul>
 *   <li>판정은 한 번의 UpdateItem으로 한다: {@code ADD count :one} + 조건 {@code attribute_not_exists(count) OR count < :limit}.
 *       조건이 실패하면 카운터는 올라가지 않고 거부한다. 동시 요청이 와도 한도를 넘지 않는다.</li>
 *   <li>창 경계는 epoch 초를 창 길이로 내린 값이다. TTL은 정리용이다. 판정은 창 키로만 한다(TTL 지연에 영향받지 않는다).</li>
 *   <li>IP는 원문을 저장하지 않는다. 이메일 인덱스 키에서 라벨 "devai-ratelimit-ip"로 키를 파생해 정규화 주소를 HMAC한다. IPv6는 /64로 묶는다.
 *       IPv4-mapped IPv6도 IPv4로 본다(InetAddress가 Inet4Address로 준다). 주소를 읽을 수 없으면 "unknown" 한 버킷으로 묶는다.</li>
 *   <li>저장소 장애(SDK 예외 포함)는 호출자에게 그대로 던진다. 여기서 허용으로 바꾸지 않는다(fail-closed).</li>
 * </ul>
 */
public final class DynamoDevAiIpRateLimiter implements DevAiIpRateLimiter {

    static final String COUNT_SORT_KEY = "COUNT";
    /** 행 TTL은 창 끝 뒤 이 초만큼 둔다. 정리 용도다. */
    static final long ROW_TTL_GRACE_SECONDS = 60;
    /** 이메일 인덱스 키에서 IP 키를 파생할 때 쓰는 라벨. 파생 키는 이메일 인덱스 키와 분리된다. */
    static final String IP_KEY_DERIVATION_LABEL = "devai-ratelimit-ip";
    private static final String UNKNOWN_CLIENT = "unknown";
    private static final Pattern IPV4_LITERAL = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6_LITERAL = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final DynamoDbClient dynamo;
    private final String table;
    private final Clock clock;
    private final EmailIndexKeyProvider keys;

    public DynamoDevAiIpRateLimiter(DynamoDbClient dynamo, String table, Clock clock, EmailIndexKeyProvider keys) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.table = Objects.requireNonNull(table);
        this.clock = Objects.requireNonNull(clock);
        this.keys = Objects.requireNonNull(keys);
    }

    @Override
    public Decision check(String bucket, String clientAddress, int limit, long windowSeconds) {
        long now = clock.instant().getEpochSecond();
        long windowStart = now - Math.floorMod(now, windowSeconds);
        long windowEnd = windowStart + windowSeconds;
        String pk = "RL#" + bucket + "#" + ipKey(clientAddress) + "#" + windowStart;
        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(table)
                    .key(Map.of("pk", s(pk), "sk", s(COUNT_SORT_KEY)))
                    .updateExpression("ADD #c :one SET #ttl = :ttl")
                    .conditionExpression("attribute_not_exists(#c) OR #c < :limit")
                    .expressionAttributeNames(Map.of("#c", "count", "#ttl", "ttl"))
                    .expressionAttributeValues(Map.of(
                            ":one", n(1), ":limit", n(limit), ":ttl", n(windowEnd + ROW_TTL_GRACE_SECONDS)))
                    .build());
            return Decision.ALLOWED;
        } catch (ConditionalCheckFailedException overLimit) {
            return new Decision(false, Math.max(1, windowEnd - now));
        }
    }

    /**
     * 정규화 주소를 HMAC한 키. 이메일 인덱스 키 K에서 K_ip = HMAC(K, "devai-ratelimit-ip")를 파생하고,
     * 주소 키는 HMAC(K_ip, 정규화 주소)다. 원문 IP는 어디에도 남기지 않는다.
     */
    String ipKey(String clientAddress) {
        String canonical = canonicalPrefix(clientAddress);
        byte[] master = keys.hmacKey();
        byte[] derived = null;
        try {
            derived = hmac(master, IP_KEY_DERIVATION_LABEL);
            return HexFormat.of().formatHex(hmac(derived, canonical));
        } finally {
            Arrays.fill(master, (byte) 0);
            if (derived != null) {
                Arrays.fill(derived, (byte) 0);
            }
        }
    }

    private static byte[] hmac(byte[] key, String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(key, HMAC_ALGORITHM));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", impossible);
        }
    }

    /**
     * IPv4는 주소 그대로, IPv6는 앞 64비트(/64)만 쓴다. 숫자 리터럴이 아니면 DNS 조회 없이 unknown으로 본다.
     * 정규식으로 리터럴 모양을 먼저 확인하므로 InetAddress.getByName이 호스트 이름을 조회하지 않는다.
     */
    static String canonicalPrefix(String clientAddress) {
        if (clientAddress == null) {
            return UNKNOWN_CLIENT;
        }
        String address = clientAddress.trim();
        try {
            if (IPV4_LITERAL.matcher(address).matches()) {
                return "v4:" + InetAddress.getByName(address).getHostAddress();
            }
            if (address.indexOf(':') >= 0 && IPV6_LITERAL.matcher(address).matches()) {
                byte[] raw = InetAddress.getByName(address).getAddress();
                if (raw.length == 4) {
                    return "v4:" + InetAddress.getByAddress(raw).getHostAddress();
                }
                return "v6/64:" + HexFormat.of().formatHex(raw, 0, 8);
            }
        } catch (java.net.UnknownHostException malformed) {
            return UNKNOWN_CLIENT;
        }
        return UNKNOWN_CLIENT;
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
