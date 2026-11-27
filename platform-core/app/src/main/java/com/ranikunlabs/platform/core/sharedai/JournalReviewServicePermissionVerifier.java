package com.ranikunlabs.platform.core.sharedai;

import java.security.cert.X509Certificate;

/**
 * Adapter boundary for a transport-authenticated caller. No production implementation or identity
 * format is established here. The servlet container must validate the TLS peer chain first.
 */
@FunctionalInterface
public interface JournalReviewServicePermissionVerifier {
    boolean permitsJournalReview(X509Certificate[] transportVerifiedPeerChain);
}
