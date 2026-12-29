package com.ranikunlabs.platform.identity.core;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 서버의 약관 목록(인증 계약 부록 O.5, RPL-557). 가입과 재동의가 요구하는 약관 버전은 여기서만 정한다.
 *
 * <p>설정 형식: {@code 버전|시행일|재동의여부}를 {@code ;}로 잇는다. 예: {@code 1.0|2026-01-01|reagree;1.1|2026-03-01|notice}.
 * 시행일은 한국 시간 그날 0시다. {@code reagree}는 기존 이용자의 재동의가 필요한 변경, {@code notice}는 필요 없는 변경이다.
 * 오래된 순서로 적고 지난 버전을 지우지 않는다. 지우면 그 버전에 한 동의를 찾지 못해 다시 묻게 된다.
 *
 * <p>현재 버전은 요청 시각으로 매번 판정한다. 시행일이 되면 재기동 없이 바뀐다.
 */
public final class TermsCatalog {

    public record Version(String version, Instant effectiveAt, boolean reagreementRequired) {
    }

    /** 확인 두 개와 약관 버전의 판정. */
    public enum Check {
        ACCEPTED,
        /** 연령 확인이나 약관 동의가 없다. */
        CONSENT_REQUIRED,
        /** 동의한 버전이 현재 약관이 아니다. */
        TERMS_CHANGED,
        /** 시행 중인 약관이 없다. 동의를 받을 수 없으므로 가입도 할 수 없다. */
        UNAVAILABLE
    }

    /**
     * 가입 요청에 고지 버전 필드가 없으면 이 값을 본 것으로 본다(RPL-673). 필드를 모르는 이전 화면은 1.0만 보여 줬다.
     */
    public static final String LEGACY_SHOWN_NOTICE_VERSION = "1.0";

    public static final TermsCatalog EMPTY = new TermsCatalog(List.of(), "");

    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final Pattern VERSION = Pattern.compile("^[A-Za-z0-9._-]{1,32}$");

    private final List<Version> versions;
    private final String privacyNoticeVersion;

    private TermsCatalog(List<Version> versions, String privacyNoticeVersion) {
        this.versions = List.copyOf(versions);
        this.privacyNoticeVersion = privacyNoticeVersion;
    }

    /** 둘 다 비어 있으면 {@link #EMPTY}다. 하나만 있거나 형식이 틀리면 기동을 거부한다. */
    public static TermsCatalog parse(String terms, String privacyNoticeVersion) {
        boolean noTerms = terms == null || terms.isBlank();
        boolean noNotice = privacyNoticeVersion == null || privacyNoticeVersion.isBlank();
        if (noTerms && noNotice) {
            return EMPTY;
        }
        if (noTerms || noNotice || !VERSION.matcher(privacyNoticeVersion).matches()) {
            throw invalid("terms and privacy-notice-version must be set together in a valid form");
        }
        List<Version> parsed = new ArrayList<>();
        for (String entry : terms.split(";", -1)) {
            String[] parts = entry.trim().split("\\|", -1);
            if (parts.length != 3 || !VERSION.matcher(parts[0]).matches()
                    || !(parts[2].equals("reagree") || parts[2].equals("notice"))) {
                throw invalid("each terms entry must be version|yyyy-MM-dd|reagree or notice");
            }
            Instant effectiveAt;
            try {
                effectiveAt = LocalDate.parse(parts[1]).atStartOfDay(ZONE).toInstant();
            } catch (java.time.DateTimeException badDate) {
                throw invalid("a terms effective date is not a calendar date");
            }
            if (parsed.stream().anyMatch(v -> v.version().equals(parts[0]) || !v.effectiveAt().isBefore(effectiveAt))) {
                throw invalid("terms versions must be unique and ordered by effective date");
            }
            parsed.add(new Version(parts[0], effectiveAt, parts[2].equals("reagree")));
        }
        return new TermsCatalog(parsed, privacyNoticeVersion);
    }

    public boolean isEmpty() {
        return versions.isEmpty();
    }

    /** 화면이 보여 준 개인정보 고지의 버전. 동의가 아니라 무엇을 보였는지의 기록에만 쓴다. */
    public String privacyNoticeVersion() {
        return privacyNoticeVersion;
    }

    /** 시행 중인 버전들. 오래된 순서다. */
    public List<Version> effective(Instant now) {
        Objects.requireNonNull(now);
        return versions.stream().filter(v -> !v.effectiveAt().isAfter(now)).toList();
    }

    public Optional<Version> current(Instant now) {
        List<Version> effective = effective(now);
        return effective.isEmpty() ? Optional.empty() : Optional.of(effective.get(effective.size() - 1));
    }

    /** 이 중 하나에 한 동의가 있으면 다시 묻지 않는다: 재동의가 필요한 가장 최근 버전과 그 뒤의 버전. */
    public List<Version> stillValid(Instant now) {
        List<Version> effective = effective(now);
        int from = 0;
        for (int i = 0; i < effective.size(); i++) {
            if (effective.get(i).reagreementRequired()) {
                from = i;
            }
        }
        return effective.subList(from, effective.size());
    }

    /** 재동의 등 가입이 아닌 경로의 판정. 고지 버전은 보지 않는다. */
    public Check check(boolean ageConfirmed, boolean termsAgreed, String termsVersion, Instant now) {
        return judge(ageConfirmed, termsAgreed, termsVersion, null, now);
    }

    /**
     * 가입 요청의 판정(RPL-673). 약관 버전 검사와 같은 자리에서, 화면이 보여 준 개인정보 고지 버전이 서버 설정과 같은지도 본다.
     * 불일치는 약관 불일치와 같은 {@link Check#TERMS_CHANGED}다. 호출자는 계정·메일·동의 기록을 만들기 전에 이 결과로 멈춘다.
     */
    public Check checkSignup(boolean ageConfirmed, boolean termsAgreed, String termsVersion, String shownNoticeVersion, Instant now) {
        return judge(ageConfirmed, termsAgreed, termsVersion, Objects.requireNonNull(shownNoticeVersion), now);
    }

    private Check judge(boolean ageConfirmed, boolean termsAgreed, String termsVersion, String shownNoticeVersion, Instant now) {
        if (!ageConfirmed || !termsAgreed) {
            return Check.CONSENT_REQUIRED;
        }
        Optional<Version> current = current(now);
        if (current.isEmpty()) {
            return Check.UNAVAILABLE;
        }
        if (!current.get().version().equals(termsVersion)) {
            return Check.TERMS_CHANGED;
        }
        if (shownNoticeVersion != null && !shownNoticeVersion.equals(privacyNoticeVersion)) {
            return Check.TERMS_CHANGED;
        }
        return Check.ACCEPTED;
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException("platform.identity.dev-ai-auth: " + message);
    }
}
