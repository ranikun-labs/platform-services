package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetMailer;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** DEV 전용 재설정 우편함. 메모리에만 두고 로그로 남기지 않는다. sender=dev이고 DEV 가드를 통과할 때만 만든다. */
public final class DevPasswordResetMailbox implements PasswordResetMailer {

    public enum Kind { CODE, GOOGLE_NOTICE, CHANGED }

    public record Mail(Kind kind, String email, String loginId, String code) {
        @Override
        public String toString() {
            return "Mail[redacted]";
        }
    }

    private final List<Mail> mails = new CopyOnWriteArrayList<>();

    @Override
    public void prepare() {
    }

    @Override
    public void sendCode(String email, String loginId, String code, long ttlSeconds) {
        mails.add(new Mail(Kind.CODE, email, loginId, code));
    }

    @Override
    public void sendCodeForEmailLogin(String email, String code, long ttlSeconds) {
        mails.add(new Mail(Kind.CODE, email, null, code));
    }

    @Override
    public void sendGoogleNotice(String email) {
        mails.add(new Mail(Kind.GOOGLE_NOTICE, email, null, null));
    }

    @Override
    public void sendChanged(String email, Instant changedAt) {
        mails.add(new Mail(Kind.CHANGED, email, null, null));
    }

    /** 이 주소로 보낸 메일(보낸 순서). DEV 시험 전용이다. */
    public List<Mail> sentTo(String email) {
        return mails.stream().filter(mail -> mail.email().equals(email)).toList();
    }
}
