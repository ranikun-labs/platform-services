package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link AccountStatusPort}의 DynamoDB 구현(RPL-559 단계 2, T-02). account-status 거울 항목에서 상태만 꺼낸다.
 *
 * <p>읽기는 거울 어댑터의 ConsistentRead를 그대로 쓴다. 행이 없으면 빈 값(호출 쪽이 거부한다). 알 수 없는 상태 값이나
 * 깨진 항목은 거울 어댑터가 {@code AccountStatusStoreException}으로 던지므로 여기서 허용 값으로 바꾸지 않는다(fail-closed).
 */
public class DynamoAccountStatusPortAdapter implements AccountStatusPort {

    private final AccountStatusMirrorPort mirror;

    public DynamoAccountStatusPortAdapter(AccountStatusMirrorPort mirror) {
        this.mirror = Objects.requireNonNull(mirror);
    }

    @Override
    public Optional<AccountStatus> findStatus(UUID accountId) {
        return mirror.read(accountId).map(AccountStatusMirror::status);
    }
}
