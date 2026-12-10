package com.sanctions.api.merchant;

import com.sanctions.api.auth.SessionTokenService;
import com.sanctions.api.auth.TenantContextHolder;
import com.sanctions.domain.billing.PricingTier;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.compliance.WhitelistEntry;
import com.sanctions.domain.identity.AuthenticatedPrincipal;
import com.sanctions.domain.identity.MerchantTenant;
import com.sanctions.domain.identity.TenantStatus;
import com.sanctions.persistence.tenant.BillingMeterRepository;
import com.sanctions.persistence.tenant.BillingMeterRepository.BillingSubscriptionRecord;
import com.sanctions.persistence.tenant.IdentityOidcRepository;
import com.sanctions.persistence.tenant.IdentityOidcRepository.ApiKeyRecord;
import com.sanctions.persistence.tenant.MerchantPolicyRepository;
import com.sanctions.persistence.tenant.MerchantTenantRepository;
import com.sanctions.persistence.version.WhitelistRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Merchant-scoped compliance policy settings, whitelist management, metered billing summary,
 * and scoped M2M API key administration.
 */
@RestController
@RequestMapping("/api/v1")
public class MerchantSettingsController {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final MerchantPolicyRepository policyRepository;
    private final WhitelistRepository whitelistRepository;
    private final BillingMeterRepository billingRepository;
    private final MerchantTenantRepository tenantRepository;
    private final IdentityOidcRepository identityRepository;
    private final TenantContextHolder tenantContextHolder;

    public MerchantSettingsController(MerchantPolicyRepository policyRepository,
                                      WhitelistRepository whitelistRepository,
                                      BillingMeterRepository billingRepository,
                                      MerchantTenantRepository tenantRepository,
                                      IdentityOidcRepository identityRepository,
                                      TenantContextHolder tenantContextHolder) {
        this.policyRepository = policyRepository;
        this.whitelistRepository = whitelistRepository;
        this.billingRepository = billingRepository;
        this.tenantRepository = tenantRepository;
        this.identityRepository = identityRepository;
        this.tenantContextHolder = tenantContextHolder;
    }

    @GetMapping("/policies")
    @Transactional(readOnly = true)
    public MerchantPolicyConfig getPolicies() {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();
        return policyRepository.findOrDefault(merchantId);
    }

