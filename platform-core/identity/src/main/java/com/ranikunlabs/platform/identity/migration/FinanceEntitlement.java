package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Finance 이용 자격의 이전 규칙(인증 계약 부록 M.2, 매핑 명세 §1.2b, RPL-564). 정방향·검증·역변환이 같은 값을 쓴다.
 *
 * <p>Aurora에서는 {@code external_identities}의 {@code finance-reference} 행이 자격이고, 그 {@code provider_subject}는 계정 UUID다.
 */
public final class FinanceEntitlement {

    static final String PROVIDER = "finance-reference";
    static final String SK = "ENT#FINANCE_HARNESS";
    /** 이전한 행의 부여 출처. 새로 부여할 때의 값은 계약이 아직 정하지 않았다. */
    static final String MIGRATED_SOURCE = "finance-reference";
    static final String GRANTED = "GRANTED";
    static final String REVOKED = "REVOKED";

    private FinanceEntitlement() {
    }

    /** 회수된 자격 한 건. {@code revokedAt}은 epoch 초다. 항목에 값이 없거나 읽을 수 없으면 null이다. */
    public record Revocation(UUID accountId, Long revokedAt) {
    }

    /**
     * 이전 전에 확인한 회수 목록. 계약은 목록이 없거나 완전한지 확인할 수 없으면 진행하지 말라고 한다. 이 값은 호출자의 선언이며,
     * 변환기는 목록이 실제로 완전한지 볼 수 없다. 목록을 어디에 보존하는지는 아직 정하지 않았다.
     */
    public sealed interface RevocationList {

        /** 확인하지 못했다. Finance 자격 행을 하나도 옮기지 않고 보고한다. */
        record NotConfirmed() implements RevocationList {
        }

        /** 완전하다고 확인한 목록. 회수가 한 번도 없었으면 빈 목록이다. */
        record Confirmed(List<Revocation> revocations) implements RevocationList {
            public Confirmed {
                revocations = List.copyOf(revocations);
                for (Revocation revocation : revocations) {
                    if (revocation.accountId() == null || revocation.revokedAt() == null) {
                        throw new IllegalArgumentException("finance revocation list is incomplete");
                    }
                }
                if (revocations.stream().map(Revocation::accountId).distinct().count() != revocations.size()) {
                    throw new IllegalArgumentException("finance revocation list has a duplicate account");
                }
            }
        }
    }

    static boolean isFinance(ExternalRow row) {
        return PROVIDER.equals(row.provider());
    }

    static boolean subjectMatches(ExternalRow row) {
        return row.accountId().toString().equals(row.providerSubject());
    }

    /** 이 행이 만들어야 하는 항목. 회수 목록에 있는 계정은 REVOKED로만 쓴다. */
    static MigratedItem item(ExternalRow row, RevocationList.Confirmed list) {
        Map<String, Object> attributes = new HashMap<>(Map.of(
                "state", GRANTED,
                "grantedAt", IdentityItemConverter.floorSeconds(row.createdAtMicros()),
                "grantedAtMicros", row.createdAtMicros(),
                "source", MIGRATED_SOURCE));
        list.revocations().stream().filter(r -> r.accountId().equals(row.accountId())).findFirst().ifPresent(r -> {
            attributes.put("state", REVOKED);
            attributes.put("revokedAt", r.revokedAt());
        });
        return new MigratedItem(Table.IDENTITY, "ACCT#" + row.accountId(), SK, attributes);
    }

    /** 회수 흔적 없이 정확히 GRANTED인 항목만 되돌릴 수 있다. 재부여 기록을 확인할 방법이 없으면 회수로 본다(§1.2b 6). */
    static boolean cleanlyGranted(MigratedItem item) {
        return GRANTED.equals(item.attribute("state")) && !item.has("revokedAt");
    }
}
