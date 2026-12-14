package com.ranikunlabs.platform.identity.application.signup;

import com.ranikunlabs.platform.identity.application.port.signup.SharedSignupRecord;
import com.ranikunlabs.platform.identity.application.port.signup.SharedSignupRecord.State;
import com.ranikunlabs.platform.identity.application.port.signup.SharedSignupStore;
import com.ranikunlabs.platform.identity.application.port.signup.SharedSignupStore.CompleteResult;
import com.ranikunlabs.platform.identity.application.port.signup.SharedSignupStore.StartCommand;
import com.ranikunlabs.platform.identity.application.port.signup.SharedSignupStore.StartResult;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupException.Reason;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Shared Identity signup for Private Beta applications (contract §3.11, RPL-464).
 *
 * <p>The winner of a race is decided by one conditional row update in Aurora. There is no distributed lock, no
 * saga, and no in-memory lock. Everything here is off unless the composition configuration wires it.
 *
 * <p>Out of scope: the Beta service, the invitation, the browser cookie, and enabling the feature. The feature
 * stays OFF until the activation conditions in contract §3.11.8 are met, including the measured clock and commit
 * gap behind {@code deltaSeconds} (D-9, NOT_RUN).
 */
public class SharedSignupService {

    /** Ticket lifetime ceiling (contract §3.11.7 item 4). */
    static final Duration MAX_TICKET_LIFETIME = Duration.ofHours(24);

    private static final Pattern APPLICATION_ID = Pattern.compile("^[A-Za-z0-9_-]{43}$");
    private static final Pattern HASH_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private static final int MAX_TICKET_LENGTH = 512;

    private final SharedSignupStore store;
    private final OwnerBindingHasher ownerBinding;
    private final Clock clock;
    private final long deltaSeconds;

    public SharedSignupService(SharedSignupStore store, OwnerBindingHasher ownerBinding, Clock clock, long deltaSeconds) {
        if (deltaSeconds < 0) {
            throw new IllegalArgumentException("deltaSeconds must not be negative");
        }
        this.store = Objects.requireNonNull(store);
        this.ownerBinding = Objects.requireNonNull(ownerBinding);
        this.clock = Objects.requireNonNull(clock);
        this.deltaSeconds = deltaSeconds;
    }

    /** The authoritative ticket values for one application. A retry returns the stored values unchanged. */
    public record Reservation(int generation, String ticketHash, Instant ticketExpiresAt) {
    }

    /**
     * Called after the invitation is consumed (contract §3.11.7). A same-input retry returns the stored
     * generation, hash, and expiry and never extends the expiry. A success value is returned only after the row
     * is committed.
     *
     * @param generation the generation Beta knows; 0 for a new application
     */
    public Reservation reserveSignup(String applicationId, String ownerEmail, String ticketHash,
                                     Instant ticketExpiresAt, int generation) {
        String owner = requireOwner(ownerEmail);
        requireApplicationId(applicationId);
        requireHash(ticketHash);
        Instant expiry = requireInstant(ticketExpiresAt);
        if (generation < 0) {
            throw new SharedSignupException(Reason.INVALID_REQUEST);
        }
        return guard(() -> {
            Optional<SharedSignupRecord> existing = store.find(applicationId);
            if (existing.isPresent()) {
                return matchExistingReservation(existing.get(), owner, ticketHash, expiry, generation);
            }
            Instant now = clock.instant();
            if (generation != 0 || !expiry.isAfter(now) || expiry.isAfter(now.plus(MAX_TICKET_LIFETIME))) {
                throw new SharedSignupException(Reason.INVALID_REQUEST);
            }
            SharedSignupRecord created = new SharedSignupRecord(
                    applicationId, null, State.NOT_STARTED, 1, ticketHash, expiry, owner);
            if (store.insertIfAbsent(created)) {
                return new Reservation(1, ticketHash, expiry);
            }
            // A concurrent reserve committed first. Classify it exactly like a retry.
            SharedSignupRecord winner = store.find(applicationId)
                    .orElseThrow(() -> new SharedSignupException(Reason.UNAVAILABLE));
            return matchExistingReservation(winner, owner, ticketHash, expiry, generation);
        });
    }

