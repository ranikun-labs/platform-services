package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.WriteConditionFailed;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionCheck;
import software.amazon.awssdk.services.dynamodb.model.Delete;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 이관 대상의 DynamoDB 구현(RPL-601). 테이블 이름과 클라이언트는 호출자가 준다. Spring Bean도 실행 진입점도 기본
 * 자격 증명 체인도 없다. 이 클래스를 쓰는 코드가 없으면 실행되지 않는다.
 *
 * <p>조회 방식: 계정에 속한 항목은 키로 한 번에 찾을 수 없다. EXT#·RT#·REVOKE_PENDING# 같은 항목은 키에 계정 UUID가 없거나
 * 런타임이 나중에 만들 수 있다. 그래서 계정 묶음은 {@link #scanAccountGroups()}가 두 테이블을 한 번씩 끝까지 읽어 만든다.
 * 항목은 키와 문자열 속성 어디에든 나오는 계정 UUID마다 그 계정 묶음에 넣는다(한 항목이 여러 계정에 나오면 모두에 넣는다.
 * 보수적으로 "바뀜"이 되는 쪽). 읽기 횟수는 전체 항목 수에 비례하고 계정 수와 무관하다. 메모리는 두 테이블 전체 크기만큼 든다.
 *
 * <p>조건식(시험용 대상과 같은 계약):
 * <ul>
 *   <li>생성: 한 트랜잭션에 모든 항목을 넣고, 항목마다 키가 없어야 한다({@code attribute_not_exists}).</li>
 *   <li>삭제: 기대 항목마다 키가 있고 기대 속성 값이 모두 같다. 상태 항목에는 기대하지 않은 회수 속성
 *       ({@code revokedAfter}, {@code mcpRevokedAfter}, {@code devAiAccess}, {@code withdrawnAt})이 없어야 한다.
 *       새 항목이 생기는 경우는 이 조건식으로 막지 못한다. 그래서 되돌리기 직전 묶음 확인 뒤에도 쓰기 동결이 필요하다(계약 3.7).</li>
 * </ul>
 *
 * <p>멱등성: 쓰기·삭제 요청에는 {@code ClientRequestToken}을 넣는다. 토큰은 실행 번호와 계정 UUID의 해시 앞 31자리에 연산
 * 문자 하나를 붙인 32자다. 계정 UUID 원문은 토큰에 나오지 않는다. 같은 토큰의 요청이 10분 안에 다시 오면 DynamoDB는
 * 처음 요청의 결과를 돌려준다. 그래서 SDK 자동 재시도가 응답 유실 뒤 같은 요청을 보내면 성공으로 돌아온다. 10분이 지나면
 * 같은 요청도 조건 실패로 돌아올 수 있다. 토큰 파라미터가 다르면 DynamoDB가 거부하고, 그 경우 결과를 확인하지 못한 것으로 멈춘다.
 *
 * <p>취소 원인 구분: {@link TransactionCanceledException}의 원인이 모두 {@code ConditionalCheckFailed}(또는 {@code None})일
 * 때만 "조건이 어긋남(바뀜 또는 이미 있음)"으로 본다. 충돌, 용량, 검증 오류, 원인 없음 등 하나라도 다른 값이면 결과를 확인하지
 * 못한 것으로 보고 멈춘다.
 *
 * <p>재시도 원칙: 결과를 모르는 쓰기·삭제는 이 클래스가 다시 하지 않는다. {@link TransferException}으로 멈추고, 재실행 때
 * 실행기가 현재 상태를 다시 비교한다. SDK 자동 재시도는 끄지 않는다. 위 토큰 덕분에 응답 유실 뒤 재시도는 중복 적용이 아니다.
 *
 * <p>로그와 예외 메시지에는 계정 식별자·값을 담지 않는다. 고정 문구와 실행 번호 외에는 넣지 않는다.
 */
public final class DynamoIdentityTransferTarget implements Target {

    /** DynamoDB 한 트랜잭션의 최대 항목 수. */
    public static final int MAX_TRANSACT_ITEMS = 100;
    static final List<String> REVOCATION_ATTRIBUTES = List.of("revokedAfter", "mcpRevokedAfter", "devAiAccess", "withdrawnAt");
    static final String RUN_ID_ATTR = "xferRunId";
    static final List<String> COPY_CHECK_ATTRS = List.of("version", "accountStatus", "devAiAccess");

    /** 실행 표식이 없는 상태 항목은 사본 행 조건이다(이관이 쓴 상태 항목은 표식을 가진다). */
    static boolean isCopyCheck(MigratedItem item) {
        return item.table() == Table.ACCOUNT_STATUS && !item.attributes().containsKey(RUN_ID_ATTR);
    }
    private static final String ACCT = "ACCT#";
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final String CONDITION_FAILED = "ConditionalCheckFailed";
    private static final String NO_FAILURE = "None";

    private final DynamoDbClient client;
    private final String identityTable;
    private final String statusTable;
    private final int scanPageLimit;

    public DynamoIdentityTransferTarget(DynamoDbClient client, String identityTable, String statusTable) {
        this(client, identityTable, statusTable, 0);
    }

    /** 스캔 한 번에 읽을 최대 항목 수. 0이면 기본 페이지 크기다. 시험에서 여러 페이지를 강제할 때만 쓴다. */
    DynamoIdentityTransferTarget(DynamoDbClient client, String identityTable, String statusTable, int scanPageLimit) {
        this.client = Objects.requireNonNull(client, "client");
        this.identityTable = requireName(identityTable);
        this.statusTable = requireName(statusTable);
        if (scanPageLimit < 0) {
            throw new IllegalArgumentException("scanPageLimit must not be negative");
        }
        this.scanPageLimit = scanPageLimit;
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("table name must not be blank");
        }
        return name;
    }

    @Override
    public Optional<MigratedItem> get(Table table, String pk, String sk) {
        if (table == Table.ACCOUNT_STATUS) {
            return getItem(statusTable, Map.of("accountId", s(pk)), Table.ACCOUNT_STATUS, pk, null);
        }
        return getItem(identityTable, Map.of("pk", s(pk), "sk", s(sk)), Table.IDENTITY, pk, sk);
    }

    /** 대상 식별값: 두 표 이름과 리전. 리전은 클라이언트 설정에서 읽는다. */
    @Override
    public String targetIdentity() {
        return identityTable + "|" + statusTable + "|" + client.serviceClientConfiguration().region();
    }

    private Optional<MigratedItem> getItem(String tableName, Map<String, AttributeValue> key, Table table, String pk, String sk) {
        var response = client.getItem(GetItemRequest.builder().tableName(tableName).key(key).consistentRead(true).build());
        if (!response.hasItem() || response.item().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(toItem(table, pk, sk, response.item()));
    }

    @Override
    public void writeAllIfAbsent(List<MigratedItem> items, List<MigratedItem> copyChecks) {
        Objects.requireNonNull(items, "items");
        if (items.isEmpty()) {
            return;
        }
        if (items.size() > MAX_TRANSACT_ITEMS) {
            throw new TransferException("묶음이 트랜잭션 상한을 넘어 쓰지 않는다");
        }
        String token = requestToken('w', items);
        List<TransactWriteItem> actions = new ArrayList<>();
        for (MigratedItem item : items) {
            Map<String, AttributeValue> row = new HashMap<>();
            for (Map.Entry<String, Object> attr : item.attributes().entrySet()) {
                row.put(attr.getKey(), av(attr.getValue()));
            }
            String keyName;
            if (item.table() == Table.ACCOUNT_STATUS) {
                keyName = "accountId";
                row.put("accountId", s(item.pk()));
            } else {
                keyName = "pk";
                row.put("pk", s(item.pk()));
                row.put("sk", s(item.sk()));
            }
            String table = item.table() == Table.ACCOUNT_STATUS ? statusTable : identityTable;
            actions.add(TransactWriteItem.builder().put(Put.builder().tableName(table).item(row)
                    .conditionExpression("attribute_not_exists(#k)")
                    .expressionAttributeNames(Map.of("#k", keyName)).build()).build());
        }
        for (MigratedItem check : copyChecks) {
            actions.add(TransactWriteItem.builder().conditionCheck(copyRowCondition(check)).build());
        }
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(actions).clientRequestToken(token).build());
        } catch (TransactionCanceledException e) {
            if (onlyConditionFailures(e) && !copyChecks.isEmpty()) {
                throw new WriteConditionFailed("사본 행 조건이 어긋나 아무것도 쓰지 않았다");
            }
            if (onlyConditionFailures(e)) {
                // 키가 이미 있다. 실행기는 재실행 때 다시 비교하며, 여기서는 자동으로 다시 쓰지 않는다.
                throw new TransferException("쓰기 조건이 어긋나 쓰지 않았다(항목이 이미 있다). 재실행하면 다시 비교한다");
            }
            throw new TransferException("쓰기 결과를 확인하지 못했다(조건 실패 외의 취소 원인). 자동으로 다시 쓰지 않는다");
        } catch (SdkException e) {
            throw new TransferException("쓰기 결과를 확인하지 못했다(" + e.getClass().getSimpleName() + "). 자동으로 다시 쓰지 않는다");
        }
    }

    /**
     * 계정 하나의 묶음. 전체 테이블을 읽는다. 계정이 많으면 {@link #scanAccountGroups()}를 한 번 쓰는 편이 낫다.
     */
    /**
     * 두 테이블을 끝까지 한 번씩 읽어 계정별 묶음을 만든다. 읽기 횟수는 테이블 항목 수에 비례하고 계정 수와 무관하다.
     * 항목 하나가 계정 UUID를 두 개 이상 담으면 그 계정들 모두의 묶음에 들어간다. 그러면 기대 묶음과 달라져 "바뀜"이 된다.
     */
    @Override
    public Map<String, List<MigratedItem>> scanAccountGroups() {
        Map<String, List<MigratedItem>> groups = new TreeMap<>();
        for (Map<String, AttributeValue> row : scanAll(statusTable)) {
            MigratedItem item = toItem(Table.ACCOUNT_STATUS, row.get("accountId").s(), null, row);
            addToOwners(groups, row, item);
        }
        for (Map<String, AttributeValue> row : scanAll(identityTable)) {
            MigratedItem item = toItem(Table.IDENTITY, row.get("pk").s(), row.get("sk").s(), row);
            addToOwners(groups, row, item);
        }
        return groups;
    }

    private static void addToOwners(Map<String, List<MigratedItem>> groups, Map<String, AttributeValue> row, MigratedItem item) {
        Set<String> owners = new HashSet<>();
        for (AttributeValue value : row.values()) {
            if (value.s() != null) {
                Matcher m = UUID_TEXT.matcher(value.s());
                while (m.find()) {
                    owners.add(m.group().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        for (String owner : owners) {
            groups.computeIfAbsent(owner, k -> new ArrayList<>()).add(item);
        }
    }

    @Override
    public Set<String> listAccountIds() {
        Set<String> ids = new HashSet<>();
        for (Map<String, AttributeValue> row : scanAll(statusTable)) {
            ids.add(row.get("accountId").s());
        }
        for (Map<String, AttributeValue> row : scanAll(identityTable)) {
            String pk = row.get("pk").s();
            if (pk.startsWith(ACCT)) {
                ids.add(pk.substring(ACCT.length()));
            }
        }
        return ids;
    }

    /** 사본 행 조건: 상태 행이 있고 세 값이 목록과 같다(목록에 없는 속성은 없어야 한다). 회수 속성은 보지 않는다. */
    private ConditionCheck copyRowCondition(MigratedItem check) {
        Map<String, String> names = new HashMap<>();
        Map<String, AttributeValue> vals = new HashMap<>();
        List<String> conds = new ArrayList<>();
        names.put("#k", "accountId");
        conds.add("attribute_exists(#k)");
        int i = 0;
        for (String name : COPY_CHECK_ATTRS) {
            names.put("#a" + i, name);
            if (check.has(name)) {
                vals.put(":v" + i, av(check.attribute(name)));
                conds.add("#a" + i + " = :v" + i);
            } else {
                conds.add("attribute_not_exists(#a" + i + ")");
            }
            i++;
        }
        ConditionCheck.Builder builder = ConditionCheck.builder().tableName(statusTable)
                .key(Map.of("accountId", s(check.pk())))
                .conditionExpression(String.join(" AND ", conds))
                .expressionAttributeNames(names);
        if (!vals.isEmpty()) {
            builder.expressionAttributeValues(vals);
        }
        return builder.build();
    }

    /**
     * 삭제. 조회를 다시 하지 않는다. 기대 항목의 키·값과 상태 항목의 회수 속성 부재를 한 트랜잭션 조건으로 검사한다.
     * 실행기는 이 호출 직전에 {@link #scanAccountGroups()} 결과와 기대 묶음을 비교한다.
     *
     * <p>삭제 직전에는 이 계정의 {@code ACCT#} 구역과 상태 항목만 강한 일관성으로 다시 읽는다({@link #readZone}).
     * 스캔 때와 집합이 다르면(항목이 늘었거나 값이 다르면) 아무것도 지우지 않고 false다. {@code ACCT#} 구역 밖의 새 항목
     * (키에 계정이 없는 항목)은 이 검사로 막지 못한다. 그런 항목은 되돌리기 뒤 확인 스캔에서 찾는다.
     */
    @Override
    public boolean deleteAccountGroupIfUnchanged(String accountId, List<MigratedItem> expected) {
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(expected, "expected");
        if (expected.isEmpty()) {
            throw new TransferException("삭제 묶음이 비었다. 아무것도 지우지 않는다");
        }
        // 사본 행 계정은 상태 행을 지우지 않는다. 구역 비교에서 상태 행은 빼고, 세 값 조건만 같은 트랜잭션에서 확인한다.
        boolean copyKept = expected.stream().anyMatch(DynamoIdentityTransferTarget::isCopyCheck);
        List<MigratedItem> zoneNow = readZone(accountId);
        if (copyKept) {
            zoneNow = zoneNow.stream().filter(i -> i.table() != Table.ACCOUNT_STATUS).toList();
        }
        Set<MigratedItem> zoneExpected = new HashSet<>();
        for (MigratedItem item : expected) {
            if (inZone(item, accountId) && !(copyKept && isCopyCheck(item))) {
                zoneExpected.add(item);
            }
        }
        if (zoneNow.size() != zoneExpected.size() || !new HashSet<>(zoneNow).equals(zoneExpected)) {
            return false;
        }
        String token = requestToken('d', expected);
        List<TransactWriteItem> actions = new ArrayList<>();
        for (MigratedItem item : expected) {
            if (copyKept && isCopyCheck(item)) {
                actions.add(TransactWriteItem.builder().conditionCheck(copyRowCondition(item)).build());
                continue;
            }
            Map<String, AttributeValue> key = new HashMap<>();
            Map<String, String> names = new HashMap<>();
            Map<String, AttributeValue> vals = new HashMap<>();
            List<String> conds = new ArrayList<>();
            String table;
            if (item.table() == Table.ACCOUNT_STATUS) {
                table = statusTable;
                key.put("accountId", s(item.pk()));
                names.put("#k", "accountId");
            } else {
                table = identityTable;
                key.put("pk", s(item.pk()));
                key.put("sk", s(item.sk()));
                names.put("#k", "pk");
            }
            conds.add("attribute_exists(#k)");
            int i = 0;
            for (Map.Entry<String, Object> attr : item.attributes().entrySet()) {
                names.put("#a" + i, attr.getKey());
                vals.put(":v" + i, av(attr.getValue()));
                conds.add("#a" + i + " = :v" + i);
                i++;
            }
            if (item.table() == Table.ACCOUNT_STATUS) {
                int j = 0;
                for (String name : REVOCATION_ATTRIBUTES) {
                    if (!item.attributes().containsKey(name)) {
                        names.put("#r" + j, name);
                        conds.add("attribute_not_exists(#r" + j + ")");
                        j++;
                    }
                }
            }
            Delete.Builder delete = Delete.builder().tableName(table).key(key)
                    .conditionExpression(String.join(" AND ", conds)).expressionAttributeNames(names);
            if (!vals.isEmpty()) {
                delete.expressionAttributeValues(vals);
            }
            actions.add(TransactWriteItem.builder().delete(delete.build()).build());
        }
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(actions).clientRequestToken(token).build());
        } catch (TransactionCanceledException e) {
            if (onlyConditionFailures(e)) {
                // 값이 바뀌었거나 회수 속성이 생겼거나 이미 없다. 이미 없음은 실행기가 현재 조회로 따로 센다.
                return false;
            }
            throw new TransferException("삭제 결과를 확인하지 못했다(조건 실패 외의 취소 원인). 자동으로 다시 지우지 않는다");
        } catch (SdkException e) {
            throw new TransferException("삭제 결과를 확인하지 못했다(" + e.getClass().getSimpleName() + "). 자동으로 다시 지우지 않는다");
        }
        return true;
    }

    /** 계정의 ACCT# 구역(pk가 ACCT#계정)과 상태 항목을 강한 일관성으로 끝까지 읽는다. 계정마다 한 번씩만 쓴다. */
    private List<MigratedItem> readZone(String accountId) {
        List<MigratedItem> out = new ArrayList<>();
        get(Table.ACCOUNT_STATUS, accountId, null).ifPresent(out::add);
        Map<String, AttributeValue> startKey = null;
        do {
            QueryRequest.Builder query = QueryRequest.builder().tableName(identityTable).consistentRead(true)
                    .keyConditionExpression("#pk = :pk")
                    .expressionAttributeNames(Map.of("#pk", "pk"))
                    .expressionAttributeValues(Map.of(":pk", s(ACCT + accountId)));
            if (startKey != null) {
                query.exclusiveStartKey(startKey);
            }
            var page = client.query(query.build());
            for (Map<String, AttributeValue> row : page.items()) {
                out.add(toItem(Table.IDENTITY, row.get("pk").s(), row.get("sk").s(), row));
            }
            startKey = page.hasLastEvaluatedKey() && !page.lastEvaluatedKey().isEmpty() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        return out;
    }

    /** 삭제 직전 구역 검사의 대상: 상태 항목과 pk가 ACCT#계정인 항목. */
    static boolean inZone(MigratedItem item, String accountId) {
        if (item.table() == Table.ACCOUNT_STATUS) {
            return accountId.equals(item.pk());
        }
        return (ACCT + accountId).equals(item.pk());
    }

    /** 취소 원인이 전부 조건 실패(또는 원인 없음)이고 조건 실패가 하나 이상일 때만 참이다. */
    static boolean onlyConditionFailures(TransactionCanceledException e) {
        List<CancellationReason> reasons = e.cancellationReasons();
        if (reasons == null || reasons.isEmpty()) {
            return false;
        }
        boolean anyConditionFailure = false;
        for (CancellationReason reason : reasons) {
            String code = reason.code();
            if (NO_FAILURE.equals(code)) {
                continue;
            }
            if (!CONDITION_FAILED.equals(code)) {
                return false;
            }
            anyConditionFailure = true;
        }
        return anyConditionFailure;
    }

    /**
     * 멱등 토큰. 실행 번호(상태 항목의 표식)와 계정 UUID, 연산 종류를 해시한 32자다. 계정 UUID 원문은 넣지 않는다.
     * 표식이 없는 묶음은 토큰을 만들 수 없으므로 쓰지 않는다. 이 경우 실행기가 표식을 항상 붙이므로 정상 경로에서는 나오지 않는다.
     */
    static String requestToken(char operation, List<MigratedItem> group) {
        String runId = null;
        String accountId = null;
        for (MigratedItem item : group) {
            // 표식은 PROFILE(사본 행 계정 포함)이나 상태 행에 있다. 표식이 없는 사본 행 조건은 실행 id를 바꾸지 않는다.
            if (item.table() == Table.ACCOUNT_STATUS) {
                accountId = item.pk();
            } else if (item.table() == Table.IDENTITY && "PROFILE".equals(item.sk()) && item.pk() != null && item.pk().startsWith("ACCT#")) {
                accountId = item.pk().substring("ACCT#".length());
            }
            if (item.attribute(RUN_ID_ATTR) instanceof String str) {
                runId = str;
            }
        }
        if (runId == null || accountId == null || runId.isBlank()) {
            throw new TransferException("실행 표식이 없는 묶음은 요청 토큰을 만들 수 없어 쓰지 않는다");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(("RPL-601|" + operation + "|" + runId + "|" + accountId).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return operation + hex.substring(0, 31);
        } catch (NoSuchAlgorithmException e) {
            throw new TransferException("해시 알고리즘을 쓸 수 없다");
        }
    }

    private List<Map<String, AttributeValue>> scanAll(String table) {
        List<Map<String, AttributeValue>> rows = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            ScanRequest.Builder scan = ScanRequest.builder().tableName(table).consistentRead(true);
            if (scanPageLimit > 0) {
                scan.limit(scanPageLimit);
            }
            if (startKey != null) {
                scan.exclusiveStartKey(startKey);
            }
            var page = client.scan(scan.build());
            rows.addAll(page.items());
            startKey = page.hasLastEvaluatedKey() && !page.lastEvaluatedKey().isEmpty() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        return rows;
    }

    /** 두 테이블 전체를 끝까지 읽는다. 계정 번호가 없는 항목도 그대로 담는다(묶음으로 나누지 않는다). */
    @Override
    public List<MigratedItem> scanAllItems() {
        List<MigratedItem> out = new ArrayList<>();
        for (Map<String, AttributeValue> row : scanAll(statusTable)) {
            out.add(toItem(Table.ACCOUNT_STATUS, textOrNull(row, "accountId"), null, row));
        }
        for (Map<String, AttributeValue> row : scanAll(identityTable)) {
            out.add(toItem(Table.IDENTITY, textOrNull(row, "pk"), textOrNull(row, "sk"), row));
        }
        return out;
    }

    private static String textOrNull(Map<String, AttributeValue> row, String name) {
        AttributeValue v = row.get(name);
        return v == null ? null : v.s();
    }

    /** 키 속성은 identity 테이블에서만 뺀다. account-status의 accountId는 원래 속성이기도 하다. */
    private static MigratedItem toItem(Table table, String pk, String sk, Map<String, AttributeValue> row) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        for (Map.Entry<String, AttributeValue> e : row.entrySet()) {
            if (table == Table.IDENTITY && ("pk".equals(e.getKey()) || "sk".equals(e.getKey()))) {
                continue;
            }
            attrs.put(e.getKey(), plain(e.getValue()));
        }
        return new MigratedItem(table, pk, table == Table.ACCOUNT_STATUS ? null : sk, attrs);
    }

    /**
     * 계정 상태 항목 하나를 쓰는 속성 맵. 쓰기 경로와 준비용 사본 행 넣기가 같은 규칙을 쓴다(키 속성 accountId를 더한다).
     */
    static Map<String, AttributeValue> statusRowOf(MigratedItem item) {
        if (item.table() != Table.ACCOUNT_STATUS) {
            throw new IllegalArgumentException("계정 상태 항목만 받는다");
        }
        Map<String, AttributeValue> row = new HashMap<>();
        for (Map.Entry<String, Object> attr : item.attributes().entrySet()) {
            row.put(attr.getKey(), av(attr.getValue()));
        }
        row.put("accountId", s(item.pk()));
        return row;
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue av(Object value) {
        if (value instanceof String str) {
            return AttributeValue.builder().s(str).build();
        }
        if (value instanceof Long number) {
            return AttributeValue.builder().n(number.toString()).build();
        }
        if (value instanceof Boolean bool) {
            return AttributeValue.builder().bool(bool).build();
        }
        throw new IllegalArgumentException("unsupported attribute type");
    }

    private static Object plain(AttributeValue value) {
        if (value.s() != null) {
            return value.s();
        }
        if (value.n() != null) {
            return Long.parseLong(value.n());
        }
        if (value.bool() != null) {
            return value.bool();
        }
        throw new TransferException("지원하지 않는 속성 타입");
    }
}
