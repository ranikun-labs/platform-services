package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * store=dynamodb에서 사본(mirror)과 원장이 같은 DynamoDB 항목이다. 부여는 원장 커밋이 이미 그 항목에 쓴다.
 * 그래서 {@code replaceDevAiIfUnchanged}는 두 번째 쓰기를 하지 않고, 항목이 기대한 값과 버전으로 커밋됐는지 읽어 확인만 한다.
 * 나머지 쓰기는 모두 위임한다. 확인이 실패하면 호출자는 ALERT를 기록한다(부여는 이미 커밋된 상태다).
 */
public final class DynamoCommittedGrantMirror implements AccountStatusMirrorPort {

    private final AccountStatusMirrorPort delegate;

    public DynamoCommittedGrantMirror(AccountStatusMirrorPort delegate) {
        this.delegate = Objects.requireNonNull(delegate);
    }

    @Override
    public Optional<AccountStatusMirror> read(UUID accountId) {
        return delegate.read(accountId);
    }

    @Override
    public boolean createIfAbsent(UUID accountId, AccountStatusMirror next) {
        return delegate.createIfAbsent(accountId, next);
    }

    @Override
    public boolean replaceIfUnchanged(UUID accountId, AccountStatusMirror expected, AccountStatusMirror next) {
        return delegate.replaceIfUnchanged(accountId, expected, next);
    }

    @Override
    public boolean activateIfSuspended(UUID accountId, long readVersion, long nextVersion) {
        return delegate.activateIfSuspended(accountId, readVersion, nextVersion);
    }

    @Override
    public boolean replaceDevAiIfUnchanged(
            UUID accountId,
            AccountStatusMirror expected,
            String nextDevAiAccess,
            long nextVersion,
            Long nextMcpRevokedAfter
    ) {
        if (nextMcpRevokedAfter != null) {
            return false;
        }
        return delegate.read(accountId)
                .filter(stored -> nextDevAiAccess.equals(stored.devAiAccess()) && stored.version() == nextVersion)
                .isPresent();
    }
}