    private static Reservation matchExistingReservation(SharedSignupRecord row, String owner, String ticketHash,
                                                         Instant expiry, int generation) {
        boolean sameInput = constantTimeEquals(row.ownerHmac(), owner)
                && constantTimeEquals(row.ticketHash(), ticketHash)
                && row.ticketExpiresAt().equals(expiry)
                && (generation == 0 || generation == row.generation());
        if (!sameInput || row.state() != State.NOT_STARTED) {
            throw new SharedSignupException(Reason.CONFLICT);
        }
        return new Reservation(row.generation(), row.ticketHash(), row.ticketExpiresAt());
    }

    /**
     * Issues a new ticket and raises the generation, only while the signup has not started (contract §3.11.4).
     * The same request retried returns the same result and never raises the generation again.
     *
     * @param generation the generation the caller holds (the one being replaced)
     */
    public Reservation reissueTicket(String applicationId, String ownerEmail, int generation,
                                     String newTicketHash, Instant newTicketExpiresAt) {
        String owner = requireOwner(ownerEmail);
        requireApplicationId(applicationId);
        requireHash(newTicketHash);
        Instant expiry = requireInstant(newTicketExpiresAt);
        if (generation < 1) {
            throw new SharedSignupException(Reason.INVALID_REQUEST);
        }
        return guard(() -> {
            Instant now = clock.instant();
            if (!expiry.isAfter(now) || expiry.isAfter(now.plus(MAX_TICKET_LIFETIME))) {
                throw new SharedSignupException(Reason.INVALID_REQUEST);
            }
            if (store.reissue(applicationId, generation, owner, newTicketHash, expiry)) {
                return new Reservation(generation + 1, newTicketHash, expiry);
            }
            SharedSignupRecord row = store.find(applicationId)
                    .orElseThrow(() -> new SharedSignupException(Reason.NOT_FOUND));
            boolean sameRetry = row.state() == State.NOT_STARTED
                    && row.generation() == generation + 1
                    && constantTimeEquals(row.ownerHmac(), owner)
                    && constantTimeEquals(row.ticketHash(), newTicketHash)
                    && row.ticketExpiresAt().equals(expiry);
            if (!sameRetry) {
                throw new SharedSignupException(Reason.CONFLICT);
            }
            return new Reservation(row.generation(), row.ticketHash(), row.ticketExpiresAt());
        });
    }

    /** Result of {@link #startSignup}: always an account id, and whether the signup is already complete. */
    public record SignupResult(UUID accountId, boolean completed) {
    }

    /**
     * Starts the signup for a ticket (contract §3.11.3). The first call creates one INACTIVE account. A retry
     * with the same input returns the same account. Anything else is refused without saying which field differed.
     *
     * @param ticket the raw ticket from the browser cookie; only its SHA-256 is compared or stored
     */
    public SignupResult startSignup(String applicationId, int generation, String ticket, String email, String password) {
        requireApplicationId(applicationId);
        if (generation < 1 || ticket == null || ticket.isBlank() || ticket.length() > MAX_TICKET_LENGTH) {
            throw new SharedSignupException(Reason.INVALID_REQUEST);
        }
        String normalizedEmail = OwnerBindingHasher.normalizeEmail(email);
        String owner = ownerBinding.bind(email);
        if (normalizedEmail == null || owner == null || !validPassword(password)) {
            throw new SharedSignupException(Reason.INVALID_REQUEST);
        }
        StartCommand command = new StartCommand(applicationId, generation, sha256Hex(ticket), owner,
                clock.instant(), deltaSeconds, normalizedEmail, normalizedEmail, password);
        StartResult result = guard(() -> store.start(command));
        return switch (result.outcome()) {
            case STARTED, IN_PROGRESS -> new SignupResult(Objects.requireNonNull(result.accountId()), false);
            case COMPLETED -> new SignupResult(Objects.requireNonNull(result.accountId()), true);
            case NOT_FOUND -> throw new SharedSignupException(Reason.NOT_FOUND);
            case EXPIRED -> throw new SharedSignupException(Reason.EXPIRED);
            case CONFLICT -> throw new SharedSignupException(Reason.CONFLICT);
        };
    }

    /**
     * Finishes an IN_PROGRESS signup: the account goes INACTIVE to ACTIVE through the one existing transition
     * and the row goes to COMPLETED in the same transaction. Dev AI access is not read or written (§3.11.5).
     */
    public SignupResult completeSignup(String applicationId) {
        requireApplicationId(applicationId);
        CompleteResult result = guard(() -> store.complete(applicationId));
        return switch (result.outcome()) {
            case COMPLETED -> new SignupResult(Objects.requireNonNull(result.accountId()), true);
            case NOT_STARTED -> throw new SharedSignupException(Reason.CONFLICT);
            case NOT_FOUND -> throw new SharedSignupException(Reason.NOT_FOUND);
        };
    }

