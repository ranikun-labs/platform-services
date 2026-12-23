package com.ranikunlabs.platform.identity.adapter.productclient;

import com.ranikunlabs.platform.identity.application.port.productclient.ProductClientLookupException;
import com.ranikunlabs.platform.identity.application.port.productclient.ProductClientLookupException.Reason;
import com.ranikunlabs.platform.identity.application.port.productclient.ProductClientReader;
import com.ranikunlabs.platform.identity.application.port.productclient.RegisteredProductClient;
import com.ranikunlabs.platform.identity.core.Product;
import com.ranikunlabs.platform.identity.core.ProductClientChannel;
import com.ranikunlabs.platform.identity.core.ProductClientIdPolicy;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Product-client registry for {@code store=dynamodb} (RPL-559): the clients the V1 migration seeds, kept in code.
 *
 * <p>The registry is configuration, not runtime data: a migration is its only writer and no API changes it. So it needs no
 * DynamoDB table. Adding or disabling a client is a reviewed code change and a deployment.
 * {@code IdentitySchemaMigrationTest} fails when this list and the migrated table differ.
 */
public final class FixedProductClientReader implements ProductClientReader {

    /** Every enabled client. A client that is not listed is unknown and refused. */
    public static final List<RegisteredProductClient> CLIENTS = List.of(
            new RegisteredProductClient("carelog-web", Product.CARELOG, ProductClientChannel.WEB),
            new RegisteredProductClient("carelog-mobile", Product.CARELOG, ProductClientChannel.MOBILE));

    private static final Map<String, RegisteredProductClient> BY_ID = CLIENTS.stream()
            .collect(Collectors.toUnmodifiableMap(RegisteredProductClient::clientId, Function.identity()));

    @Override
    public RegisteredProductClient requireEnabled(String clientId) throws ProductClientLookupException {
        if (!ProductClientIdPolicy.isValid(clientId)) {
            throw new ProductClientLookupException(Reason.INVALID_PRODUCT_CLIENT_ID);
        }
        RegisteredProductClient client = BY_ID.get(clientId);
        if (client == null) {
            throw new ProductClientLookupException(Reason.UNKNOWN_PRODUCT_CLIENT);
        }
        return client;
    }
}
