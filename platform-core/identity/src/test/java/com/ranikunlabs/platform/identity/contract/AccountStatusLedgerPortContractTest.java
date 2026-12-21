package com.ranikunlabs.platform.identity.contract;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusNotFoundException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 공용 계약: JPA(PostgreSQL)와 DynamoDB 원장이 같은 규칙을 지키는지 본다.
 *
 * <p>하위 클래스가 시드·직접 읽기 훅과 어댑터를 제공한다. 이 추상 클래스는 직접 실행되지 않는다.
 * 어댑터별 차이(DynamoDB의 전이·REVOKED 미지원)는 하위 클래스의 이름 붙은 시험으로 고정한다.
 * 감사 항목 sk 형식은 단언하지 않는다. 동시 경합은 이 계약의 범위 밖이며 남은 항목이다.
 */
public abstract class AccountStatusLedgerPortContractTest extends IdentityPortContractTest<AccountStatusLedgerPort> {

    /** 어댑터를 우회해 직접 읽은 계정 행. */
    public record Snapshot(AccountStatus status, long version, String devAiAccess) {
    }

    private AccountStatusLedgerPort ledger;

    /** 어댑터를 우회해 계정 행을 직접 쓴다. {@code devAiAccessOrNull}이 null이면 부여 값이 없는 상태다. */
    protected abstract void seedAccount(UUID accountId, AccountStatus status, long version, String devAiAccessOrNull)
            throws Exception;

    /** 어댑터를 우회해 계정 행을 직접 읽는다. 행이 없으면 null이다. */
    protected abstract Snapshot readBack(UUID accountId) throws Exception;

    @BeforeEach
    void openLedger() throws Exception {
        ledger = createPort();
    }

    @AfterEach
    void closeLedger() throws Exception {
        release(ledger);
    }

    @Test
    void missingAccountThrowsNotFoundAndNeverRunsWork() {
        AtomicBoolean workRan = new AtomicBoolean(false);

        assertThatThrownBy(() -> ledger.withLockedAccount(UUID.randomUUID(), view -> {
            workRan.set(true);
            return null;
        })).isInstanceOf(AccountStatusNotFoundException.class);

        assertThat(workRan).isFalse();
    }

    @Test
    void lockedViewMatchesSeedWhenDevAiAccessIsAbsent() throws Exception {
        UUID account = UUID.randomUUID();
        seedAccount(account, AccountStatus.ACTIVE, 7L, null);

        LockedView view = viewOf(account);

        assertThat(view.status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(view.version()).isEqualTo(7L);
        assertThat(view.devAiAccess()).isNull();
    }

    @Test
    void lockedViewMatchesSeedWhenDevAiAccessIsGranted() throws Exception {
        UUID account = UUID.randomUUID();
        seedAccount(account, AccountStatus.ACTIVE, 3L, "GRANTED");

        LockedView view = viewOf(account);

        assertThat(view.status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(view.version()).isEqualTo(3L);
        assertThat(view.devAiAccess()).isEqualTo("GRANTED");
    }

    @Test
    void grantReturnsWorkValueAndWritesOnlyDevAiAccessAndNextVersion() throws Exception {
        UUID account = UUID.randomUUID();
        seedAccount(account, AccountStatus.ACTIVE, 4L, null);

        String returned = ledger.withLockedAccount(account, view -> {
            view.recordDevAiAccess("GRANTED", view.version() + 1);
            return "grant-result";
        });

        assertThat(returned).isEqualTo("grant-result");
        Snapshot after = readBack(account);
        assertThat(after.devAiAccess()).isEqualTo("GRANTED");
        assertThat(after.version()).isEqualTo(5L);
        assertThat(after.status()).isEqualTo(AccountStatus.ACTIVE);
    }

    @Test
    void workThatThrowsAfterRecordingPropagatesAndWritesNothing() throws Exception {
        UUID account = UUID.randomUUID();
        seedAccount(account, AccountStatus.ACTIVE, 2L, null);
        IllegalArgumentException boom = new IllegalArgumentException("work failed after recording");

        assertThatThrownBy(() -> ledger.withLockedAccount(account, view -> {
            view.recordDevAiAccess("GRANTED", view.version() + 1);
            throw boom;
        })).isSameAs(boom);

        assertThat(readBack(account)).isEqualTo(new Snapshot(AccountStatus.ACTIVE, 2L, null));
    }

    @Test
    void nonIncreasingVersionIsRejectedWithoutWriting() throws Exception {
        UUID account = UUID.randomUUID();
        seedAccount(account, AccountStatus.ACTIVE, 5L, null);

        assertThatThrownBy(() -> ledger.withLockedAccount(account, view -> {
            view.recordDevAiAccess("GRANTED", view.version());
            return null;
        })).isInstanceOf(IllegalStateException.class);

        assertThat(readBack(account)).isEqualTo(new Snapshot(AccountStatus.ACTIVE, 5L, null));
    }

    private LockedView viewOf(UUID account) {
        LockedView[] captured = new LockedView[1];
        ledger.withLockedAccount(account, view -> {
            captured[0] = new LockedView(view.status(), view.version(), view.devAiAccess());
            return null;
        });
        return captured[0];
    }

    /** 잠금 안에서 본 값을 작업 밖으로 옮기는 값 객체. */
    private record LockedView(AccountStatus status, long version, String devAiAccess) {
    }
}
