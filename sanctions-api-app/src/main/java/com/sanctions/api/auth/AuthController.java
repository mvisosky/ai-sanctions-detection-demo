package com.sanctions.api.auth;

import com.sanctions.api.auth.AuthStore.DomainDiscoveryMatch;
import com.sanctions.api.auth.AuthStore.MagicLinkRecord;
import com.sanctions.api.auth.AuthStore.SelfSignupProvisionResult;
import com.sanctions.domain.identity.AuthMethod;
import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.identity.TenantRole;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Multi-tenant authentication endpoints:
 * <ul>
 *   <li>{@code POST /api/v1/auth/discover} — Home Realm Discovery against {@code tenant_verified_domains}</li>
 *   <li>{@code POST /api/v1/auth/magic-link/request} &amp; {@code /verify} — Passwordless Email Magic Link</li>
 *   <li>{@code POST /api/v1/auth/signup} — SMB/B2B Self-Signup with corporate SSO domain-collision guard</li>
 *   <li>{@code GET /api/v1/auth/me} — Active principal metadata</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    public static final int DEFAULT_TRIAL_SCREENING_LIMIT = 50;
    public static final int DEFAULT_TRIAL_DAYS = 7;

    private final AuthStore authStore;
    private final SessionTokenService sessionTokenService;
    private final String publicBaseUrl;

    public AuthController(AuthStore authStore,
                          SessionTokenService sessionTokenService,
                          @Value("${sanctions.app.public-base-url:http://localhost:8080}") String publicBaseUrl) {
        this.authStore = authStore;
        this.sessionTokenService = sessionTokenService;
        this.publicBaseUrl = publicBaseUrl;
    }

    @PostMapping("/discover")
    public DomainDiscoveryResponse discover(@Valid @RequestBody DiscoverRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase();
        String domain = extractDomain(normalizedEmail);
        Optional<DomainDiscoveryMatch> matchOpt = authStore.findVerifiedDomain(domain);

        if (matchOpt.isPresent()) {
            DomainDiscoveryMatch match = matchOpt.get();
            String regId = match.registrationId() != null ? match.registrationId() : "tenant-" + match.merchantId();
            String authUrl = publicBaseUrl + "/oauth2/authorization/" + regId;
            List<String> methods = match.ssoEnforced()
                    ? List.of("OIDC_SSO")
                    : List.of("OIDC_SSO", "MAGIC_LINK", "PASSKEY", "GOOGLE_OIDC", "MICROSOFT_OIDC");

            return new DomainDiscoveryResponse(
                    normalizedEmail,
                    domain,
                    match.ssoEnforced() || match.registrationId() != null,
                    match.ssoEnforced(),
                    match.merchantId().toString(),
                    match.tenantName(),
                    match.providerDisplayName() != null ? match.providerDisplayName() : match.tenantName() + " SSO",
                    authUrl,
                    methods
            );
        }

        return new DomainDiscoveryResponse(
                normalizedEmail,
                domain,
                false,
                false,
                null,
                null,
                null,
                null,
                List.of("MAGIC_LINK", "PASSKEY", "GOOGLE_OIDC", "MICROSOFT_OIDC")
        );
    }

    @PostMapping("/magic-link/request")
    public ResponseEntity<MagicLinkRequestResponse> requestMagicLink(@Valid @RequestBody MagicLinkRequest request) {
        String email = request.email().trim().toLowerCase();
        String domain = extractDomain(email);

        Optional<DomainDiscoveryMatch> domainMatch = authStore.findVerifiedDomain(domain);
        if (domainMatch.isPresent() && domainMatch.get().ssoEnforced()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new MagicLinkRequestResponse(
                            false,
                            "Corporate SSO is enforced for domain " + domain + ". Please sign in via your corporate IdP.",
                            null
                    ));
        }

        String rawToken = sessionTokenService.generateRandomToken(32);
        String tokenSha256 = SessionTokenService.sha256Hex(rawToken);
        UUID merchantId = domainMatch.map(DomainDiscoveryMatch::merchantId)
                .orElseGet(() -> authStore.findPrincipalByEmail(email)
                        .map(AuthenticatedPrincipal::tenantId)
                        .orElse(null));

        authStore.createMagicLink(
                UUID.randomUUID(),
                email,
                merchantId,
                tokenSha256,
                "LOGIN",
                Instant.now().plus(15, ChronoUnit.MINUTES)
        );

        return ResponseEntity.ok(new MagicLinkRequestResponse(
                true,
                "One-time sign-in link sent to " + email + " (expires in 15 minutes).",
                rawToken
        ));
    }

    @PostMapping("/magic-link/verify")
    public ResponseEntity<MagicLinkVerifyResponse> verifyMagicLink(@Valid @RequestBody MagicLinkVerifyRequest request,
                                                                   HttpServletResponse response) {
        String tokenSha256 = SessionTokenService.sha256Hex(request.token().trim());
        Optional<MagicLinkRecord> consumed = authStore.consumeMagicLink(tokenSha256, Instant.now());
        if (consumed.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MagicLinkVerifyResponse(false, null, null, "Magic link is invalid, expired, or already used."));
        }

        MagicLinkRecord record = consumed.get();
        AuthenticatedPrincipal principal = authStore.findPrincipalByEmail(record.email())
                .orElseGet(() -> new AuthenticatedPrincipal(
                        UUID.randomUUID(),
                        record.email(),
                        record.merchantId(),
                        Set.of(TenantRole.TENANT_ADMIN),
                        Set.of(),
                        AuthMethod.MAGIC_LINK,
                        UUID.randomUUID().toString()
                ));

        String sessionToken = sessionTokenService.issueSession(principal, 12);
        attachSessionCookie(response, sessionToken);
        return ResponseEntity.ok(new MagicLinkVerifyResponse(true, sessionToken, principal, "Authenticated successfully."));
    }

    @PostMapping("/signup")
    public ResponseEntity<SelfSignupResponse> selfSignup(@Valid @RequestBody SelfSignupRequest request,
                                                         HttpServletResponse response) {
        String normalizedEmail = request.workEmail().trim().toLowerCase();
        String domain = extractDomain(normalizedEmail);

        // Corporate domain-collision guard: never create a shadow tenant for an sso_enforced enterprise org
        Optional<DomainDiscoveryMatch> verifiedCorp = authStore.findVerifiedDomain(domain);
        if (verifiedCorp.isPresent() && verifiedCorp.get().ssoEnforced()) {
            DomainDiscoveryMatch corp = verifiedCorp.get();
            String regId = corp.registrationId() != null ? corp.registrationId() : "tenant-" + corp.merchantId();
            String authUrl = publicBaseUrl + "/oauth2/authorization/" + regId;
            return ResponseEntity.ok(new SelfSignupResponse(
                    "CORPORATE_SSO_REQUIRED",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    corp.tenantName(),
                    corp.providerDisplayName() != null ? corp.providerDisplayName() : corp.tenantName() + " OIDC",
                    authUrl,
                    "Your corporate domain (" + domain + ") is already managed by " + corp.tenantName()
                            + " with SSO enforced. Sign in with Corporate SSO instead of creating a shadow workspace."
            ));
        }

        String slug = request.organizationName().trim().toLowerCase().replaceAll("[^a-z0-9]+", "-");
        if (slug.isBlank()) {
            slug = "workspace";
        }

        SelfSignupProvisionResult provisioned = authStore.provisionSelfSignupTenant(
                request.organizationName().trim(),
                slug,
                normalizedEmail,
                request.primaryConnector(),
                DEFAULT_TRIAL_SCREENING_LIMIT,
                DEFAULT_TRIAL_DAYS
        );

        // Issue email verification magic link + immediate trial session token
        String verificationToken = sessionTokenService.generateRandomToken(24);
        authStore.createMagicLink(
                UUID.randomUUID(),
                normalizedEmail,
                provisioned.merchantId(),
                SessionTokenService.sha256Hex(verificationToken),
                "SIGNUP_VERIFY",
                Instant.now().plus(24, ChronoUnit.HOURS)
        );

        AuthenticatedPrincipal principal = new AuthenticatedPrincipal(
                provisioned.userId(),
                normalizedEmail,
                provisioned.merchantId(),
                provisioned.assignedRoles(),
                Set.of(),
                AuthMethod.MAGIC_LINK,
                UUID.randomUUID().toString()
        );
        String sessionToken = sessionTokenService.issueSession(principal, 12);
        attachSessionCookie(response, sessionToken);

        return ResponseEntity.status(HttpStatus.CREATED).body(new SelfSignupResponse(
                "CREATED",
                provisioned.merchantId().toString(),
                provisioned.organizationName(),
                provisioned.trialScreeningLimit(),
                DEFAULT_TRIAL_DAYS,
                sessionToken,
                verificationToken,
                null,
                null,
                null,
                "Workspace provisioned in Suggest-Only safe mode with 7-day trial ("
                        + provisioned.trialScreeningLimit() + " screenings)."
        ));
    }

    @GetMapping("/me")
    public ResponseEntity<AuthenticatedPrincipal> me() {
        return TenantContextHolder.current()
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletResponse response) {
        ResponseCookie expired = ResponseCookie.from(SessionTokenAuthFilter.SESSION_COOKIE_NAME, "")
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, expired.toString());
        return ResponseEntity.noContent().build();
    }

    private void attachSessionCookie(HttpServletResponse response, String sessionToken) {
        ResponseCookie cookie = ResponseCookie.from(SessionTokenAuthFilter.SESSION_COOKIE_NAME, sessionToken)
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(12 * 3600)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private static String extractDomain(String email) {
        int at = email.indexOf('@');
        return (at >= 0 && at < email.length() - 1) ? email.substring(at + 1).trim().toLowerCase() : "";
    }

    public record DiscoverRequest(@NotBlank @Email String email) {}

    public record DomainDiscoveryResponse(
            String email,
            String domain,
            boolean ssoRequired,
            boolean ssoEnforced,
            String tenantId,
            String tenantName,
            String providerDisplayName,
            String authorizationUrl,
            List<String> allowedMethods
    ) {}

    public record MagicLinkRequest(@NotBlank @Email String email) {}

    public record MagicLinkRequestResponse(boolean sent, String message, String devToken) {}

    public record MagicLinkVerifyRequest(@NotBlank String token) {}

    public record MagicLinkVerifyResponse(
            boolean authenticated,
            String sessionToken,
            AuthenticatedPrincipal principal,
            String message
    ) {}

    public record SelfSignupRequest(
            @NotBlank String organizationName,
            @NotBlank @Email String workEmail,
            String primaryConnector
    ) {}

    public record SelfSignupResponse(
            String status,
            String merchantId,
            String organizationName,
            Integer trialScreeningLimit,
            Integer trialDays,
            String sessionToken,
            String verificationToken,
            String existingTenantName,
            String ssoProviderName,
            String ssoAuthorizationUrl,
            String message
    ) {}
}
