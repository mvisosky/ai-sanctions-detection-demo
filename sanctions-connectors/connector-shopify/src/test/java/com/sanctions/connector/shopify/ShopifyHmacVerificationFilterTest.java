package com.sanctions.connector.shopify;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ShopifyHmacVerificationFilterTest {

    private static final String SECRET = "shpss_test_secret_1234567890";

    @Test
    void allowsValidHmacAndPreservesRepeatableBodyRead() throws Exception {
        ShopifyHmacVerificationFilter filter = new ShopifyHmacVerificationFilter(SECRET);
        String payload = "{\"id\":987654321,\"email\":\"buyer@example.com\",\"total_price\":\"249.50\"}";
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        String validHmac = ShopifyHmacVerificationFilter.computeBase64Hmac(bytes, SECRET);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhooks/shopify/orders-create");
        request.setContent(bytes);
        request.addHeader(ShopifyHmacVerificationFilter.SHOPIFY_HMAC_HEADER, validHmac);
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> firstRead = new AtomicReference<>();
        AtomicReference<String> secondRead = new AtomicReference<>();
        FilterChain chain = (req, res) -> {
            firstRead.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            secondRead.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        };

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(firstRead.get()).isEqualTo(payload);
        assertThat(secondRead.get()).isEqualTo(payload);
    }

    @Test
    void rejectsInvalidHmacWith401() throws Exception {
        ShopifyHmacVerificationFilter filter = new ShopifyHmacVerificationFilter(SECRET);
        byte[] bytes = "{\"id\":123}".getBytes(StandardCharsets.UTF_8);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhooks/shopify/orders-create");
        request.setContent(bytes);
        request.addHeader(ShopifyHmacVerificationFilter.SHOPIFY_HMAC_HEADER, "aW52YWxpZC1obWFjLWRpZ2VzdA==");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<Boolean> chainInvoked = new AtomicReference<>(false);
        filter.doFilter(request, response, (req, res) -> chainInvoked.set(true));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chainInvoked.get()).isFalse();
    }

    @Test
    void rejectsMissingHmacHeaderWith401() throws Exception {
        ShopifyHmacVerificationFilter filter = new ShopifyHmacVerificationFilter(SECRET);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhooks/shopify/customers-redact");
        request.setContent("{\"shop_domain\":\"demo.myshopify.com\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            throw new AssertionError("FilterChain must not run when HMAC header is missing");
        });

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void skipsNonShopifyPaths() throws Exception {
        ShopifyHmacVerificationFilter filter = new ShopifyHmacVerificationFilter(SECRET);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/cases");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<Boolean> chainInvoked = new AtomicReference<>(false);
        filter.doFilter(request, response, (req, res) -> chainInvoked.set(true));

        assertThat(chainInvoked.get()).isTrue();
    }
}