    @PutMapping("/policies")
    @Transactional
    public MerchantPolicyConfig updatePolicies(@Valid @RequestBody UpdatePolicyRequest request) {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();

        MerchantTenant tenant = tenantRepository.findById(merchantId).orElse(null);
        boolean autoClearAllowed = request.autoClearEnabled();
        if (tenant != null && tenant.status() == TenantStatus.TRIAL_ACTIVE && autoClearAllowed) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Opt-in Auto-Clear requires an active paid subscription and cannot be enabled during trial."
            );
        }

        MerchantPolicyConfig updated = new MerchantPolicyConfig(
                merchantId,
                request.matchThreshold(),
                autoClearAllowed,
                request.shadowModeEnabled(),
                request.rfiEnabled(),
                request.maxRfiAttempts(),
                request.mandatoryEscalationOrderValueUsd(),
                request.autoClearMaxOrderValueUsd(),
                request.pepScreeningEnabled()
        );
        return policyRepository.upsert(updated);
    }

    @GetMapping("/whitelist")
    @Transactional(readOnly = true)
    public List<WhitelistEntry> listWhitelist(@RequestParam(defaultValue = "200") int limit) {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();
        return whitelistRepository.findAllByMerchant(merchantId, Math.min(Math.max(1, limit), 500));
    }

    @DeleteMapping("/whitelist/{whitelistId}")
    @Transactional
    public RevokeResponse revokeWhitelistEntry(@PathVariable("whitelistId") UUID whitelistId,
                                               @RequestParam(defaultValue = "MANUAL_REVOCATION") String reason) {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();
        boolean revoked = whitelistRepository.invalidateById(merchantId, whitelistId, reason);
        if (!revoked) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Active whitelist entry not found.");
        }
        return new RevokeResponse(whitelistId, true, reason);
    }

    @GetMapping("/billing/summary")
    @Transactional(readOnly = true)
    public BillingSummaryResponse getBillingSummary() {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();

        MerchantTenant tenant = tenantRepository.findById(merchantId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Merchant tenant not found."));
        BillingSubscriptionRecord subscription = billingRepository.findActiveSubscription(merchantId).orElse(null);

        Instant now = Instant.now();
        Instant periodStart = subscription != null && subscription.currentPeriodStart() != null
                ? subscription.currentPeriodStart()
                : now.minus(30, ChronoUnit.DAYS);
        Instant periodEnd = subscription != null && subscription.currentPeriodEnd() != null
                ? subscription.currentPeriodEnd()
                : now.plus(30, ChronoUnit.DAYS);

        long usedScreenings = billingRepository.countUsageInPeriod(merchantId, periodStart, periodEnd);
        PricingTier tier = subscription != null ? subscription.pricingTier() : tenant.pricingTier();
        int included = tenant.status() == TenantStatus.TRIAL_ACTIVE
                ? tenant.trialScreeningLimit()
                : (subscription != null ? subscription.includedScreenings() : tier.includedScreenings());
        long overageCount = Math.max(0L, usedScreenings - included);
        BigDecimal overageRate = subscription != null && subscription.overageUnitPriceUsd() != null
                ? subscription.overageUnitPriceUsd()
                : tier.overagePerScreeningUsd();
        BigDecimal estimatedOverageUsd = overageRate.multiply(BigDecimal.valueOf(overageCount));

        return new BillingSummaryResponse(
                merchantId,
                tenant.status(),
                tier,
                tier.monthlyBaseUsd(),
                included,
                usedScreenings,
                overageCount,
                overageRate,
                estimatedOverageUsd,
                periodStart,
                periodEnd,
                tenant.trialEndsAt()
        );
    }

    @GetMapping("/api-keys")
    @Transactional(readOnly = true)
    public List<ApiKeySummary> listApiKeys() {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();
        return identityRepository.findApiKeysByMerchant(merchantId).stream()
                .map(ApiKeySummary::fromRecord)
                .toList();
    }

    @PostMapping("/api-keys")
    @Transactional
    public CreatedApiKeyResponse createApiKey(@Valid @RequestBody CreateApiKeyRequest request) {
        AuthenticatedPrincipal principal = TenantContextHolder.requirePrincipal();
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();

        byte[] randomBytes = new byte[24];
        SECURE_RANDOM.nextBytes(randomBytes);
        String suffix = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String prefix = "sk_live_" + suffix.substring(0, 8);
        String plaintextKey = prefix + "_" + suffix.substring(8);
        String keySha256 = SessionTokenService.sha256Hex(plaintextKey);

        Set<String> scopes = (request.scopes() == null || request.scopes().isEmpty())
                ? Set.of("screening:write", "cases:read")
                : Set.copyOf(request.scopes());
        Instant expiresAt = request.expiresInDays() != null && request.expiresInDays() > 0
                ? Instant.now().plus(request.expiresInDays(), ChronoUnit.DAYS)
                : null;

        ApiKeyRecord created = identityRepository.createApiKey(
                merchantId,
                request.name().trim(),
                prefix,
                keySha256,
                scopes,
                principal.userId(),
                expiresAt
        );
        return new CreatedApiKeyResponse(ApiKeySummary.fromRecord(created), plaintextKey);
    }

    @DeleteMapping("/api-keys/{apiKeyId}")
    @Transactional
    public RevokeResponse revokeApiKey(@PathVariable("apiKeyId") UUID apiKeyId) {
        UUID merchantId = TenantContextHolder.requireTenantId();
        tenantContextHolder.bindCurrentRlsContext();
        boolean revoked = identityRepository.revokeApiKey(merchantId, apiKeyId);
        if (!revoked) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Active API key not found.");
        }
        return new RevokeResponse(apiKeyId, true, "REVOKED");
    }

    public record UpdatePolicyRequest(
            @DecimalMin("0.50") @DecimalMax("0.99") double matchThreshold,
            boolean autoClearEnabled,
            boolean shadowModeEnabled,
            boolean rfiEnabled,
            @Min(0) @Max(5) int maxRfiAttempts,
            BigDecimal mandatoryEscalationOrderValueUsd,
            BigDecimal autoClearMaxOrderValueUsd,
            boolean pepScreeningEnabled
    ) {}

    public record BillingSummaryResponse(
            UUID merchantId,
            TenantStatus tenantStatus,
            PricingTier pricingTier,
            BigDecimal monthlyBaseUsd,
            int includedScreenings,
            long usedScreenings,
            long overageScreenings,
            BigDecimal overageRateUsd,
            BigDecimal estimatedOverageUsd,
            Instant periodStart,
            Instant periodEnd,
            Instant trialEndsAt
    ) {}

    public record CreateApiKeyRequest(
            @NotBlank String name,
            Set<String> scopes,
            Integer expiresInDays
    ) {}

    public record ApiKeySummary(
            UUID apiKeyId,
            String name,
            String keyPrefix,
            Set<String> scopes,
            Instant createdAt,
            Instant lastUsedAt,
            Instant expiresAt,
            Instant revokedAt
    ) {
        static ApiKeySummary fromRecord(ApiKeyRecord rec) {
            return new ApiKeySummary(
                    rec.apiKeyId(),
                    rec.name(),
                    rec.keyPrefix(),
                    rec.scopes(),
                    rec.createdAt(),
                    rec.lastUsedAt(),
                    rec.expiresAt(),
                    rec.revokedAt()
            );
        }
    }

    public record CreatedApiKeyResponse(ApiKeySummary key, String plaintextKey) {}

    public record RevokeResponse(UUID id, boolean revoked, String reason) {}
}
