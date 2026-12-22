package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.UUID;

/**
 * Google 검증 이메일로 계정을 확정하는 포트(RPL-557). 저장 원자성은 구현이 Transact로 보장한다.
 *
 * <p>규칙: 외부 계정 잠금 EXT#google#sub가 있으면 그 계정으로 로그인한다(이메일 조건 없음).
 * 없으면 이메일 권위 조건을 먼저 본다. {@code emailAuthoritative}가 false면 가입·인수·연결 판정을 하지 않는다({@link NotAuthoritative}).
 * 권위가 있을 때 EMAIL# 잠금이 인증 완료(verifiedAt)이거나 표식(legacyUnverified)이 있으면 {@link EmailInUse}(자동 연결 금지).
 * 없거나 표식 없는 인증 전 잠금만 있으면 새 계정을 만들고 잠금을 인수한다. 새 계정은 ACTIVE이고 devAiAccess=GRANTED다(Open Beta, RPL-446).
 */
public interface GoogleAccountPort {

    /**
     * @param sub                 Google 계정 고유 식별자(id_token sub). 검증된 값만 넘어온다.
     * @param normalizedEmail     email_verified=true인 이메일(정규화 완료)
     * @param candidateAccountId  신규 가입일 때 쓸 계정 ID(호출자가 만든다)
     * @param emailAuthoritative  도메인(gmail.com·googlemail.com) 또는 hd claim으로 이메일 권위가 확인됐는지
     */
    Resolution resolve(String sub, String normalizedEmail, UUID candidateAccountId, long now, boolean emailAuthoritative);

    sealed interface Resolution permits Linked, Created, EmailInUse, NotAuthoritative, SignupClosed {
    }

    record Linked(UUID accountId) implements Resolution {
    }

    record Created(UUID accountId) implements Resolution {
    }

    record EmailInUse() implements Resolution {
    }

    /** 이메일 권위가 없어 가입·인수·이메일 중복 판정을 하지 않았다. 쓰기는 없었다. */
    record NotAuthoritative() implements Resolution {
    }

    /**
     * 가입 스위치가 꺼져 있어 새 계정을 만들지 않았다(platform.identity.dev-ai-auth.signup-enabled=false). 쓰기는 없었다.
     * 기존 계정(외부 계정 잠금으로 연결된 계정)의 로그인은 이 결과가 되지 않는다. 그 판정은 {@link Linked}가 먼저 한다.
     */
    record SignupClosed() implements Resolution {
    }
}
