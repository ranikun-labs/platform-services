package com.ranikunlabs.platform.identity.application.handoff;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException.Reason;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffGrant;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.DevAiScope;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Creates the one-time Identity Bridge handoff record (contract §10.2 step 2, §10.3, RPL-449).
 *
 * <p>Order: consent check, then strongly consistent ACTIVE check on the mirror, then nonce generation,
 * then a conditional PutItem. The raw nonce is returned to the caller and is never stored or logged.
 *
 * <p>Out of scope here: the consent screen, the HTTP endpoint, and the Dev AI entitlement check (O-18).
 */
public class IdentityBridgeHandoffService {

    private static final Logger LOG = LoggerFactory.getLogger(IdentityBridgeHandoffService.class);

    /** Maximum handoff lifetime (contract §10.3). */
    static final long HANDOFF_LIFETIME_SECONDS = 60L;

    /** Lifetime of the G4 consent confirmation token (contract §10.2 G4). Single source for the store TTL and the response. */
    public static final long CONSENT_TOKEN_LIFETIME_SECONDS = 300L;

    /** Server-side constant stored as the record purpose (contract §17.2.b). Never taken from the request. */
    static final String PURPOSE_LOGIN_BRIDGE = "login_bridge";

    /** 32 random bytes (256 bits). The contract requires at least 128 bits. */
    private static final int NONCE_BYTES = 32;
    private static final Pattern BINDING_HASH = Pattern.compile("^[0-9a-f]{64}$");
    /** Lowercase hex SHA-256 of the Bearer access token (RPL-447). The raw Bearer never reaches this service. */
    private static final Pattern BEARER_SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    /** Opaque caller-made token: printable ASCII without spaces, bounded. The exact format is not fixed by the contract. */
    private static final Pattern OPAQUE_TOKEN = Pattern.compile("^[\\x21-\\x7e]{1,128}$");

    private final AccountStatusMirrorPort accountStatus;
    private final IdentityHandoffStorePort handoffStore;
    private final ConsentConfirmTokenPort consentTokens;
    private final ConsentConfirmTokenIssuePort consentIssuer;
    private final Clock clock;
    private final ConsentClock consentClock;
    private final long clockSkewSeconds;
    private final SecureRandom random;
    private final boolean disconnectEnabled;

    public IdentityBridgeHandoffService(
            AccountStatusMirrorPort accountStatus,
            IdentityHandoffStorePort handoffStore,
            Clock clock,
            long clockSkewSeconds,
            SecureRandom random
    ) {
        this(accountStatus, handoffStore, clock, clockSkewSeconds, random, false);
    }

    /**
     * @param disconnectEnabled the Core-side switch for {@code purpose = disconnect} issuance (contract §10.2.b).
     *                          It stays false until every OAuth Lambda checks {@code purpose}, so an old Lambda
     *                          can never consume a disconnect handoff as a login.
     */
    public IdentityBridgeHandoffService(
            AccountStatusMirrorPort accountStatus,
            IdentityHandoffStorePort handoffStore,
            Clock clock,
            long clockSkewSeconds,
            SecureRandom random,
            boolean disconnectEnabled
    ) {
        this(accountStatus, handoffStore, ConsentConfirmTokenPort.DENY_ALL, clock, clockSkewSeconds, random,
                disconnectEnabled);
    }

    /**
     * @param consentTokens verifies the G4 consent confirmation token. Production uses {@link ConsentConfirmTokenPort#DENY_ALL}
     *                      until the G4 issuance path is defined, so no login handoff is created.
     */
    public IdentityBridgeHandoffService(
            AccountStatusMirrorPort accountStatus,
            IdentityHandoffStorePort handoffStore,
            ConsentConfirmTokenPort consentTokens,
            Clock clock,
            long clockSkewSeconds,
            SecureRandom random,
            boolean disconnectEnabled
    ) {
        this(accountStatus, handoffStore, consentTokens, ConsentConfirmTokenIssuePort.DENY_ALL, clock,
                clockSkewSeconds, random, disconnectEnabled);
    }

    /**
     * @param consentIssuer issues the G4 consent confirmation token for the consent screen. Without an adapter the
     *                      default refuses, so issuance fails closed.
     */
    public IdentityBridgeHandoffService(
            AccountStatusMirrorPort accountStatus,
            IdentityHandoffStorePort handoffStore,
            ConsentConfirmTokenPort consentTokens,
            ConsentConfirmTokenIssuePort consentIssuer,
            Clock clock,
            long clockSkewSeconds,
            SecureRandom random,
            boolean disconnectEnabled
    ) {
        this(accountStatus, handoffStore, consentTokens, consentIssuer, clock, System::nanoTime,
                clockSkewSeconds, random, disconnectEnabled);
    }

