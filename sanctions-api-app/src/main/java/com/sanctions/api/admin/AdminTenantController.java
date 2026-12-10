package com.sanctions.api.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.api.auth.DynamicTenantOidcRepository;
import com.sanctions.api.auth.TenantContextHolder;
import com.sanctions.domain.billing.PricingTier;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.identity.MerchantTenant;
import com.sanctions.domain.identity.OidcProviderConfig;
import com.sanctions.domain.identity.OnboardingSource;
import com.sanctions.domain.identity.TenantRole;
import com.sanctions.domain.identity.TenantStatus;
import com.sanctions.persistence.audit.PlatformAdminAuditEvent;
import com.sanctions.persistence.audit.PlatformAdminAuditRepository;
import com.sanctions.persistence.security.EnvelopeCryptoService;
import com.sanctions.persistence.tenant.IdentityOidcRepository;
import com.sanctions.persistence.tenant.IdentityOidcRepository.UserRecord;
import com.sanctions.persistence.tenant.IdentityOidcRepository.VerifiedDomainRecord;
import com.sanctions.persistence.tenant.MerchantPolicyRepository;
import com.sanctions.persistence.tenant.MerchantTenantRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Platform Admin Console API for onboarding enterprise tenants, managing self-signed-up accounts,
 * configuring per-tenant OIDC SSO IdPs (encrypting client secrets via {@link EnvelopeCryptoService}),
 * and claiming verified corporate domains for Home Realm Discovery.
 * Every mutating action is recorded in append-only {@code platform_admin_audit_events}.
 */
@RestController
@RequestMapping("/api/v1/admin/tenants")
public class AdminTenantController {

    private final MerchantTenantRepository tenantRepository;
    private final MerchantPolicyRepository policyRepository;
    private final IdentityOidcRepository identityRepository;
    private final PlatformAdminAuditRepository adminAuditRepository;
    private final EnvelopeCryptoService cryptoService;
    private final DynamicTenantOidcRepository oidcRegistrationRepository;
    private final TenantContextHolder tenantContextHolder;
    private final ObjectMapper objectMapper;

