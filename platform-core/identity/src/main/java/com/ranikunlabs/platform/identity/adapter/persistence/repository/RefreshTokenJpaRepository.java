package com.ranikunlabs.platform.identity.adapter.persistence.repository;

import com.ranikunlabs.platform.identity.adapter.persistence.entity.RefreshTokenEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/** Internal JPA repository for refresh-token sessions. */
public interface RefreshTokenJpaRepository extends JpaRepository<RefreshTokenEntity, Long> {

    Optional<RefreshTokenEntity> findByRefreshToken(String refreshToken);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select refreshToken from RefreshTokenEntity refreshToken "
            + "where refreshToken.refreshToken = :refreshToken")
    Optional<RefreshTokenEntity> findByRefreshTokenForUpdate(@Param("refreshToken") String refreshToken);

    Optional<RefreshTokenEntity> findByAccountId(UUID accountId);

    /**
     * 계정의 세션을 한 번의 DELETE 문으로 지운다. 파생 삭제(deleteByAccountId)와 달리 행이 이미 없어도 예외가 나지 않고
     * 0을 돌려준다(멱등). 회전 트랜잭션이 잡은 행 잠금 뒤에서 기다렸다가 갱신된 행을 그대로 지운다(PostgreSQL DELETE 재평가).
     *
     * <p>flushAutomatically: 같은 트랜잭션의 미반영 변경을 먼저 보낸 뒤 지운다.
     * clearAutomatically 는 쓰지 않는다: 바깥 트랜잭션이 가진 관리 엔티티를 분리하면 그 변경이 소실된다.
     * 호출자는 어댑터 자체 트랜잭션(로그아웃, AccountStatusTransitionService.block)뿐이라 같은 행을 이 트랜잭션에서 읽지 않는다.
     */
    @Modifying(flushAutomatically = true)
    @Query("delete from RefreshTokenEntity refreshToken where refreshToken.accountId = :accountId")
    int deleteSessionsForAccount(@Param("accountId") UUID accountId);
}
