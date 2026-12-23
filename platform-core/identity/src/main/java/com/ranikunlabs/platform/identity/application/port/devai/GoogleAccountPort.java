package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.UUID;

/**
 * Google 검증 이메일로 계정을 확정하는 포트(RPL-557). 저장 원자성은 구현이 Transact로 보장한다.
 *
 * <p>규칙: 외부 계정 잠금 EXT#google#sub가 있으면 그 계정으로 로그인한다(이메일 조건 없음).
 * 없으면 이메일 권위 조건을 먼저 본다. {@code emailAuthoritative}가 false면 가입·인수·연결 판정을 하지 않는다({@link NotAuthoritative}).
 * 권위가 있을 때 EMAIL# 잠금이 인증 완료(verifiedAt)이거나 표식(legacyUnverified)이 있으면 {@link EmailInUse}(자동 연결 금지).
 * 없거나 표식 없는 인증 전 잠금만 있으면 가입할 수 있다({@link SignupEligible}). 계정 생성과 잠금 인수는 연령 확인과 약관 동의를 받은 뒤
 * {@link #confirmSignup}에서만 한다. 새 계정은 ACTIVE이고 devAiAccess=GRANTED다(Open Beta, RPL-446).
 */
public interface GoogleAccountPort {

    /**
     * @param sub                 Google 계정 고유 식별자(id_token sub). 검증된 값만 넘어온다.
     * @param normalizedEmail     email_verified=true인 이메일(정규화 완료)
     * @param emailAuthoritative  도메인(gmail.com·googlemail.com) 또는 hd claim으로 이메일 권위가 확인됐는지
     */
    Resolution resolve(String sub, String normalizedEmail, boolean emailAuthoritative);

    /**
     * 연령 확인과 약관 동의를 받은 뒤 계정을 만든다(부록 O.4). 대기 소비, 가입 쓰기, 동의 기록이 한 트랜잭션이다. 이메일 잠금과 외부 계정은
     * 콜백 때 읽은 값이 아니라 이 시점의 값으로 다시 확인한다.
     *
     * @param pendingHash        소비할 가입 대기
     * @param candidateAccountId 새 계정에 쓸 ID(호출자가 만든다)
     */
    Confirmation confirmSignup(String pendingHash, String sub, String normalizedEmail, UUID candidateAccountId, long now, TermsConsent consent);

    sealed interface Confirmation permits Created, PendingGone, EmailInUse, SignupClosed, TakeoverRefused {
    }

    /** 대기가 만료·소비됐거나 그 사이 이 외부 계정이 연결됐다. */
    record PendingGone() implements Confirmation {
    }

    /** 새로 가입할 수 있다. 아무것도 쓰지 않았고 잠금도 인수하지 않았다. */
    record SignupEligible() implements Resolution {
    }

    /**
     * 계정을 확정한 뒤의 거부를 감사에 남긴다(부록 M.4). 사건 이름·계정·시각·결과·진입 종류만 쓴다.
     *
     * @param action 고정 사건 이름
     * @param entry  web 또는 connect
     * @throws com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException 저장소 장애. 호출자의 거부는 그대로다.
     */
    void recordRefusal(UUID accountId, String action, String entry, long now);

    sealed interface Resolution permits Linked, SignupEligible, EmailInUse, NotAuthoritative, SignupClosed {
    }

    record Linked(UUID accountId) implements Resolution {
    }

    record Created(UUID accountId) implements Confirmation {
    }

    /** @param accountId 같은 이메일의 잠금을 가진 계정(인증을 마쳤거나 표식이 있음). 감사에만 쓰고 응답에는 싣지 않는다. */
    record EmailInUse(UUID accountId) implements Resolution, Confirmation {
    }

    /**
     * 인증 전 잠금의 주인이 인수할 수 있는 상태가 아니다: INACTIVE가 아니거나, 이용 자격이 회수됐거나, 회수 미완료 표식이 있다.
     * 쓰기는 없었다.
     */
    record TakeoverRefused() implements Confirmation {
    }

    /** 이메일 권위가 없어 가입·인수·이메일 중복 판정을 하지 않았다. 쓰기는 없었다. */
    record NotAuthoritative() implements Resolution {
    }

    /**
     * 가입 스위치가 꺼져 있어 새 계정을 만들지 않았다(platform.identity.dev-ai-auth.signup-enabled=false). 쓰기는 없었다.
     * 기존 계정(외부 계정 잠금으로 연결된 계정)의 로그인은 이 결과가 되지 않는다. 그 판정은 {@link Linked}가 먼저 한다.
     */
    record SignupClosed() implements Resolution, Confirmation {
    }
}
