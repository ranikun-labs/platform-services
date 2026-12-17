package com.ranikunlabs.platform.identity.adapter.devai;

import org.springframework.core.env.Environment;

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
    /**
     * 실행 방식을 나타낼 뿐 환경을 구분하지 않는 프로필. Lambda 진입점(StreamLambdaHandler)이 DEV와 PROD 모두에서 이 프로필을 강제하므로
     * 허용 목록에 넣되, 이것만으로는 DEV임을 증명하지 못한다. 환경 구분은 {@code environment} 설정값이 한다.
     */
    static final Set<String> NEUTRAL_PROFILES = Set.of("lambda");
    static final Set<String> PRODUCTION_MARKERS = Set.of("prod", "prd", "production", "live");
    /** 배포 환경 표지. 선례 가드(CarelogRegistration, IdentityPersistence)와 같은 세 값을 본다. */
    static final String[] DEPLOYMENT_LABELS = {"PLATFORM_ENVIRONMENT", "platform.environment", "platform.metrics.environment"};

    private DevAiEnvironmentGuard() {
    }

    public static void requireDevOnly(String environment, Collection<String> activeProfiles, Environment springEnvironment) {
        if (environment == null || !ALLOWED_ENVIRONMENTS.contains(environment.trim().toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException(
                    "the DEV-only verification sender requires platform.identity.dev-ai-auth.environment to be dev, local, or test");
        }
        // 활성 프로필 전체가 허용 목록에 있어야 한다. 프로필이 없거나 하나라도 목록 밖이면, 또는 prod 계열 문자열을
        // 포함하면 거부한다(정확 일치만 보지 않는다).
        if (activeProfiles == null || activeProfiles.isEmpty()) {
            throw new IllegalStateException("the DEV-only verification sender requires an explicit dev, local, or test profile");
        }
        boolean explicitDevProfile = false;
        for (String profile : activeProfiles) {
            String normalized = profile == null ? "" : profile.trim().toLowerCase(Locale.ROOT);
            explicitDevProfile |= ALLOWED_ENVIRONMENTS.contains(normalized);
            if (isProductionLike(normalized) || !(ALLOWED_ENVIRONMENTS.contains(normalized) || NEUTRAL_PROFILES.contains(normalized))) {
                throw new IllegalStateException(
                        "the DEV-only verification sender must not start unless every active profile is dev, local, or test");
            }
        }
        // 배포 환경 표지에 prod 계열이 하나라도 있으면 설정값이나 프로필과 무관하게 거부한다.
        for (String label : DEPLOYMENT_LABELS) {
            String value = springEnvironment == null ? null : springEnvironment.getProperty(label);
            if (value != null && isProductionLike(value.trim().toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException(
                        "the DEV-only verification sender must not start when " + label + " names a production environment");
            }
            // 값이 있는 표지는 모두 dev·local·test여야 한다(staging, release 같은 비-dev 표지도 거부).
            if (value != null && !ALLOWED_ENVIRONMENTS.contains(value.trim().toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException(
                        "the DEV-only verification sender requires " + label + " to be dev, local, or test when it is set");
            }
        }
        // 명시적 dev/local/test 프로필이 없으면(lambda만) 인프라가 넣는 PLATFORM_ENVIRONMENT가 정확히 dev여야 한다.
        if (!explicitDevProfile) {
            String deployment = springEnvironment == null ? null : springEnvironment.getProperty("PLATFORM_ENVIRONMENT");
            if (deployment == null || !"dev".equalsIgnoreCase(deployment.trim())) {
                throw new IllegalStateException(
                        "the DEV-only verification sender on a neutral (lambda) profile requires PLATFORM_ENVIRONMENT=dev");
            }
        }
    }

    private static boolean isProductionLike(String profile) {
        for (String marker : PRODUCTION_MARKERS) {
            if (profile.contains(marker)) {
                return true;
            }
        }
        return false;
    }
}
