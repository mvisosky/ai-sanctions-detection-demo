package com.sanctions.api.auth;

import com.sanctions.connector.shopify.ShopifyHmacVerificationFilter;
import com.sanctions.connector.shopify.ShopifySessionTokenValidator;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Multi-protocol Spring Security filter chain supporting:
 * <ol>
 *   <li>Dynamic per-tenant OIDC SSO &amp; Platform Admin Dex OIDC</li>
 *   <li>Shopify App Bridge v4 HS256 Session Token JWT</li>
 *   <li>Passwordless Email Magic Link &amp; Self-Signup BFF Session Tokens</li>
 *   <li>Scoped M2M API Keys ({@code X-API-Key} SHA-256 lookup)</li>
 *   <li>Shopify HMAC-SHA256 webhook signature enforcement on {@code /webhooks/shopify/**}</li>
 * </ol>
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            DynamicTenantOidcRepository dynamicTenantOidcRepository,
            ShopifySessionTokenValidator shopifySessionTokenValidator,
            AuthStore authStore,
            SessionTokenService sessionTokenService,
            @Value("${sanctions.shopify.api-secret:dev-shopify-api-secret}") String shopifyApiSecret,
            @Value("${sanctions.shopify.webhook-path-prefix:/webhooks/shopify/}") String shopifyWebhookPrefix) throws Exception {

        ShopifyHmacVerificationFilter shopifyHmacFilter =
                new ShopifyHmacVerificationFilter(shopifyApiSecret, shopifyWebhookPrefix);
        ShopifySessionTokenAuthFilter shopifyJwtFilter =
                new ShopifySessionTokenAuthFilter(shopifySessionTokenValidator, authStore);
        ApiKeyAuthFilter apiKeyFilter = new ApiKeyAuthFilter(authStore);
        SessionTokenAuthFilter sessionTokenFilter = new SessionTokenAuthFilter(sessionTokenService);

        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/**", "/webhooks/**"))
                .exceptionHandling(ex -> ex
                        .defaultAuthenticationEntryPointFor(
                                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                                request -> request.getRequestURI() != null && request.getRequestURI().startsWith("/api/")
                        ))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/info", "/actuator/prometheus").permitAll()
                        .requestMatchers("/webhooks/**").permitAll()
                        .requestMatchers(
                                "/api/v1/auth/discover",
                                "/api/v1/auth/magic-link/**",
                                "/api/v1/auth/signup",
                                "/api/v1/auth/logout"
                        ).permitAll()
                        .requestMatchers("/api/v1/admin/**")
                        .hasAnyRole("PLATFORM_ADMIN", "PLATFORM_SUPPORT", "PLATFORM_AUDITOR")
                        .requestMatchers("/api/v1/**").authenticated()
                        .anyRequest().permitAll()
                )
                .oauth2Login(oauth2 -> oauth2
                        .clientRegistrationRepository(dynamicTenantOidcRepository)
                )
                .addFilterBefore(shopifyHmacFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(apiKeyFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(shopifyJwtFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(sessionTokenFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(List.of("http://localhost:*", "https://*.myshopify.com"));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }
}
