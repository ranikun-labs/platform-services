package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeMailer;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** DEV 전용 연결 확인 우편함. 메모리에만 두고 로그로 남기지 않는다. sender=dev이고 DEV 가드를 통과할 때만 만든다. */
public final class DevConnectCodeMailbox implements ConnectCodeMailer {

    public record Mail(String email, String appName, String code) {
        @Override
        public String toString() {
            return "Mail[redacted]";
        }
    }

    private final List<Mail> mails = new CopyOnWriteArrayList<>();

    @Override
    public void send(String email, String appName, String code, long ttlSeconds) {
        mails.add(new Mail(email, appName, code));
    }

    /** 이 주소로 보낸 메일(보낸 순서). DEV 시험 전용이다. */
    public List<Mail> sentTo(String email) {
        return mails.stream().filter(mail -> mail.email().equals(email)).toList();
    }
}
