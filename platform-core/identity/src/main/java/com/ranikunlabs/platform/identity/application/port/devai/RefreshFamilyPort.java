package com.ranikunlabs.platform.identity.application.port.devai;

import com.ranikunlabs.platform.identity.core.LoginEvidence;

import java.util.UUID;

/**
 * Dev AI refresh family 포트(계약 §4.1~§4.5, Owner D7).
 *
 * <p>family는 로그인 한 번으로 시작해 회전마다 새 refresh 토큰을 낸다. 한 토큰은 한 번만 쓸 수 있다.
 * 소비된 토큰이 다시 오면 같은 family를 폐기한다(재사용 탐지). grace 기간은 없다(DEC-105).
 *
 * <p>MCP refresh(OAuth Lambda)의 키 공간·family·RevokedChain·revokeRequested 예외와는 분리되어 있다.
 * 이 포트는 MCP 예외를 적용하지 않는다. 회수 판정은 계정 마커(revokedAfter·mcpRevokedAfter)와 family 폐기 기록만 본다.
 *
 * <p>판정 시각은 어댑터가 주입받은 Clock으로 읽는다. 호출자가 시각을 넘기지 않는다.
 */
public interface RefreshFamilyPort {

    /**
     * 제시된 토큰이 속한 family를 읽기만 한다(소비하지 않는다). 로그아웃이 현재 family만 폐기할 때 쓴다.
     * 토큰이 없으면 비어 있다. 저장소 장애는 {@link RefreshFamilyStoreException}이다.
     */
    java.util.Optional<FamilyRef> resolveFamily(RefreshMaterial presented);

    /**
     * 로그인 시 family를 새로 만든다. 계정 상태·회수 표식 조건을 같은 트랜잭션에서 확인한다. 로그인 증거는 이때 한 번만
     * 기록한다. opening의 감사도 같은 트랜잭션이라 감사를 못 쓰면 세션이 열리지 않는다.
     */
    OpenResult open(UUID accountId, RefreshMaterial initial, SessionOpening opening);

    /** 연결 동의에 쓸 증거를 남기지 않는 로그인. */
    default OpenResult open(UUID accountId, RefreshMaterial initial) {
        return open(accountId, initial, SessionOpening.PLAIN);
    }

    /**
     * 제시된 토큰을 소비하고 새 토큰으로 바꾼다. 소비·family 상태·계정 상태·회수 표식은 한 트랜잭션에서 조건으로 확인한다.
     * 제시된 토큰이 없으면 {@link RotationResult.Invalid}, 이미 소비됐으면 family를 폐기하고 {@link RotationResult.Reused}다.
     */
    RotationResult rotate(RefreshMaterial presented, RefreshMaterial next);

    /**
     * family를 폐기한다(이미 폐기됐으면 성공). 재사용 탐지와 계정 차단 경로에서 쓴다.
     *
     * @throws RefreshFamilyStoreException 저장소 장애. 호출자는 폐기 성공으로 간주하지 않는다.
     */
    void revokeFamily(UUID accountId, String familyId, String reason);

    /** {@link #open} 결과. 발급 실패 원인은 판정 경로(401/403/503)와 1:1로 맞춘다. */
    sealed interface OpenResult permits OpenResult.Opened, OpenResult.AccountDenied,
            OpenResult.EntitlementDenied, OpenResult.Unavailable {

        record Opened(String familyId, long absoluteExpiresAt) implements OpenResult {
        }

        /** 계정 상태가 ACTIVE가 아니거나 devAiAccess가 GRANTED가 아니거나 회수 마커가 family 생성 시각 이후다. 401. */
        record AccountDenied() implements OpenResult {
        }

        /** 회수 표식(REVOKE_PENDING#)이 미완료다. 403. */
        record EntitlementDenied() implements OpenResult {
        }

        /** 저장소 장애 또는 무작위 키 충돌이다. 503. 폐기는 하지 않는다. */
        record Unavailable() implements OpenResult {
        }
    }

    /** {@link #rotate} 결과. */
    sealed interface RotationResult permits RotationResult.Rotated, RotationResult.Reused,
            RotationResult.Invalid, RotationResult.AccountDenied, RotationResult.EntitlementDenied,
            RotationResult.Unavailable {

        /** login은 family를 만들 때의 값 그대로다. 갱신은 로그인이 아니다. */
        record Rotated(UUID accountId, String familyId, long absoluteExpiresAt, LoginEvidence login) implements RotationResult {
        }

        /** 소비된 토큰이 다시 왔다. family를 폐기했다. 401. */
        record Reused(String familyId) implements RotationResult {
        }

        /** 토큰이 없거나 family가 폐기·절대 만료됐거나 유휴 만료됐다. 401. */
        record Invalid() implements RotationResult {
        }

        /** 계정 상태·회수 마커 조건이 실패했다. family를 폐기 시도한 뒤 401. */
        record AccountDenied() implements RotationResult {
        }

        /** 회수 표식이 미완료다. family는 폐기하지 않는다. 403. */
        record EntitlementDenied() implements RotationResult {
        }

        /** 저장소 장애·타임아웃·충돌 재시도 상한·무작위 키 충돌·알 수 없는 스키마다. 폐기하지 않는다. 503. */
        record Unavailable() implements RotationResult {
        }
    }
}
