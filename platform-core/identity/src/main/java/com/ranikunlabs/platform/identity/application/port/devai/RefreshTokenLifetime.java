package com.ranikunlabs.platform.identity.application.port.devai;

import java.time.Duration;

/**
 * Dev AI refresh 수명 정책 (Owner 확정 D7, 2026-12-17).
 *
 * <p>유휴 만료는 회전 때마다 갱신하고, 절대 만료는 family 최초 생성 시각 + {@link #ABSOLUTE}로 고정한다(회전이 연장하지 않는다).
 * 두 값 모두 저장된 시각과 주입된 Clock으로만 판정한다. DynamoDB TTL 속성은 정리용이라 판정에 쓰지 않는다.
 *
 * <p>MCP refresh의 30일/90일과는 별개 값이다. MCP 수명을 여기로 가져오지 않는다.
 * 소비 기록의 정리 여유 기간은 Owner 결정 O-2가 미확정이므로 여기 상수로 두지 않는다. 어댑터는 TTL을 절대 만료 시각으로만 쓴다.
 */
public final class RefreshTokenLifetime {

    /** 유휴 만료: 마지막 회전(또는 발급) 뒤 이 기간이 지나면 거부한다. */
    public static final Duration IDLE = Duration.ofDays(30);

    /** 절대 만료: family 최초 생성 뒤 이 기간이 지나면 어떤 회전도 거부한다. 회전으로 연장하지 않는다. */
    public static final Duration ABSOLUTE = Duration.ofDays(90);

    /** 저장 행의 schemaVersion. 이보다 큰 값은 이 코드가 해석할 수 없으므로 fail-closed한다. */
    public static final int SCHEMA_VERSION = 1;

    private RefreshTokenLifetime() {
    }
}
