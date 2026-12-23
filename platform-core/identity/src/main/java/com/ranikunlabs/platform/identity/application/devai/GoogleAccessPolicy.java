package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;

import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Google 로그인을 쓸 수 있는 이용자의 범위(RPL-557). 가입·로그인·연결·해제 용도에 똑같이 적용한다.
 *
 * <p>{@code restricted}는 목록에 있는 이메일만, {@code open}은 모두 허용한다. 기본값은 없다. 목록에는 이메일 원문이 아니라
 * 이메일 인덱스 키와 같은 값({@code <keyId>#<hex 64자>})을 둔다. 설정이 틀리면 기동에 실패한다.
 * 이 판정은 로그인을 허용할지만 정한다. 이메일이 같다는 이유로 계정을 연결하지 않는다.
 */
public final class GoogleAccessPolicy {

    static final String RESTRICTED = "restricted";
    static final String OPEN = "open";

    private final Set<String> allowed;
    private final EmailIndexKeyer keyer;

    /** allowed가 null이면 모두 허용한다. */
    private GoogleAccessPolicy(Set<String> allowed, EmailIndexKeyer keyer) {
        this.allowed = allowed;
        this.keyer = keyer;
    }

    public static GoogleAccessPolicy open() {
        return new GoogleAccessPolicy(null, null);
    }

    /** 설정값은 예외 메시지에 싣지 않는다. */
    public static GoogleAccessPolicy parse(String mode, String allowedEmailHashes, String keyId, EmailIndexKeyer keyer) {
        String list = allowedEmailHashes == null ? "" : allowedEmailHashes;
        if (OPEN.equals(mode)) {
            if (!list.isBlank()) {
                throw new IllegalStateException("Google access mode is open but an allowed email list is set");
            }
            return open();
        }
        if (!RESTRICTED.equals(mode)) {
            throw new IllegalStateException("Google login is enabled but its access mode is not exactly restricted or open");
        }
        // -1: 끝의 빈 항목도 형식 오류로 본다.
        String[] entries = list.split(",", -1);
        Pattern format = Pattern.compile(Pattern.quote(keyId) + "#[0-9a-f]{64}");
        for (String entry : entries) {
            if (!format.matcher(entry).matches()) {
                throw new IllegalStateException(
                        "Google access mode is restricted but the allowed email list is empty, malformed, or made with another email key id");
            }
        }
        return new GoogleAccessPolicy(Set.of(java.util.Arrays.stream(entries).distinct().toArray(String[]::new)), Objects.requireNonNull(keyer));
    }

    /** @throws RuntimeException 키를 읽지 못했을 때. 호출자는 거부해야 한다. */
    boolean allows(String normalizedEmail) {
        return allowed == null || allowed.contains(keyer.indexKey(normalizedEmail));
    }

    @Override
    public String toString() {
        return "GoogleAccessPolicy[" + (allowed == null ? OPEN : RESTRICTED) + "]";
    }
}
