package com.ranikunlabs.platform.identity.application;

import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.FinanceReferenceAccessTokenPort;
import com.ranikunlabs.platform.identity.application.port.FinanceReferenceEnrollmentPort;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.IssuedFinanceReferenceAccessToken;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Credentials-to-access-only use case for selected nonproduction Finance accounts. */
public final class FinanceReferenceAccessService {

    private static final Logger LOG = LoggerFactory.getLogger(FinanceReferenceAccessService.class);

    private final CredentialPort credentials;
    private final Set<UUID> selectedAccountIds;
    private final FinanceReferenceEnrollmentPort enrollment;
    private final FinanceReferenceAccessTokenPort tokenIssuer;
    /** Present only for a store that limits consecutive attempts. Null keeps the original login order. */
    private final ResponseTimeFloor failureFloor;
    /** Present together with {@link #failureFloor}. The PostgreSQL store keeps no consent. */
    private final FinanceTerms terms;

    /** Admits only the selected synthetic accounts (1–16). */
    public FinanceReferenceAccessService(
            CredentialPort credentials,
            Set<UUID> selectedAccountIds,
            FinanceReferenceAccessTokenPort tokenIssuer
    ) {
        this(credentials, selectedAccountIds, accountId -> false, tokenIssuer, false);
    }

    /**
     * Admits the selected synthetic accounts and any account enrolled through the Finance signup.
     * The selected set may be empty only when {@code zeroSelectedAllowed} is true (computed in configuration
     * from the same rule as the configuration guard: DEV dual-auth opt-in). Otherwise it
     * must hold 1–16 entries. More than 16 is always rejected.
     */
    public FinanceReferenceAccessService(
            CredentialPort credentials,
            Set<UUID> selectedAccountIds,
            FinanceReferenceEnrollmentPort enrollment,
            FinanceReferenceAccessTokenPort tokenIssuer,
            boolean zeroSelectedAllowed
    ) {
        this(credentials, selectedAccountIds, enrollment, tokenIssuer, zeroSelectedAllowed, null, null);
    }

    /**
     * For a store that limits consecutive attempts (DynamoDB). A token needs {@code admission} and a valid Finance
     * consent (appendix R.5). A missing consent is told only to an account that passes everything else. Every other
     * rejection looks the same: same lookups, one log line without a cause, same minimum response time.
     */
    public static FinanceReferenceAccessService withAttemptLimit(
            CredentialPort credentials,
            FinanceReferenceEnrollmentPort admission,
            FinanceTerms terms,
            FinanceReferenceAccessTokenPort tokenIssuer,
            ResponseTimeFloor failureFloor
    ) {
        return new FinanceReferenceAccessService(credentials, Set.of(), admission, tokenIssuer, true,
                Objects.requireNonNull(failureFloor, "failureFloor"), Objects.requireNonNull(terms, "terms"));
    }

    private FinanceReferenceAccessService(
            CredentialPort credentials,
            Set<UUID> selectedAccountIds,
            FinanceReferenceEnrollmentPort enrollment,
            FinanceReferenceAccessTokenPort tokenIssuer,
            boolean zeroSelectedAllowed,
            ResponseTimeFloor failureFloor,
            FinanceTerms terms
    ) {
        this.failureFloor = failureFloor;
        this.terms = terms;
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.selectedAccountIds = Set.copyOf(selectedAccountIds);
        this.enrollment = Objects.requireNonNull(enrollment, "enrollment");
        this.tokenIssuer = Objects.requireNonNull(tokenIssuer, "tokenIssuer");
        int size = this.selectedAccountIds.size();
        if (size > 16 || (size == 0 && !zeroSelectedAllowed)) {
            throw new IllegalArgumentException("Finance reference requires 1–16 selected synthetic accounts.");
        }
    }

    public IssuedFinanceReferenceAccessToken authenticate(String userId, String password)
            throws InvalidCredentialsException {
        if (failureFloor != null) {
            // Before any account lookup: with no terms in effect everyone gets the same answer and no attempt is used.
            terms.requireCurrentVersion();
            return authenticateWithAttemptLimit(userId, password, null);
        }
        AuthenticatedIdentity identity = credentials.authenticate(normalizeLoginId(userId), password);
        if (identity == null || identity.accountId() == null || !isAdmitted(identity.accountId())) {
            throw new InvalidCredentialsException();
        }
        return tokenIssuer.issue(identity.accountId().toString());
    }

