package com.ranikunlabs.platform.identity.core;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 서버의 약관·처리방침 목록(인증 계약 부록 O.5, RPL-557). 가입과 재동의가 요구하는 버전은 여기서만 정한다.
 *
 * <p>두 가지 방식이 있다.
 * <ul>
 *   <li>기존 방식: {@code TERMS}에 {@code 버전|시행일|재동의여부}를 {@code ;}로 잇고, {@code PRIVACYNOTICEVERSION}에 처리방침 버전 하나를 쓴다.
 *       처리방침은 항상 시행 중인 것으로 본다. 해시를 쓰지 않는다. 이 방식의 동작은 바뀌지 않는다.</li>
 *   <li>카탈로그 방식(RPL-393): 두 설정이 모두 정확히 {@code catalog}이면 법률 목록 파일을 읽는다. 약관과 처리방침의 버전·시행 시각·
 *       문서 해시를 여기서 정하고, 현재 버전은 요청 시각으로 매번 판정한다. 재기동이 필요 없다.
 *       파일을 읽고 해석하는 일은 어댑터가 맡고, 이 클래스는 JDK만 쓴다.</li>
 * </ul>
 *
 * <p>시각은 호출자가 한 요청에서 한 번 읽어 넘긴다.
 */
public final class TermsCatalog {

    /** 카탈로그 방식을 켜는 설정 값. TERMS와 PRIVACYNOTICEVERSION이 둘 다 정확히 이 값이어야 한다. */
    public static final String CATALOG = "catalog";

    public record Version(String version, Instant effectiveAt, boolean reagreementRequired) {
    }

    /** 처리방침 버전. 기존 방식은 시행 시각이 {@link Instant#EPOCH}이고 해시가 없다. */
    public record Notice(String version, Instant effectiveAt, String sha256) {
    }

    /**
     * 법률 목록 파일의 한 문서(카탈로그 방식). 형식 해석은 어댑터가 하고, 순서·중복·해시 형식 검사는 {@link #of}가 한다.
     *
     * @param type      {@code terms} 또는 {@code privacy}
     * @param reagree   약관만 재동의를 요구할 수 있다. 처리방침은 false여야 한다
     * @param sha256    소문자 hex 64자리의 문서 해시
     */
    public record LegalDocument(String type, String version, Instant effectiveAt, boolean reagree, String sha256) {
    }

    /** 확인 두 개와 약관 버전의 판정. */
    public enum Check {
        ACCEPTED,
        /** 연령 확인이나 약관 동의가 없다. */
        CONSENT_REQUIRED,
        /** 동의한 버전이 현재 약관이 아니다. */
        TERMS_CHANGED,
        /** 시행 중인 약관이나 처리방침이 없다. 동의를 받을 수 없으므로 가입도 할 수 없다. */
        UNAVAILABLE
    }

    /**
     * 가입 요청에 고지 버전 필드가 없으면 이 값을 본 것으로 본다(RPL-673). 필드를 모르는 이전 화면은 1.0만 보여 줬다.
     */
    public static final String LEGACY_SHOWN_NOTICE_VERSION = "1.0";

    public static final TermsCatalog EMPTY = new TermsCatalog(List.of(), List.of(), Map.of(), false);

    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final Pattern VERSION = Pattern.compile("^[A-Za-z0-9._-]{1,32}$");
    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");

    private final List<Version> versions;
    private final List<Notice> notices;
    private final Map<String, String> termsHashes;
    private final boolean catalog;

    private TermsCatalog(List<Version> versions, List<Notice> notices, Map<String, String> termsHashes, boolean catalog) {
        this.versions = List.copyOf(versions);
        this.notices = List.copyOf(notices);
        this.termsHashes = Map.copyOf(termsHashes);
        this.catalog = catalog;
    }

    /**
     * 설정에 따라 목록을 고른다. 두 설정이 모두 {@code catalog}이면 {@code documents}가 준 목록으로 카탈로그를 만든다.
     * 하나만 {@code catalog}이면 기동을 거부한다. 그 밖의 값은 기존 {@link #parse}와 같다(목록을 읽지 않는다).
     */
    public static TermsCatalog of(String terms, String privacyNoticeVersion, Supplier<List<LegalDocument>> documents) {
        boolean termsIsCatalog = CATALOG.equals(terms);
        boolean noticeIsCatalog = CATALOG.equals(privacyNoticeVersion);
        if (termsIsCatalog && noticeIsCatalog) {
            return fromDocuments(Objects.requireNonNull(documents).get());
        }
        if (termsIsCatalog || noticeIsCatalog) {
            throw invalid("terms and privacy-notice-version must both be catalog, or neither");
        }
        return parse(terms, privacyNoticeVersion);
    }

