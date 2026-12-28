package com.ranikunlabs.platform.identity.application.port;

/** Typed boundary for password credential verification. */
public interface CredentialPort {

    /**
     * Verifies a login identifier and password.
     *
     * <p>Invalid credentials must retain the existing authentication failure mapping at the
     * application/API boundary. Product profile claims are intentionally resolved separately.
     * Missing login identifiers and password mismatches both throw the same
     * {@link InvalidCredentialsException}.
     */
    AuthenticatedIdentity authenticate(String loginId, String password) throws InvalidCredentialsException;

    /**
     * Same verification as {@link #authenticate}, but an adapter that limits consecutive attempts keeps the
     * attempt counted until {@link #loginCompleted} is called. Use it when the login needs another decision
     * after the password check.
     */
    default AuthenticatedIdentity verify(String loginId, String password) throws InvalidCredentialsException {
        return authenticate(loginId, password);
    }

    /** Clears the attempts counted by {@link #verify}. Adapters without an attempt limit do nothing. */
    default void loginCompleted(AuthenticatedIdentity identity) {
    }

    /**
     * Verifies a normalized email and password through the verified email owner row (RPL-673). The default
     * refuses every attempt, so an adapter that does not implement email login can never grant access.
     */
    default AuthenticatedIdentity verifyEmail(String normalizedEmail, String password) throws InvalidCredentialsException {
        throw new InvalidCredentialsException();
    }
}