    /** @param monotonicNanos 동의 확정의 시계 검사에 쓰는 monotonic 시계. 운영은 {@link System#nanoTime()}이다. */
    IdentityBridgeHandoffService(
            AccountStatusMirrorPort accountStatus,
            IdentityHandoffStorePort handoffStore,
            ConsentConfirmTokenPort consentTokens,
            ConsentConfirmTokenIssuePort consentIssuer,
            Clock clock,
            LongSupplier monotonicNanos,
            long clockSkewSeconds,
            SecureRandom random,
            boolean disconnectEnabled
    ) {
        if (clockSkewSeconds < 0) {
            throw new IllegalArgumentException("clockSkewSeconds must not be negative");
        }
        this.accountStatus = Objects.requireNonNull(accountStatus);
        this.handoffStore = Objects.requireNonNull(handoffStore);
        this.consentTokens = Objects.requireNonNull(consentTokens);
        this.consentIssuer = Objects.requireNonNull(consentIssuer);
        this.clock = Objects.requireNonNull(clock);
        this.consentClock = new ConsentClock(clock, monotonicNanos);
        this.clockSkewSeconds = clockSkewSeconds;
        this.random = Objects.requireNonNull(random);
        this.disconnectEnabled = disconnectEnabled;
    }

    /**
     * Confirms consent and creates the one-time login bridge handoff (contract §10.2 G1, G2, G4).
     *
     * <p>Order: format checks, mirror read (ACTIVE and Dev AI GRANTED), recent login (M.3), access issue time (P.6), clock check, consent token consume,
     * clock check again, then one conditional PutItem. {@code consentedAt} is this Core's own server clock; the client never supplies it.
     * {@code consentedAt} is the consent marker, so no separate consent flag is written. The raw nonce is
     * returned once and never stored or logged.
     *
     * @param accountId    the account authenticated by the Bearer token (never read from the request body)
     * @param interactionUid the OAuth interaction the browser started; stored for the OAuth-side check only
     * @param bindingHash  lowercase hex SHA-256 computed by the OAuth Lambda. Core checks only the format (M-9).
     * @param consentToken the one-time G4 confirmation token from the consent screen
     * @param bearerSha256 lowercase hex SHA-256 of the presented Bearer access token (RPL-447)
     * @param accessIssuedAt the verified {@code iat} of that access token (epoch seconds). Absent is refused
     * @throws HandoffFailureException with a fixed reason for refusals
     * @throws com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException
     *         when the mirror cannot be read. This is fail-closed and is not a refusal reason.
     */
    public HandoffGrant createHandoff(
            UUID accountId,
            String clientId,
            String interactionUid,
            String bindingHash,
            String consentToken,
            String bearerSha256,
            String scope,
            LoginEvidence login,
            Long accessIssuedAt
    ) {
        Objects.requireNonNull(accountId);
        if (clientId == null || clientId.isBlank()) {
            throw new HandoffFailureException(Reason.INVALID_CLIENT);
        }
        if (interactionUid == null || !OPAQUE_TOKEN.matcher(interactionUid).matches()) {
            throw new HandoffFailureException(Reason.INVALID_INTERACTION);
        }
        if (bindingHash == null || !BINDING_HASH.matcher(bindingHash).matches()) {
            throw new HandoffFailureException(Reason.INVALID_BINDING);
        }
        if (consentToken == null || consentToken.isEmpty()) {
            throw new HandoffFailureException(Reason.CONSENT_TOKEN_INVALID);
        }
        requireCanonicalScope(scope);
        requireBearerSha256(bearerSha256);
        // 아래 상태 읽기부터 동의 시각까지 5초 이하여야 하므로 읽기 직전에 기준점을 잡는다(계약 §5.5).
        ConsentClock.Span time = consentClock.begin();
        Optional<AccountStatusMirror> stored = accountStatus.read(accountId);
        if (stored.isEmpty() || stored.get().status() != AccountStatus.ACTIVE) {
            throw new HandoffFailureException(Reason.ACCOUNT_NOT_ACTIVE);
        }
        // Dev AI eligibility (contract §3.10, O-18). Fast refusal only. The OAuth Lambda decides at consume time.
        if (!stored.get().devAiGranted()) {
            throw new HandoffFailureException(Reason.DEV_AI_NOT_GRANTED);
        }
        // 동의 토큰을 소비하기 전에 본다. 여기서 거부하면 토큰도 핸드오프도 그대로다.
        requireLoginFor(login, interactionUid, time.startSeconds());
        // Bearer 필터와 같은 규칙을 지금 읽은 폐기 시각으로 판정한다(부록 P.6).
        if (!stored.get().acceptsConsentAccessIssuedAt(accessIssuedAt)) {
            LOG.info("dev ai request refused: reason=access_revoked");
            throw new HandoffFailureException(Reason.ACCESS_REVOKED);
        }
        // 시계 검사 1차(G2 (2-a)). 실패하면 토큰을 소비하지 않는다.
        time.check();
        switch (consentTokens.consume(new ConsentConfirmTokenPort.Claim(consentToken, accountId, clientId, interactionUid, bearerSha256, scope, login))) {
            case CONSUMED -> { }
            case EXPIRED -> throw new HandoffFailureException(Reason.CONSENT_TOKEN_EXPIRED);
            // 같은 인증을 다른 연결 요청이 이미 썼다. 토큰은 소비되지 않았다.
            case LOGIN_ALREADY_USED -> throw recentLoginRequired();
            case CONNECT_NOT_CONFIRMED -> throw connectConfirmationRequired();
            case INVALID -> throw new HandoffFailureException(Reason.CONSENT_TOKEN_INVALID);
        }

        // 시계 검사 2차(G2 (3-a)). 토큰은 이미 소비되었으므로 실패하면 새 토큰이 필요하다.
        // One server clock reading t, the one that passed this check, serves as consentedAt, createdAt, and the start
        // of the 60-second lifetime.
        long t = time.check();
        String nonce = newNonce();
        long expiresAt = t + HANDOFF_LIFETIME_SECONDS;
        HandoffRecord record = HandoffRecord.loginBridge(
                sha256Hex(nonce),
                accountId,
                bindingHash,
                t,
                expiresAt,
                t + HANDOFF_LIFETIME_SECONDS + clockSkewSeconds,
                t,
                clientId,
                interactionUid,
                scope);
        boolean written;
        try {
            written = handoffStore.putIfAbsent(record);
        } catch (AccountStatusStoreException storageFailure) {
            // The token is already consumed here, so this is a server failure, not a retryable 503 (RPL-447 F5).
            throw new HandoffFailureException(Reason.HANDOFF_STORE_FAILED);
        }
        if (!written) {
            throw new HandoffFailureException(Reason.NONCE_COLLISION);
        }
        return new HandoffGrant(nonce, expiresAt);
    }

