package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DEV 전용 인증 코드 우편함. 코드를 로그로 남기지 않고 메모리 저장소에만 둔다. {@link #peek}가 DEV 전용 조회 경로다.
 * 이 클래스는 PROD에서 만들 수 없다({@link DevAiEnvironmentGuard}가 설정 단계에서 기동을 막는다).
 * 알려진 한계: 프로세스 메모리라 여러 인스턴스·재시작에서는 공유되지 않는다. DEV 종단 시험용 공유 저장소와
 * HTTP 조회 경로는 이 Draft에 없다(코드를 반환하는 엔드포인트는 Owner 확인 대상).
 */
public final class DevVerificationMailbox implements VerificationCodeSender {

    private final Map<String, String> codes = new ConcurrentHashMap<>();
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> counts = new ConcurrentHashMap<>();

    @Override
    public void send(String normalizedEmail, String code, long ttlSeconds) {
        codes.put(normalizedEmail, code);
        counts.computeIfAbsent(normalizedEmail, k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
    }

    private final Map<String, java.util.concurrent.atomic.AtomicInteger> notices = new ConcurrentHashMap<>();

    @Override
    public void notifyRegistrationNotCreated(String normalizedEmail) {
        notices.computeIfAbsent(normalizedEmail, k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
    }

    /** "가입이 만들어지지 않았다" 안내를 받은 횟수. DEV 시험 전용이다. */
    public int noticeCount(String normalizedEmail) {
        var count = notices.get(normalizedEmail);
        return count == null ? 0 : count.get();
    }

    /** 지금까지 보낸 메일 수. DEV 시험 전용(동시 재발급이 메일 한 통만 보내는지 확인한다). */
    public int sentCount(String normalizedEmail) {
        var count = counts.get(normalizedEmail);
        return count == null ? 0 : count.get();
    }

    /** 마지막으로 보낸 코드. DEV 시험·개발 도구 전용이다. */
    public Optional<String> peek(String normalizedEmail) {
        return Optional.ofNullable(codes.get(normalizedEmail));
    }

    @Override
    public String toString() {
        return "DevVerificationMailbox[redacted]";
    }
}
