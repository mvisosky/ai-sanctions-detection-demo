package com.sanctions.api.auth;

import com.sanctions.domain.identity.OidcProviderConfig;
import com.sanctions.persistence.security.EnvelopeCryptoService;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.stereotype.Component;

/**
 * Dynamic multi-tenant {@link ClientRegistrationRepository} supporting:
 * <ol>
 *   <li>Static Platform Admin OIDC (Dex in local dev, enterprise IdP in production)</li>
 *   <li>Optional Social OIDC providers (Google / Microsoft)</li>
 *   <li>Dynamic per-tenant corporate OIDC providers loaded from {@code tenant_oidc_providers}</li>
 * </ol>
 */
@Component
public class DynamicTenantOidcRepository implements ClientRegistrationRepository {

    private static final Logger log = LoggerFactory.getLogger(DynamicTenantOidcRepository.class);
    public static final String PLATFORM_ADMIN_REGISTRATION_ID = "platform-admin";

    private final AuthStore authStore;
    private final EnvelopeCryptoService envelopeCryptoService;
    private final Map<String, ClientRegistration> staticRegistrations = new ConcurrentHashMap<>();
    private final Map<String, ClientRegistration> dynamicCache = new ConcurrentHashMap<>();

    public DynamicTenantOidcRepository(
            AuthStore authStore,
            ObjectProvider<EnvelopeCryptoService> envelopeCryptoServiceProvider,
            @Value("${sanctions.oidc.dex.issuer-uri:http://localhost:5556/dex}") String dexIssuerUri,
            @Value("${sanctions.oidc.dex.platform-client-id:sanctions-platform-admin}") String dexPlatformClientId,
            @Value("${sanctions.oidc.dex.platform-client-secret:dev-platform-admin-secret}") String dexPlatformClientSecret,
            @Value("${sanctions.oidc.social.google-client-id:}") String googleClientId,
            @Value("${sanctions.oidc.social.google-client-secret:}") String googleClientSecret,
            @Value("${sanctions.oidc.social.microsoft-client-id:}") String microsoftClientId,
            @Value("${sanctions.oidc.social.microsoft-client-secret:}") String microsoftClientSecret) {
        this.authStore = authStore;
        this.envelopeCryptoService = envelopeCryptoServiceProvider.getIfAvailable();

        staticRegistrations.put(PLATFORM_ADMIN_REGISTRATION_ID, buildManualOidcRegistration(
                PLATFORM_ADMIN_REGISTRATION_ID,
                "Platform Admin OIDC (Dex)",
                dexIssuerUri,
                dexPlatformClientId,
                dexPlatformClientSecret
        ));

        if (googleClientId != null && !googleClientId.isBlank()) {
            staticRegistrations.put("google", buildManualOidcRegistration(
                    "google",
                    "Google",
                    "https://accounts.google.com",
                    googleClientId,
                    googleClientSecret
            ));
        }

        if (microsoftClientId != null && !microsoftClientId.isBlank()) {
            staticRegistrations.put("microsoft", buildManualOidcRegistration(
                    "microsoft",
                    "Microsoft Entra ID",
                    "https://login.microsoftonline.com/common/v2.0",
                    microsoftClientId,
                    microsoftClientSecret
            ));
        }
    }

    @Override
    public ClientRegistration findByRegistrationId(String registrationId) {
        if (registrationId == null || registrationId.isBlank()) {
            return null;
        }
        ClientRegistration staticReg = staticRegistrations.get(registrationId);
        if (staticReg != null) {
            return staticReg;
        }
        return dynamicCache.computeIfAbsent(registrationId, this::loadTenantRegistration);
    }

    public void evict(String registrationId) {
        if (registrationId != null) {
            dynamicCache.remove(registrationId);
        }
    }

    public void evictAll() {
        dynamicCache.clear();
    }

    private ClientRegistration loadTenantRegistration(String registrationId) {
        OidcProviderConfig config = authStore.findOidcProviderByRegistrationId(registrationId).orElse(null);
        if (config == null || !config.enabled()) {
            return null;
        }
        String clientSecret = decryptSecret(config.encryptedClientSecretJson());
        return buildManualOidcRegistration(
                config.registrationId(),
                config.displayName(),
                config.issuerUri(),
                config.clientId(),
                clientSecret
        );
    }

    private String decryptSecret(String encryptedJson) {
        if (encryptedJson == null || encryptedJson.isBlank()) {
            return "";
        }
        if (envelopeCryptoService != null && encryptedJson.trim().startsWith("{")) {
            try {
                return envelopeCryptoService.decryptFromEnvelopeJson(encryptedJson);
            } catch (Exception ex) {
                log.warn("Failed to decrypt OIDC client secret envelope, falling back to raw value: {}", ex.getMessage());
            }
        }
        return encryptedJson;
    }

    private static ClientRegistration buildManualOidcRegistration(String registrationId,
                                                                  String clientName,
                                                                  String issuerUri,
                                                                  String clientId,
                                                                  String clientSecret) {
        String base = issuerUri.endsWith("/") ? issuerUri.substring(0, issuerUri.length() - 1) : issuerUri;
        return ClientRegistration.withRegistrationId(registrationId)
                .clientName(clientName)
                .clientId(clientId)
                .clientSecret(clientSecret == null ? "" : clientSecret)
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .scope("openid", "profile", "email", "groups")
                .issuerUri(base)
                .authorizationUri(base + "/auth")
                .tokenUri(base + "/token")
                .jwkSetUri(base + "/keys")
                .userInfoUri(base + "/userinfo")
                .userNameAttributeName("sub")
                .build();
    }
}
