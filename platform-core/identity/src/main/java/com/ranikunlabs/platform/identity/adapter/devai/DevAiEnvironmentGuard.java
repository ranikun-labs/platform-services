package com.ranikunlabs.platform.identity.adapter.devai;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/**
 * DEV 전용 어댑터(코드 우편함)의 기동 조건. PROD 프로필에서는 기동에 실패한다(fail-closed).
 * 환경 이름({@code platform.identity.dev-ai-auth.environment})은 설정 필수값이고 dev·local·test만 허용한다.
 * 그와 별개로 활성 프로필에 prod 계열 이름이 하나라도 있으면 환경 이름과 무관하게 거부한다.
 */
public final class DevAiEnvironmentGuard {

    static final Set<String> ALLOWED_ENVIRONMENTS = Set.of("dev", "local", "test");
    static final Set<String> PRODUCTION_PROFILES = Set.of("prod", "production", "prd", "live");

    private DevAiEnvironmentGuard() {
    }

    public static void requireDevOnly(String environment, Collection<String> activeProfiles) {
        if (environment == null || !ALLOWED_ENVIRONMENTS.contains(environment.trim().toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException(
                    "the DEV-only verification sender requires platform.identity.dev-ai-auth.environment to be dev, local, or test");
        }
        for (String profile : activeProfiles) {
            if (profile != null && PRODUCTION_PROFILES.contains(profile.trim().toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException("the DEV-only verification sender must not start under a production profile");
            }
        }
    }
}