    public AdminTenantController(MerchantTenantRepository tenantRepository,
                                 MerchantPolicyRepository policyRepository,
                                 IdentityOidcRepository identityRepository,
                                 PlatformAdminAuditRepository adminAuditRepository,
                                 EnvelopeCryptoService cryptoService,
                                 DynamicTenantOidcRepository oidcRegistrationRepository,
                                 TenantContextHolder tenantContextHolder,
                                 ObjectMapper objectMapper) {
        this.tenantRepository = tenantRepository;
        this.policyRepository = policyRepository;
        this.identityRepository = identityRepository;
        this.adminAuditRepository = adminAuditRepository;
        this.cryptoService = cryptoService;
        this.oidcRegistrationRepository = oidcRegistrationRepository;
        this.tenantContextHolder = tenantContextHolder;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN','PLATFORM_SUPPORT','PLATFORM_AUDITOR')")
    @Transactional(readOnly = true)
    public List<MerchantTenant> listTenants(
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        tenantContextHolder.bindCurrentRlsContext();
        return tenantRepository.findAll(Math.min(Math.max(1, limit), 500), Math.max(0, offset));
    }

    @GetMapping("/{merchantId}")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN','PLATFORM_SUPPORT','PLATFORM_AUDITOR')")
    @Transactional(readOnly = true)
    public TenantDetailResponse getTenantDetail(@PathVariable("merchantId") UUID merchantId) {
        tenantContextHolder.bindCurrentRlsContext();
        MerchantTenant tenant = tenantRepository.findById(merchantId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Tenant not found: " + merchantId));
        MerchantPolicyConfig policy = policyRepository.findOrDefault(merchantId);
        List<OidcProviderSummary> oidcProviders = identityRepository.findEnabledOidcProvidersByMerchant(merchantId)
                .stream()
                .map(OidcProviderSummary::fromConfig)
                .toList();
        List<VerifiedDomainRecord> domains = identityRepository.findDomainsByMerchant(merchantId);
        return new TenantDetailResponse(tenant, policy, oidcProviders, domains);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    @Transactional
    public TenantDetailResponse onboardEnterpriseTenant(@Valid @RequestBody OnboardTenantRequest request) {
        AuthenticatedPrincipal actor = TenantContextHolder.requirePrincipal();
        tenantContextHolder.bindCurrentRlsContext();

        UUID merchantId = UUID.randomUUID();
        PricingTier tier = request.pricingTier() != null ? request.pricingTier() : PricingTier.B2B_PRO;
        TenantStatus initialStatus = request.initialStatus() != null ? request.initialStatus() : TenantStatus.ACTIVE;
        String slug = normalizeSlug(request.slug() != null && !request.slug().isBlank()
                ? request.slug()
                : request.name());

        MerchantTenant created = tenantRepository.create(new MerchantTenant(
                merchantId,
                request.name().trim(),
                slug,
                OnboardingSource.ADMIN_PROVISIONED,
                initialStatus,
                tier,
                request.trialScreeningLimit() != null ? request.trialScreeningLimit() : tier.includedScreenings(),
                initialStatus == TenantStatus.TRIAL_ACTIVE
                        ? Instant.now().plus(tier.trialDays(), ChronoUnit.DAYS)
                        : null,
                request.ssoEnforced(),
                Instant.now()
        ));

        MerchantPolicyConfig policy = policyRepository.upsert(MerchantPolicyConfig.safeDefaults(merchantId));

        if (request.initialAdminEmail() != null && !request.initialAdminEmail().isBlank()) {
            UserRecord adminUser = identityRepository.createOrFindUser(
                    request.initialAdminEmail(),
                    request.name().trim() + " Admin",
                    Set.of(),
                    true
            );
            identityRepository.upsertMembership(adminUser.userId(), merchantId, Set.of(TenantRole.TENANT_ADMIN));
        }

        List<VerifiedDomainRecord> domains = List.of();
        if (request.corporateDomain() != null && !request.corporateDomain().isBlank()) {
            VerifiedDomainRecord domainRec = identityRepository.createDomain(
                    merchantId,
                    request.corporateDomain(),
                    "admin-verified-" + UUID.randomUUID().toString().substring(0, 8),
                    true
            );
            domains = List.of(domainRec);
        }

        recordAdminAudit(actor, "TENANT_ONBOARDED", merchantId, "MERCHANT_TENANT", merchantId.toString(),
                Map.of("name", created.name(), "pricingTier", tier.name(), "ssoEnforced", request.ssoEnforced()));

        return new TenantDetailResponse(created, policy, List.of(), domains);
    }

    @PatchMapping("/{merchantId}/status")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    @Transactional
    public MerchantTenant updateTenantStatus(@PathVariable("merchantId") UUID merchantId,
                                             @Valid @RequestBody UpdateTenantStatusRequest request) {
        AuthenticatedPrincipal actor = TenantContextHolder.requirePrincipal();
        tenantContextHolder.bindCurrentRlsContext();

        MerchantTenant existing = tenantRepository.findById(merchantId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Tenant not found: " + merchantId));

        if (request.status() != null) {
            tenantRepository.updateStatus(merchantId, request.status());
        }
        if (request.pricingTier() != null) {
            tenantRepository.updatePricingTier(merchantId, request.pricingTier());
        }
        if (request.ssoEnforced() != null) {
            tenantRepository.updateSsoEnforced(merchantId, request.ssoEnforced());
        }

        recordAdminAudit(actor, "TENANT_STATUS_UPDATED", merchantId, "MERCHANT_TENANT", merchantId.toString(),
                Map.of(
                        "previousStatus", existing.status().name(),
                        "newStatus", request.status() != null ? request.status().name() : existing.status().name(),
                        "reason", request.reason() != null ? request.reason() : "admin_update"
                ));

        return tenantRepository.findById(merchantId).orElse(existing);
    }

    @PutMapping("/{merchantId}/oidc")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    @Transactional
    public OidcProviderSummary configureOidcProvider(@PathVariable("merchantId") UUID merchantId,
                                                     @Valid @RequestBody ConfigureOidcRequest request) {
        AuthenticatedPrincipal actor = TenantContextHolder.requirePrincipal();
        tenantContextHolder.bindCurrentRlsContext();

        tenantRepository.findById(merchantId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Tenant not found: " + merchantId));

        String encryptedSecretJson = cryptoService.encryptToEnvelopeJson(request.clientSecret());

        OidcProviderConfig saved = identityRepository.upsertOidcProvider(new OidcProviderConfig(
                null,
                merchantId,
                request.registrationId().trim().toLowerCase(Locale.ROOT),
                request.displayName().trim(),
                request.issuerUri().trim(),
                request.clientId().trim(),
                encryptedSecretJson,
                request.groupClaimName() != null && !request.groupClaimName().isBlank()
                        ? request.groupClaimName().trim()
                        : "groups",
                request.groupRoleMap() != null ? request.groupRoleMap() : Map.of(),
                request.enabled()
        ));

        if (request.enforceSso() != null) {
            tenantRepository.updateSsoEnforced(merchantId, request.enforceSso());
        }
        oidcRegistrationRepository.evict(saved.registrationId());

        recordAdminAudit(actor, "TENANT_OIDC_CONFIGURED", merchantId, "OIDC_PROVIDER", saved.registrationId(),
                Map.of("issuerUri", saved.issuerUri(), "enabled", saved.enabled()));

        return OidcProviderSummary.fromConfig(saved);
    }

    @PostMapping("/{merchantId}/domains")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    @Transactional
    public VerifiedDomainRecord addCorporateDomain(@PathVariable("merchantId") UUID merchantId,
                                                   @Valid @RequestBody AddDomainRequest request) {
        AuthenticatedPrincipal actor = TenantContextHolder.requirePrincipal();
        tenantContextHolder.bindCurrentRlsContext();

        tenantRepository.findById(merchantId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Tenant not found: " + merchantId));

        String token = "sanctions-verify=" + UUID.randomUUID().toString().replace("-", "");
        VerifiedDomainRecord saved = identityRepository.createDomain(
                merchantId,
                request.domain(),
                token,
                request.verified()
        );

        recordAdminAudit(actor, "TENANT_DOMAIN_ADDED", merchantId, "VERIFIED_DOMAIN", saved.domain(),
                Map.of("domain", saved.domain(), "verified", saved.verified()));

        return saved;
    }

    private void recordAdminAudit(AuthenticatedPrincipal actor,
                                  String action,
                                  UUID targetMerchantId,
                                  String resourceType,
                                  String resourceId,
                                  Map<String, Object> details) {
        String detailsJson;
        try {
            detailsJson = objectMapper.writeValueAsString(details);
        } catch (Exception ex) {
            detailsJson = "{}";
        }
        adminAuditRepository.append(new PlatformAdminAuditEvent(
                UUID.randomUUID(),
                actor.userId(),
                actor.email(),
                actor.platformRoles(),
                action,
                targetMerchantId,
                resourceType,
                resourceId,
                detailsJson,
                Instant.now()
        ));
    }

    private static String normalizeSlug(String raw) {
        String base = raw.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-|-$)", "");
        return base.isBlank() ? "tenant-" + UUID.randomUUID().toString().substring(0, 6) : base;
    }

    public record OnboardTenantRequest(
            @NotBlank String name,
            String slug,
            PricingTier pricingTier,
            TenantStatus initialStatus,
            Integer trialScreeningLimit,
            boolean ssoEnforced,
            @Email String initialAdminEmail,
            String corporateDomain
    ) {}

    public record UpdateTenantStatusRequest(
            TenantStatus status,
            PricingTier pricingTier,
            Boolean ssoEnforced,
            String reason
    ) {}

    public record ConfigureOidcRequest(
            @NotBlank String registrationId,
            @NotBlank String displayName,
            @NotBlank String issuerUri,
            @NotBlank String clientId,
            @NotBlank String clientSecret,
            String groupClaimName,
            Map<String, TenantRole> groupRoleMap,
            boolean enabled,
            Boolean enforceSso
    ) {}

    public record AddDomainRequest(
            @NotBlank String domain,
            boolean verified
    ) {}

    public record OidcProviderSummary(
            UUID providerId,
            UUID merchantId,
            String registrationId,
            String displayName,
            String issuerUri,
            String clientId,
            String groupClaimName,
            Map<String, TenantRole> groupRoleMap,
            boolean enabled
    ) {
        static OidcProviderSummary fromConfig(OidcProviderConfig cfg) {
            return new OidcProviderSummary(
                    cfg.providerId(),
                    cfg.merchantId(),
                    cfg.registrationId(),
                    cfg.displayName(),
                    cfg.issuerUri(),
                    cfg.clientId(),
                    cfg.groupClaimName(),
                    cfg.groupRoleMap(),
                    cfg.enabled()
            );
        }
    }

    public record TenantDetailResponse(
            MerchantTenant tenant,
            MerchantPolicyConfig policy,
            List<OidcProviderSummary> oidcProviders,
            List<VerifiedDomainRecord> verifiedDomains
    ) {}
}
