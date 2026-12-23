package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.DevVerificationMailbox;
import org.springframework.context.ApplicationContext;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 시험 전용. DEV 우편함은 서비스 묶음의 공개 접근자가 아니라 sender=dev일 때만 생기는 별도 Bean이다.
 * 시험은 컨텍스트에서 꺼낸 서비스 묶음과 우편함을 여기서 짝지어 본다.
 */
final class DevMailboxes {
    private static final Map<DevAiAuthServices, DevVerificationMailbox> BY_SERVICES = new ConcurrentHashMap<>();

    /** 시험 설정의 현재 약관(1.0)에 한 정상 동의. */
    static final com.ranikunlabs.platform.identity.application.devai.DevAiSignupService.Agreement AGREED =
            new com.ranikunlabs.platform.identity.application.devai.DevAiSignupService.Agreement(true, true, "1.0");

    private DevMailboxes() {
    }

    static DevAiAuthServices services(ApplicationContext context) {
        DevAiAuthServices services = context.getBean(DevAiAuthServices.class);
        BY_SERVICES.put(services, context.getBean(DevVerificationMailbox.class));
        return services;
    }

    static DevVerificationMailbox of(DevAiAuthServices services) {
        return BY_SERVICES.get(services);
    }
}
