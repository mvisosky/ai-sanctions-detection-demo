package com.sanctions.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.api.auth.AuthController;
import com.sanctions.api.auth.AuthStore;
import com.sanctions.api.auth.AuthStore.DomainDiscoveryMatch;
import com.sanctions.api.auth.SessionTokenService;
import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.identity.OidcProviderConfig;
import com.sanctions.domain.identity.TenantRole;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;

class AuthSelfSignupAndAdminTest {

    private InMemoryAuthStore authStore;
    private SessionTokenService sessionTokenService;
    private AuthController authController;

    @BeforeEach
    void setUp() {
        authStore = new InMemoryAuthStore();
        sessionTokenService = new SessionTokenService();
        authController = new AuthController(authStore, sessionTokenService, "http://localhost:8080");
    }

    @Test
    void corporateDomainCollisionBlocksShadowTenantOnSelfSignup() {
        UUID enterpriseId = UUID.randomUUID();
        authStore.verifiedDomains.put("acmecorp.example", new DomainDiscoveryMatch(
                enterpriseId,
                "Acme Global Trade Corp",
                true,
                "acme-corp",
                "Acme Okta SSO",
                "https://acme.okta.example/oauth2/default"
        ));

        ResponseEntity<AuthController.SelfSignupResponse> response = authController.selfSignup(
                new AuthController.SelfSignupRequest(
                        "Acme Shadow Division",
                        "alice@acmecorp.example",
                        "SHOPIFY"
                ),
                new MockHttpServletResponse()
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().status()).isEqualTo("CORPORATE_SSO_REQUIRED");
        assertThat(response.getBody().ssoAuthorizationUrl()).contains("/oauth2/authorization/acme-corp");
        assertThat(authStore.provisionCount.get()).isZero();
    }

    @Test
    void standaloneSmbSelfSignupProvisionsTrialTenantAndSession() {
        MockHttpServletResponse servletResponse = new MockHttpServletResponse();
        ResponseEntity<AuthController.SelfSignupResponse> response = authController.selfSignup(
                new AuthController.SelfSignupRequest(
                        "DroneShop Precision",
                        "founder@droneshop.io",
                        "SHOPIFY"
                ),
                servletResponse
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().status()).isEqualTo("CREATED");
        assertThat(response.getBody().trialScreeningLimit()).isEqualTo(50);
        assertThat(response.getBody().sessionToken()).startsWith("sg_sess_");
        assertThat(authStore.provisionCount.get()).isEqualTo(1);
        assertThat(sessionTokenService.resolveSession(response.getBody().sessionToken())).isPresent();
    }

    @Test
    void homeRealmDiscoveryRoutesVerifiedCorporateDomainToOidc() {
        UUID enterpriseId = UUID.randomUUID();
        authStore.verifiedDomains.put("acmecorp.example", new DomainDiscoveryMatch(
                enterpriseId,
                "Acme Global Trade Corp",
                true,
                "acme-corp",
                "Acme Okta SSO",
                "https://acme.okta.example/oauth2/default"
        ));

        var discovery = authController.discover(new AuthController.DiscoverRequest("officer@acmecorp.example"));
        assertThat(discovery.ssoRequired()).isTrue();
        assertThat(discovery.ssoEnforced()).isTrue();
        assertThat(discovery.authorizationUrl()).isEqualTo("http://localhost:8080/oauth2/authorization/acme-corp");
    }

    @Test
    void passwordlessMagicLinkRoundTripIssuesValidSessionAndEnforcesSingleUse() {
        ResponseEntity<AuthController.MagicLinkRequestResponse> reqResp = authController.requestMagicLink(
                new AuthController.MagicLinkRequest("smb@shop.example"));
        assertThat(reqResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reqResp.getBody()).isNotNull();
        String rawToken = reqResp.getBody().devToken();
        assertThat(rawToken).isNotBlank();

        ResponseEntity<AuthController.MagicLinkVerifyResponse> verifyResp = authController.verifyMagicLink(
                new AuthController.MagicLinkVerifyRequest(rawToken),
                new MockHttpServletResponse()
        );
        assertThat(verifyResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(verifyResp.getBody()).isNotNull();
        assertThat(verifyResp.getBody().authenticated()).isTrue();
        assertThat(verifyResp.getBody().sessionToken()).startsWith("sg_sess_");

        // Second attempt with the same single-use token must fail with 401
        ResponseEntity<AuthController.MagicLinkVerifyResponse> replayResp = authController.verifyMagicLink(
                new AuthController.MagicLinkVerifyRequest(rawToken),
                new MockHttpServletResponse()
        );
        assertThat(replayResp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private static final class InMemoryAuthStore implements AuthStore {
        final Map<String, DomainDiscoveryMatch> verifiedDomains = new ConcurrentHashMap<>();
        final Map<String, MagicLinkRecord> magicLinks = new ConcurrentHashMap<>();
        final AtomicInteger provisionCount = new AtomicInteger();

        @Override
        public Optional<DomainDiscoveryMatch> findVerifiedDomain(String domain) {
            return Optional.ofNullable(verifiedDomains.get(domain));
        }

        @Override
        public Optional<OidcProviderConfig> findOidcProviderByRegistrationId(String registrationId) {
            return Optional.empty();
        }

        @Override
        public List<OidcProviderConfig> findAllEnabledOidcProviders() {
            return List.of();
        }

        @Override
        public Optional<UUID> findMerchantIdByShopifyDomain(String shopDomain) {
            return Optional.empty();
        }

        @Override
        public Optional<ApiKeyPrincipalMatch> findActiveApiKeyBySha256(String sha256Hex) {
            return Optional.empty();
        }

        @Override
        public void touchApiKeyLastUsed(UUID apiKeyId, Instant usedAt) {}

        @Override
        public void createMagicLink(UUID tokenId, String email, UUID merchantId, String tokenSha256,
                                    String purpose, Instant expiresAt) {
            magicLinks.put(tokenSha256, new MagicLinkRecord(tokenId, email, merchantId, purpose, expiresAt));
        }

        @Override
        public Optional<MagicLinkRecord> consumeMagicLink(String tokenSha256, Instant now) {
            MagicLinkRecord rec = magicLinks.remove(tokenSha256);
            if (rec == null || rec.expiresAt().isBefore(now)) {
                return Optional.empty();
            }
            return Optional.of(rec);
        }

        @Override
        public Optional<AuthenticatedPrincipal> findPrincipalByEmail(String email) {
            return Optional.empty();
        }

        @Override
        public SelfSignupProvisionResult provisionSelfSignupTenant(String organizationName,
                                                                   String slug,
                                                                   String workEmail,
                                                                   String connectorHint,
                                                                   int trialScreeningLimit,
                                                                   int trialDays) {
            provisionCount.incrementAndGet();
            return new SelfSignupProvisionResult(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    organizationName,
                    slug,
                    trialScreeningLimit,
                    Instant.now().plus(trialDays, ChronoUnit.DAYS),
                    Set.of(TenantRole.TENANT_ADMIN)
            );
        }
    }
}