    /**
     * Issues the one-time G4 consent confirmation token for the consent screen (contract §10.2 G4, RPL-447).
     *
     * <p>Order: format checks, mirror read (ACTIVE and Dev AI GRANTED), recent login (M.3), then the store issues the token bound to
     * the account, interaction, and client. The raw token is returned once and never stored or logged.
     *
     * @param accountId      the account authenticated by the Bearer token (never read from the request body)
     * @param clientId       the OAuth client the consent is for
     * @param interactionUid the OAuth interaction the browser started
     * @throws HandoffFailureException                     with a fixed reason for refusals
     * @throws com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenStoreUnavailableException
     *         when the token store is down. Fail-closed, no token.
     */
    public String issueConsentToken(UUID accountId, String clientId, String interactionUid, String bearerSha256,
                                    String scope, LoginEvidence login) {
        Objects.requireNonNull(accountId);
        requireBearerSha256(bearerSha256);
        requireCanonicalScope(scope);
        if (clientId == null || clientId.isBlank()) {
            throw new HandoffFailureException(Reason.INVALID_CLIENT);
        }
        if (interactionUid == null || !OPAQUE_TOKEN.matcher(interactionUid).matches()) {
            throw new HandoffFailureException(Reason.INVALID_INTERACTION);
        }
        Optional<AccountStatusMirror> stored = accountStatus.read(accountId);
        if (stored.isEmpty() || stored.get().status() != AccountStatus.ACTIVE) {
            throw new HandoffFailureException(Reason.ACCOUNT_NOT_ACTIVE);
        }
        if (!stored.get().devAiGranted()) {
            throw new HandoffFailureException(Reason.DEV_AI_NOT_GRANTED);
        }
        requireLoginFor(login, interactionUid, clock.instant().getEpochSecond());
        if (login.isGoogle() && !consentIssuer.connectConfirmed(accountId, clientId, interactionUid, login.ref())) {
            throw connectConfirmationRequired();
        }
        return consentIssuer.issue(accountId, clientId, interactionUid, bearerSha256, scope);
    }

