package com.ranikunlabs.platform.identity.adapter.productclient;

import com.ranikunlabs.platform.identity.application.port.productclient.ProductClientLookupException;
import com.ranikunlabs.platform.identity.application.port.productclient.ProductClientLookupException.Reason;
import com.ranikunlabs.platform.identity.application.port.productclient.RegisteredProductClient;
import com.ranikunlabs.platform.identity.core.Product;
import com.ranikunlabs.platform.identity.core.ProductClientChannel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PostgreSQL 등록부와 같은 값과 거절 이유를 내는지 본다(RPL-559). */
class FixedProductClientReaderTest {

    private final FixedProductClientReader reader = new FixedProductClientReader();

    @Test
    void returnsTheSeededClients() {
        assertThat(reader.requireEnabled("carelog-web"))
                .isEqualTo(new RegisteredProductClient("carelog-web", Product.CARELOG, ProductClientChannel.WEB));
        assertThat(reader.requireEnabled("carelog-mobile"))
                .isEqualTo(new RegisteredProductClient("carelog-mobile", Product.CARELOG, ProductClientChannel.MOBILE));
    }

    @Test
    void failsClosedWithTheSameReasons() {
        assertRefused(null, Reason.INVALID_PRODUCT_CLIENT_ID);
        assertRefused("invalid client", Reason.INVALID_PRODUCT_CLIENT_ID);
        assertRefused("Carelog-Web", Reason.INVALID_PRODUCT_CLIENT_ID);
        assertRefused("unknown-client", Reason.UNKNOWN_PRODUCT_CLIENT);
    }

    private void assertRefused(String clientId, Reason reason) {
        assertThatThrownBy(() -> reader.requireEnabled(clientId))
                .isInstanceOfSatisfying(ProductClientLookupException.class, error -> assertThat(error.reason()).isEqualTo(reason));
    }
}
