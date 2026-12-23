package com.ranikunlabs.platform.identity.application;

import com.ranikunlabs.platform.identity.application.FinanceConsentException.Reason;
import com.ranikunlabs.platform.identity.application.port.FinanceConsentWritePort;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsentPort;
import com.ranikunlabs.platform.identity.core.Product;
import com.ranikunlabs.platform.identity.core.TermsCatalog;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Finance 약관의 현재 버전과 유효한 동의의 판정(인증 계약 부록 R.5, RPL-559). 약관 목록은 Finance가 정해 설정으로 준다.
 * 시각은 부를 때마다 새로 읽으므로 처리 중에 새 약관이 시행되면 다음 판정부터 반영된다.
 *
 * <p>연령 확인은 아직 정해지지 않아 받지도 요구하지도 않는다. 요구하기로 정하면 {@link #hasValidConsent}의 유효 조건과
 * {@link #record}의 기록 값 두 곳에 더한다.
 */
public final class FinanceTerms {

    private final TermsCatalog catalog;
    private final TermsConsentPort consents;
    private final FinanceConsentWritePort writer;
    private final Clock clock;

    public FinanceTerms(TermsCatalog catalog, TermsConsentPort consents, FinanceConsentWritePort writer, Clock clock) {
        this.catalog = Objects.requireNonNull(catalog);
        this.consents = Objects.requireNonNull(consents);
        this.writer = Objects.requireNonNull(writer);
        this.clock = Objects.requireNonNull(clock);
    }

    /** 지금 동의받을 버전. 없으면 {@link Reason#TERMS_UNAVAILABLE}이다. */
    String requireCurrentVersion() {
        return catalog.current(clock.instant()).map(TermsCatalog.Version::version)
                .orElseThrow(() -> new FinanceConsentException(Reason.TERMS_UNAVAILABLE, null));
    }

    /** 이용자가 본 버전이 현재 버전인지 본다. */
    void requireCurrent(String shownVersion) {
        String current = requireCurrentVersion();
        if (!current.equals(shownVersion)) {
            throw new FinanceConsentException(Reason.TERMS_CHANGED, current);
        }
    }

    /** 유효한 Finance 동의가 있는지. 다른 제품의 동의는 보지 않는다. */
    boolean hasValidConsent(UUID accountId) {
        List<String> valid = catalog.stillValid(clock.instant()).stream().map(TermsCatalog.Version::version).toList();
        return !consents.find(Product.FINANCE_HARNESS, accountId, valid).isEmpty();
    }

    /**
     * 쓰기 직전에 버전을 다시 확인하고 기록한다. 확인과 기록 시각은 같은 시각이다.
     *
     * @return 계정 상태나 이용 자격이 맞지 않아 쓰지 않았으면 false
     */
    boolean record(UUID accountId, String shownVersion) {
        Instant now = clock.instant();
        String current = catalog.current(now).map(TermsCatalog.Version::version).orElse(null);
        if (!Objects.equals(current, shownVersion)) {
            throw new FinanceConsentException(Reason.TERMS_CHANGED, current);
        }
        return writer.record(accountId, new TermsConsent(Product.FINANCE_HARNESS, current, catalog.privacyNoticeVersion(),
                TermsConsent.EMAIL, false, null, now.getEpochSecond())) != FinanceConsentWritePort.Result.REFUSED;
    }
}