    /**
     * Creates the one-time {@code purpose = disconnect} handoff (contract §10.2.b steps 2 to 3). The caller has
     * already authenticated the Bearer token, so {@code accountId} is the authenticated account and is never read
     * from the request body. The browser binding comes from the OAuth Lambda: Core checks only the format of
     * {@code bindingHash}. No consent is created and Dev AI eligibility is not required, so a user whose access
     * was revoked can still disconnect.
     *
     * @param disconnectKey  the idempotency key the browser made before its first request (contract §10.2 (h))
     * @param interactionUid the disconnect interaction created by the OAuth Lambda
     * @param login          what the server recorded at login. A Google login must have completed within the last 600 seconds
     *                       (appendix M.7.6); other logins are not affected
     * @throws HandoffFailureException with a fixed reason for refusals
     */
    public HandoffGrant createDisconnectHandoff(UUID accountId, String clientId, String disconnectKey,
                                                String bindingHash, String interactionUid, LoginEvidence login) {
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(login);
        if (!disconnectEnabled) {
            throw new HandoffFailureException(Reason.DISCONNECT_DISABLED);
        }
        if (clientId == null || clientId.isBlank()) {
            throw new HandoffFailureException(Reason.INVALID_CLIENT);
        }
        if (disconnectKey == null || !OPAQUE_TOKEN.matcher(disconnectKey).matches()) {
            throw new HandoffFailureException(Reason.INVALID_DISCONNECT_KEY);
        }
        if (interactionUid == null || !OPAQUE_TOKEN.matcher(interactionUid).matches()) {
            throw new HandoffFailureException(Reason.INVALID_INTERACTION);
        }
        if (bindingHash == null || !BINDING_HASH.matcher(bindingHash).matches()) {
            throw new HandoffFailureException(Reason.INVALID_BINDING);
        }
        Optional<AccountStatusMirror> stored = accountStatus.read(accountId);
        if (stored.isEmpty() || stored.get().status() != AccountStatus.ACTIVE) {
            throw new HandoffFailureException(Reason.ACCOUNT_NOT_ACTIVE);
        }
        if (login.isGoogle() && !login.recentGoogle(clock.instant().getEpochSecond())) {
            throw recentLoginRequired();
        }

        String nonce = newNonce();
        long createdAt = clock.instant().getEpochSecond();
        long expiresAt = createdAt + HANDOFF_LIFETIME_SECONDS;
        HandoffRecord record = HandoffRecord.disconnect(
                sha256Hex(nonce),
                accountId,
                bindingHash,
                createdAt,
                expiresAt,
                createdAt + HANDOFF_LIFETIME_SECONDS + clockSkewSeconds,
                clientId,
                disconnectKey,
                interactionUid);
        if (!handoffStore.putIfAbsent(record)) {
            throw new HandoffFailureException(Reason.NONCE_COLLISION);
        }
        return new HandoffGrant(nonce, expiresAt);
    }

    /**
     * 연결 동의에는 이 연결 요청으로 시작한 로그인이 필요하고, 비밀번호 로그인은 최근이어야 한다(부록 M.3). 발급과 확정이 각각 검사한다.
     * Google 로그인은 이어서 연결 확인(부록 M.7)을 본다. 로그인 방법이 없거나 모르는 값이면 거부한다.
     * 로그에는 식별자 없는 고정 코드만 남긴다.
     */
    private void requireLoginFor(LoginEvidence login, String interactionUid, long nowSeconds) {
        if (login == null || !login.boundTo(interactionUid)
                || !(login.recentPassword(nowSeconds) || login.isGoogle() && login.ref() != null)) {
            throw recentLoginRequired();
        }
    }

    private static HandoffFailureException connectConfirmationRequired() {
        LOG.info("dev ai request refused: reason=connect_confirmation_required");
        return new HandoffFailureException(Reason.CONNECT_CONFIRMATION_REQUIRED);
    }

    private static HandoffFailureException recentLoginRequired() {
        LOG.info("dev ai request refused: reason=recent_login_required");
        return new HandoffFailureException(Reason.RECENT_LOGIN_REQUIRED);
    }

    /** G5: only the canonical form is accepted. A scope that would change under normalization is refused, not repaired. */
    private static void requireCanonicalScope(String scope) {
        if (scope == null || !DevAiScope.isCanonical(scope)) {
            throw new HandoffFailureException(Reason.INVALID_SCOPE);
        }
    }

    /** Refuses a missing or malformed Bearer hash before any store is touched (fail-closed, RPL-447). */
    private static void requireBearerSha256(String bearerSha256) {
        if (bearerSha256 == null || !BEARER_SHA256.matcher(bearerSha256).matches()) {
            throw new IllegalArgumentException("bearerSha256 must be lowercase hex SHA-256");
        }
    }

    private String newNonce() {
        byte[] raw = new byte[NONCE_BYTES];
        random.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }
}