    /** 기존 방식. 둘 다 비어 있으면 {@link #EMPTY}다. 하나만 있거나 형식이 틀리면 기동을 거부한다. */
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
            } catch (DateTimeException badDate) {
                throw invalid("a terms effective date is not a calendar date");
            }
            if (parsed.stream().anyMatch(v -> v.version().equals(parts[0]) || !v.effectiveAt().isBefore(effectiveAt))) {
                throw invalid("terms versions must be unique and ordered by effective date");
            }
            parsed.add(new Version(parts[0], effectiveAt, parts[2].equals("reagree")));
        }
        return new TermsCatalog(parsed, List.of(new Notice(privacyNoticeVersion, Instant.EPOCH, null)), Map.of(), false);
    }

    /**
     * 카탈로그 목록을 검사한다. 같은 종류 안에서 버전은 유일하고 시행 시각은 목록 순서대로 엄격히 늘어난다.
     * 처리방침은 재동의를 요구할 수 없다. 해시는 소문자 hex 64자리여야 한다. 약관과 처리방침이 각각 하나 이상 있어야 한다.
     */
    private static TermsCatalog fromDocuments(List<LegalDocument> documents) {
        List<Version> terms = new ArrayList<>();
        List<Notice> notices = new ArrayList<>();
        Map<String, String> termsHashes = new HashMap<>();
        Set<String> termsSeen = new HashSet<>();
        Set<String> noticeSeen = new HashSet<>();
        for (LegalDocument doc : Objects.requireNonNull(documents)) {
            if (doc == null || doc.version() == null || !VERSION.matcher(doc.version()).matches()) {
                throw invalid("a legal document version has an invalid form");
            }
            if (doc.sha256() == null || !SHA256_HEX.matcher(doc.sha256()).matches()) {
                throw invalid("a legal document sha256 must be 64 lowercase hex characters");
            }
            if (doc.effectiveAt() == null) {
                throw invalid("a legal document needs an effective instant");
            }
            switch (doc.type() == null ? "" : doc.type()) {
                case "terms" -> {
                    if (!termsSeen.add(doc.version())) {
                        throw invalid("terms versions must be unique");
                    }
                    if (!terms.isEmpty() && !terms.get(terms.size() - 1).effectiveAt().isBefore(doc.effectiveAt())) {
                        throw invalid("terms must be listed in strictly increasing effectiveAt order");
                    }
                    terms.add(new Version(doc.version(), doc.effectiveAt(), doc.reagree()));
                    termsHashes.put(doc.version(), doc.sha256());
                }
                case "privacy" -> {
                    if (doc.reagree()) {
                        throw invalid("a privacy notice cannot require re-agreement");
                    }
                    if (!noticeSeen.add(doc.version())) {
                        throw invalid("privacy versions must be unique");
                    }
                    if (!notices.isEmpty() && !notices.get(notices.size() - 1).effectiveAt().isBefore(doc.effectiveAt())) {
                        throw invalid("privacy must be listed in strictly increasing effectiveAt order");
                    }
                    notices.add(new Notice(doc.version(), doc.effectiveAt(), doc.sha256()));
                }
                default -> throw invalid("a legal document type must be terms or privacy");
            }
        }
        if (terms.isEmpty() || notices.isEmpty()) {
            throw invalid("catalog mode needs at least one terms document and one privacy document");
        }
        return new TermsCatalog(terms, notices, termsHashes, true);
    }

    /** 카탈로그 방식인지. 기존 방식이면 false다. */
    public boolean isCatalog() {
        return catalog;
    }

    public boolean isEmpty() {
        return versions.isEmpty();
    }

    /** 시행 중인 약관 버전들. 오래된 순서다. */
    public List<Version> effective(Instant now) {
        Objects.requireNonNull(now);
        return versions.stream().filter(v -> !v.effectiveAt().isAfter(now)).toList();
    }

    public Optional<Version> current(Instant now) {
        List<Version> effective = effective(now);
        return effective.isEmpty() ? Optional.empty() : Optional.of(effective.get(effective.size() - 1));
    }

    /** 요청 시각에 시행 중인 처리방침. 기존 방식은 항상 하나다. */
    public Optional<Notice> privacyCurrent(Instant now) {
        Objects.requireNonNull(now);
        Notice latest = null;
        for (Notice notice : notices) {
            if (!notice.effectiveAt().isAfter(now)) {
                latest = notice;
            }
        }
        return Optional.ofNullable(latest);
    }

    /** 아직 시행 전인 약관(시행 시각이 지금보다 뒤). 카탈로그 방식의 조회 응답에만 쓴다. */
    public List<Version> termsUpcoming(Instant now) {
        Objects.requireNonNull(now);
        return versions.stream().filter(v -> v.effectiveAt().isAfter(now)).toList();
    }

    /** 아직 시행 전인 처리방침. 카탈로그 방식의 조회 응답에만 쓴다. */
    public List<Notice> privacyUpcoming(Instant now) {
        Objects.requireNonNull(now);
        return notices.stream().filter(n -> n.effectiveAt().isAfter(now)).toList();
    }

    /** 약관 문서 해시. 기존 방식이거나 목록에 없으면 비어 있다. 동의 기록에만 쓴다. */
    public Optional<String> termsSha256(String version) {
        return Optional.ofNullable(termsHashes.get(version));
    }

    /** 처리방침 문서 해시. 기존 방식이면 비어 있다. 동의 기록에만 쓴다. */
    public Optional<String> privacySha256(String version) {
        return notices.stream().filter(n -> n.version().equals(version)).map(Notice::sha256)
                .filter(Objects::nonNull).findFirst();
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

    /**
     * 재동의 등 가입이 아닌 경로의 판정. 고지 버전은 보지 않는다. 카탈로그 방식에서 시행 중인 처리방침이 없으면
     * 동의를 받을 수 없으므로 {@link Check#UNAVAILABLE}다.
     */
    public Check check(boolean ageConfirmed, boolean termsAgreed, String termsVersion, Instant now) {
        return judge(ageConfirmed, termsAgreed, termsVersion, null, now);
    }

    /**
     * 가입 요청의 판정(RPL-673). 약관 버전 검사와 같은 자리에서, 화면이 보여 준 개인정보 고지 버전이 요청 시각의 서버 값과 같은지도 본다.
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
        Optional<Notice> notice = privacyCurrent(now);
        if (current.isEmpty() || notice.isEmpty()) {
            return Check.UNAVAILABLE;
        }
        if (!current.get().version().equals(termsVersion)) {
            return Check.TERMS_CHANGED;
        }
        if (shownNoticeVersion != null && !shownNoticeVersion.equals(notice.get().version())) {
            return Check.TERMS_CHANGED;
        }
        return Check.ACCEPTED;
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException("platform.identity.dev-ai-auth: " + message);
    }
}
