package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.core.Product;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Kind;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Pending;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.util.UUID;

/** 시험 전용. 가입 대기를 만들고 확인까지 마친다. */
final class GoogleSignups {

    private GoogleSignups() {
    }

    static GoogleAccountPort.Confirmation confirm(DynamoDbClient dynamo, String identity, String status, DynamoGoogleAccountAdapter accounts,
                                                  String sub, String email, UUID candidate, long now) {
        String hash = UUID.randomUUID().toString();
        new DynamoGoogleSignupPendingAdapter(dynamo, identity, status, 0)
                .save(hash, new Pending(Kind.SIGNUP, sub, email, null, null, null, null, null, now, now + 600));
        return accounts.confirmSignup(hash, sub, email, candidate, now, new TermsConsent(
                Product.DEV_HARNESS, "1.0", "1.0", TermsConsent.GOOGLE, true, null, now));
    }
}