    /** The five values of {@code identity.getSignupState} (contract §3.11.6). */
    public enum SignupStateKind { NONE, NOT_STARTED, IN_PROGRESS, COMPLETED, UNKNOWN }

    /** {@code accountId} is present only for {@link SignupStateKind#COMPLETED}. */
    public record SignupState(SignupStateKind kind, UUID accountId) {
        public SignupState {
            Objects.requireNonNull(kind);
            if ((kind == SignupStateKind.COMPLETED) != (accountId != null)) {
                throw new IllegalArgumentException("accountId is returned exactly for COMPLETED");
            }
        }

        static SignupState of(SignupStateKind kind) {
            return new SignupState(kind, null);
        }
    }

    /**
     * Read-only. Ownership is checked before anything is revealed. Any failure, including an unreadable store,
     * a malformed input, or an owner mismatch, is {@code UNKNOWN}, which a consumer must not treat as {@code NONE}.
     */
    public SignupState getSignupState(String applicationId, String ownerEmail) {
        try {
            String owner = ownerBinding.bind(ownerEmail);
            if (owner == null || applicationId == null || !APPLICATION_ID.matcher(applicationId).matches()) {
                return SignupState.of(SignupStateKind.UNKNOWN);
            }
            Optional<SharedSignupRecord> found = store.find(applicationId);
            if (found.isEmpty()) {
                // No stored owner exists to compare. The caller was authenticated at the HTTP boundary and
                // supplied a well-formed owner binding, which is the ownership proof available for a missing row.
                return SignupState.of(SignupStateKind.NONE);
            }
            SharedSignupRecord row = found.get();
            if (!constantTimeEquals(row.ownerHmac(), owner)) {
                return SignupState.of(SignupStateKind.UNKNOWN);
            }
            return switch (row.state()) {
                case NOT_STARTED -> SignupState.of(SignupStateKind.NOT_STARTED);
                case IN_PROGRESS -> SignupState.of(SignupStateKind.IN_PROGRESS);
                case COMPLETED -> row.accountId() == null
                        ? SignupState.of(SignupStateKind.UNKNOWN)
                        : new SignupState(SignupStateKind.COMPLETED, row.accountId());
            };
        } catch (RuntimeException failure) {
            return SignupState.of(SignupStateKind.UNKNOWN);
        }
    }

    private String requireOwner(String ownerEmail) {
        String owner = ownerBinding.bind(ownerEmail);
        if (owner == null) {
            throw new SharedSignupException(Reason.INVALID_REQUEST);
        }
        return owner;
    }

    private static void requireApplicationId(String applicationId) {
        if (applicationId == null || !APPLICATION_ID.matcher(applicationId).matches()) {
            throw new SharedSignupException(Reason.INVALID_REQUEST);
        }
    }

    private static void requireHash(String hash) {
        if (hash == null || !HASH_HEX.matcher(hash).matches()) {
            throw new SharedSignupException(Reason.INVALID_REQUEST);
        }
    }

    private static Instant requireInstant(Instant value) {
        if (value == null) {
            throw new SharedSignupException(Reason.INVALID_REQUEST);
        }
        // timestamptz keeps microseconds; compare at the same precision.
        return value.truncatedTo(ChronoUnit.MICROS);
    }

    private static boolean validPassword(String password) {
        if (password == null || password.codePoints().anyMatch(Character::isISOControl)) {
            return false;
        }
        try {
            ByteBuffer bytes = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(password));
            return password.codePointCount(0, password.length()) >= 8 && bytes.remaining() <= 72;
        } catch (CharacterCodingException malformed) {
            return false;
        }
    }

    private static <T> T guard(Supplier<T> work) {
        try {
            return work.get();
        } catch (SharedSignupException refused) {
            throw refused;
        } catch (RuntimeException failure) {
            throw new SharedSignupException(Reason.UNAVAILABLE, failure);
        }
    }

    static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /** Beta computes the same SHA-256 hex over the raw ticket (contract §3.11.1: only a hash is stored). */
    public static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }
}
