package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.FinanceEntitlement.RevocationList;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.ExistingRows;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.ReverseResult;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.RevocationMarkers;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.Target;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 가입 때 자격을 주는 정책(RPL-446)과 역변환·시각 정밀도 규칙(RPL-562·565)을 함께 확인한다. DynamoDB Local만 쓴다. */
class IdentityRevokeBeforeVerificationLocalTest {

    @Test
    void 인증_전에_회수한_계정은_인증하고_되돌린_뒤에도_회수_상태다() throws Exception {
        try (RuntimeItemsFixture runtime = new RuntimeItemsFixture()) {
            UUID ann = runtime.signUp("ann", "ann@example.test");
            runtime.putUpdatedAtMicros(ann);
            runtime.operatorRevoke(ann);
            assertThat(runtime.statusRow(ann)).doesNotContainKey("updatedAtMicros");
            runtime.verify(ann, "ann@example.test");

            assertRestored(runtime, "REVOKED");
        }
    }

    @Test
    void 인증_확인은_자격을_주면서_낡은_마이크로초를_지운다() throws Exception {
        try (RuntimeItemsFixture runtime = new RuntimeItemsFixture()) {
            UUID ann = runtime.signUp("ann", "ann@example.test");
            runtime.putUpdatedAtMicros(ann);
            runtime.verify(ann, "ann@example.test");
            assertThat(runtime.statusRow(ann)).doesNotContainKey("updatedAtMicros");

            assertRestored(runtime, "GRANTED");
        }
    }

    private static void assertRestored(RuntimeItemsFixture runtime, String access) {
        ReverseResult result = new IdentityReverseItemConverter().reverse(runtime.dump(), new Target(
                IdentityReverseItemConverter.LATEST_SCHEMA_VERSION, RevocationMarkers.NOT_CONFIRMED, new ExistingRows.ConfirmedEmpty()),
                new RevocationList.Confirmed(java.util.List.of()));
        assertThat(result.issues()).isEmpty();
        assertThat(result.snapshot().accounts()).singleElement().satisfies(row -> {
            assertThat(row.status()).isEqualTo("ACTIVE");
            assertThat(row.devAiAccess()).isEqualTo(access);
            assertThat(row.updatedAtMicros()).isEqualTo(RuntimeItemsFixture.NOW * 1_000_000L);
        });
    }
}