    /**
     * Records the Finance consent and signs in with the same credentials (appendix R.5). Only for a store with consent
     * records. The agreement and the shown version are checked before any account lookup, so those answers never depend
     * on the account. Credential failures share the login limit, log line, and minimum response time.
     */
    public IssuedFinanceReferenceAccessToken agreeAndAuthenticate(
            String userId, String password, boolean termsAgreed, String shownVersion) throws InvalidCredentialsException {
        if (terms == null) {
            throw new IllegalStateException("this store keeps no Finance consent");
        }
        String current = terms.requireCurrentVersion();
        if (!termsAgreed) {
            throw new FinanceConsentException(FinanceConsentException.Reason.AGREEMENT_MISSING, current);
        }
        terms.requireCurrent(shownVersion);
        return authenticateWithAttemptLimit(userId, password, shownVersion);
    }

    /** @param agreedVersion the version to record before issuing, or null for a plain login */
    private IssuedFinanceReferenceAccessToken authenticateWithAttemptLimit(
            String userId, String password, String agreedVersion) throws InvalidCredentialsException {
        long start = failureFloor.begin();
        try {
            AuthenticatedIdentity identity = verify(normalizeLoginId(userId), password);
            UUID accountId = identity.accountId();
            boolean consented = requireAdmitted(accountId);
            if (agreedVersion != null) {
                if (!terms.record(accountId, agreedVersion)) {
                    throw new InvalidCredentialsException();
                }
                // Judge again right before issuing: the account, entitlement, or terms may have changed meanwhile.
                consented = requireAdmitted(accountId);
            }
            if (!consented) {
                // The password was right, so this is not a failed attempt. Other products share the same counter.
                clearAttempts(identity);
                throw new FinanceConsentException(
                        FinanceConsentException.Reason.CONSENT_REQUIRED, terms.requireCurrentVersion());
            }
            IssuedFinanceReferenceAccessToken token = tokenIssuer.issue(accountId.toString());
            clearAttempts(identity);
            return token;
        } catch (InvalidCredentialsException rejected) {
            LOG.warn("Identity login failed");
            failureFloor.finish(start);
            throw rejected;
        } catch (AccountStatusStoreException unavailable) {
            LOG.warn("Finance login unavailable (reason={})", unavailable.reason());
            throw unavailable;
        }
    }

    private AuthenticatedIdentity verify(String loginId, String password) throws InvalidCredentialsException {
        try {
            return credentials.verify(loginId, password);
        } catch (InvalidCredentialsException invalid) {
            // Same lookups as an accepted password, so load and store outages do not reveal which check failed.
            UUID absent = UUID.randomUUID();
            enrollment.isFinanceEnrolled(absent);
            terms.hasValidConsent(absent);
            throw invalid;
        }
    }

    /**
     * Always reads the admission and the consent, whatever the first one says.
     *
     * @return whether a valid Finance consent exists. A rejected account learns nothing about its consent
     */
    private boolean requireAdmitted(UUID accountId) throws InvalidCredentialsException {
        boolean admitted = enrollment.isFinanceEnrolled(accountId);
        boolean consented = terms.hasValidConsent(accountId);
        if (!admitted) {
            throw new InvalidCredentialsException();
        }
        return consented;
    }

    private void clearAttempts(AuthenticatedIdentity identity) {
        try {
            credentials.loginCompleted(identity);
        } catch (AccountStatusStoreException notCleared) {
            // The token is already issued. A leftover count only makes the limit stricter.
            LOG.warn("login attempt counter reset failed");
        }
    }

    /**
     * Same trim+lowercase rule the signup path stores, so login matches the stored normalized loginId.
     * Applied only on the Finance reference path; the shared Carelog login keeps its exact-match lookup.
     */
    static String normalizeLoginId(String userId) throws InvalidCredentialsException {
        if (userId == null) {
            throw new InvalidCredentialsException();
        }
        return userId.trim().toLowerCase(Locale.ROOT);
    }

    private boolean isAdmitted(UUID accountId) {
        return selectedAccountIds.contains(accountId) || enrollment.isFinanceEnrolled(accountId);
    }
}
