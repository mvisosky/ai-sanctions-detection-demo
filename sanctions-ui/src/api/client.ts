import { detectRuntimeShell, getShopifySessionToken } from '@/shell/runtimeContext';
import type {
  AdminOpsOverview,
  AdminTenantRecord,
  ApiKeySummary,
  BillingSummary,
  CaseDispositionRecord,
  ComplianceCase,
  ConnectorCardInfo,
  DispositionDecision,
  DocumentScreeningResult,
  DomainDiscoveryResponse,
  ManualScreeningPayload,
  ManualScreeningResult,
  MerchantPolicyConfig,
  PricingTier,
  SelfSignupRequest,
  SelfSignupResponse,
  TenantOidcConfig,
  TenantRole,
  TenantStatus,
  WhitelistEntry,
} from '@/types/compliance';
import {
  DEMO_ADMIN_OPS,
  DEMO_ADMIN_TENANTS,
  DEMO_API_KEYS,
  DEMO_BILLING,
  DEMO_CASES,
  DEMO_CONNECTORS,
  DEMO_CORPORATE_SSO_DOMAINS,
  DEMO_DATASET_VERSION,
  DEMO_POLICY,
  DEMO_TENANT_OIDC,
  DEMO_WHITELIST,
} from './mockData';

class SanctionsApiClient {
  public demoFallbackActive = false;

  // Mutable in-memory demo state for interactive offline usage
  private demoCases: ComplianceCase[] = structuredClone(DEMO_CASES);
  private demoPolicy: MerchantPolicyConfig = structuredClone(DEMO_POLICY);
  private demoWhitelist: WhitelistEntry[] = structuredClone(DEMO_WHITELIST);
  private demoApiKeys: ApiKeySummary[] = structuredClone(DEMO_API_KEYS);
  private demoAdminOps: AdminOpsOverview = structuredClone(DEMO_ADMIN_OPS);
  private demoTenants: AdminTenantRecord[] = structuredClone(DEMO_ADMIN_TENANTS);
  private demoTenantOidc: Record<string, TenantOidcConfig> = structuredClone(DEMO_TENANT_OIDC);

  private async buildHeaders(extra?: Record<string, string>): Promise<HeadersInit> {
    const headers: Record<string, string> = {
      Accept: 'application/json',
      ...extra,
    };

    const shell = detectRuntimeShell();
    if (shell.isEmbeddedShopify) {
      const idToken = await getShopifySessionToken();
      if (idToken) {
        headers.Authorization = `Bearer ${idToken}`;
      }
      if (shell.shopifyShop) {
        headers['X-Shopify-Shop-Domain'] = shell.shopifyShop;
      }
    }

    return headers;
  }

  private async requestWithFallback<T>(
    path: string,
    init: RequestInit,
    fallback: () => T
  ): Promise<T> {
    try {
      const isFormData = typeof FormData !== 'undefined' && init.body instanceof FormData;
      const headers = await this.buildHeaders(
        isFormData ? undefined : { 'Content-Type': 'application/json' }
      );
      const response = await fetch(path, {
        ...init,
        credentials: 'include', // BFF session cookie in standalone / platform admin modes
        headers: {
          ...headers,
          ...(init.headers as Record<string, string> | undefined),
        },
      });
      if (!response.ok) {
        throw new Error(`HTTP ${response.status}`);
      }
      this.demoFallbackActive = false;
      return (await response.json()) as T;
    } catch {
      this.demoFallbackActive = true;
      return fallback();
    }
  }

  // --- Auth & Self-Signup ---

  async discoverHomeRealm(email: string): Promise<DomainDiscoveryResponse> {
    return this.requestWithFallback<DomainDiscoveryResponse>(
      '/api/v1/auth/discover',
      { method: 'POST', body: JSON.stringify({ email }) },
      () => {
        const normalized = email.trim().toLowerCase();
        const domain = normalized.includes('@') ? normalized.split('@')[1] : '';
        const corp = DEMO_CORPORATE_SSO_DOMAINS[domain];
        if (corp) {
          return {
            email: normalized,
            domain,
            ssoRequired: true,
            ssoEnforced: corp.ssoEnforced,
            tenantId: corp.tenantId,
            tenantName: corp.tenantName,
            providerDisplayName: corp.providerDisplayName,
            authorizationUrl: corp.authorizationUrl,
            allowedMethods: ['OIDC_SSO'],
          };
        }
        return {
          email: normalized,
          domain,
          ssoRequired: false,
          ssoEnforced: false,
          allowedMethods: ['MAGIC_LINK', 'PASSKEY', 'GOOGLE_OIDC', 'MICROSOFT_OIDC'],
        };
      }
    );
  }

  async requestMagicLink(email: string): Promise<{ sent: boolean; message: string }> {
    return this.requestWithFallback(
      '/api/v1/auth/magic-link/request',
      { method: 'POST', body: JSON.stringify({ email }) },
      () => ({
        sent: true,
        message: `One-time sign-in link sent to ${email} (expires in 15 minutes).`,
      })
    );
  }

  async selfSignup(payload: SelfSignupRequest): Promise<SelfSignupResponse> {
    return this.requestWithFallback<SelfSignupResponse>(
      '/api/v1/auth/signup',
      { method: 'POST', body: JSON.stringify(payload) },
      () => {
        const normalizedEmail = payload.workEmail.trim().toLowerCase();
        const domain = normalizedEmail.includes('@') ? normalizedEmail.split('@')[1] : '';
        const corp = DEMO_CORPORATE_SSO_DOMAINS[domain];

        // Corporate domain-collision guard: never create a shadow tenant for sso_enforced orgs
        if (corp && corp.ssoEnforced) {
          return {
            status: 'CORPORATE_SSO_REQUIRED',
            existingTenantName: corp.tenantName,
            ssoProviderName: corp.providerDisplayName,
            ssoAuthorizationUrl: corp.authorizationUrl,
            message: `Your corporate domain (${domain}) is already managed by ${corp.tenantName} with SSO enforced. Sign in with Corporate SSO instead of creating a separate workspace.`,
          };
        }

        const newMerchantId = `tenant-${Date.now().toString(36)}`;
        this.demoTenants.unshift({
          merchantId: newMerchantId,
          name: payload.organizationName.trim(),
          slug: payload.organizationName.trim().toLowerCase().replace(/[^a-z0-9]+/g, '-'),
          onboardingSource: 'SELF_SIGNUP',
          status: 'TRIAL_ACTIVE',
          pricingTier: 'SHOPIFY_STARTER',
          trialScreeningLimit: 50,
          usedScreenings: 0,
          trialEndsAt: new Date(Date.now() + 7 * 86400_000).toISOString(),
          ssoEnforced: false,
          verifiedDomains: [],
          createdAt: new Date().toISOString(),
        });

        return {
          status: 'CREATED',
          merchantId: newMerchantId,
          organizationName: payload.organizationName.trim(),
          trialScreeningLimit: 50,
          trialDays: 7,
          sessionToken: `demo-session-${newMerchantId}`,
          message: 'Workspace provisioned in Suggest-Only safe mode with 7-day trial (50 screenings).',
        };
      }
    );
  }

  // --- Merchant Compliance Cases ---

  async listCases(): Promise<ComplianceCase[]> {
    return this.requestWithFallback<ComplianceCase[]>(
      '/api/v1/cases',
      { method: 'GET' },
      () => structuredClone(this.demoCases)
    );
  }

  async getCaseById(caseId: string): Promise<ComplianceCase | null> {
    return this.requestWithFallback<ComplianceCase | null>(
      `/api/v1/cases/${encodeURIComponent(caseId)}`,
      { method: 'GET' },
      () => {
        const found = this.demoCases.find((c) => c.caseId === caseId);
        return found ? structuredClone(found) : null;
      }
    );
  }

  async submitDisposition(
    caseId: string,
    payload: { decision: DispositionDecision; rationale: string; actorEmail: string }
  ): Promise<{ updatedCase: ComplianceCase; disposition: CaseDispositionRecord }> {
    const trimmed = payload.rationale.trim();
    if (trimmed.length < 10) {
      throw new Error('Audit rationale must be at least 10 characters.');
    }

    return this.requestWithFallback(
      `/api/v1/cases/${encodeURIComponent(caseId)}/disposition`,
      { method: 'POST', body: JSON.stringify(payload) },
      () => {
        const target = this.demoCases.find((c) => c.caseId === caseId);
        if (!target) {
          throw new Error(`Case ${caseId} not found`);
        }

        const aiRec = target.triageRun.dispositionMemo.recommendedAction;
        const overrodeAi =
          (aiRec === 'RECOMMEND_CLEAR' && (payload.decision === 'CONFIRM_BLOCK' || payload.decision === 'ESCALATE_L2')) ||
          (aiRec === 'ESCALATE_L2' && (payload.decision === 'RELEASE_FALSE_POSITIVE' || payload.decision === 'RELEASE_WHITELIST'));

        const disposition: CaseDispositionRecord = {
          dispositionId: `disp-${Date.now().toString(36)}`,
          actorType: 'HUMAN_ANALYST',
          actorId: payload.actorEmail,
          decision: payload.decision,
          rationale: trimmed,
          overrodeAiRecommendation: overrodeAi,
          createdAt: new Date().toISOString(),
        };

        target.dispositions.push(disposition);
        if (payload.decision === 'ESCALATE_L2') {
          target.triageState = 'ESCALATED_L2';
          target.status = 'OPEN';
        } else if (payload.decision === 'RELEASE_WHITELIST') {
          target.triageState = 'WHITELIST_CLEARED';
          target.status = 'RESOLVED';
          this.demoWhitelist.unshift({
            whitelistId: `wl-${Date.now().toString(36)}`,
            merchantId: this.demoPolicy.merchantId,
            partyName: target.buyer.fullName,
            partyCountry: target.buyer.countryCode,
            partyFingerprintHash: `sha256:${target.caseId.toLowerCase()}...f91a`,
            matchedCanonicalId: target.sanctionedEntity.canonicalId,
            matchedEntityCaption: target.sanctionedEntity.caption,
            datasetVersionId: target.datasetVersionId,
            approvedBy: payload.actorEmail,
            rationale: trimmed,
            createdAt: new Date().toISOString(),
          });
        } else {
          target.status = 'RESOLVED';
        }

        return {
          updatedCase: structuredClone(target),
          disposition,
        };
      }
    );
  }

  // --- Manual & Document Screening ---

  async runManualScreen(payload: ManualScreeningPayload): Promise<ManualScreeningResult> {
    return this.requestWithFallback<ManualScreeningResult>(
      '/api/v1/screen',
      { method: 'POST', body: JSON.stringify(payload) },
      () => {
        const upperCountry = payload.countryCode.trim().toUpperCase();
        const lowerCity = (payload.city || '').toLowerCase();
        const lowerName = payload.partyName.toLowerCase();

        // Stage 0 territory block check
        const sanctionedTerritories = ['IR', 'KP', 'CU'];
        const crimeaKeywords = ['crimea', 'sevastopol', 'donetsk', 'luhansk', 'simferopol'];
        const isCrimea = crimeaKeywords.some((k) => lowerCity.includes(k) || lowerName.includes(k));
        if (sanctionedTerritories.includes(upperCountry) || isCrimea) {
          return {
            screeningEventId: `evt-man-${Date.now().toString(36)}`,
            status: 'BLOCKED_TERRITORY',
            durationMs: 4,
            datasetVersionId: DEMO_DATASET_VERSION,
            transshipmentRisk: 'HIGH',
            territoryBlocked: isCrimea ? 'Crimea / Donetsk / Luhansk Embargoed Region' : `Comprehensively Sanctioned Territory (${upperCountry})`,
            topMatches: [],
          };
        }

        // IMO checksum validation if vessel IMO supplied
        let imoValid: boolean | undefined;
        if (payload.vesselImo && payload.vesselImo.trim()) {
          const digits = payload.vesselImo.replace(/\D/g, '');
          if (digits.length === 7) {
            const sum =
              Number(digits[0]) * 7 +
              Number(digits[1]) * 6 +
              Number(digits[2]) * 5 +
              Number(digits[3]) * 4 +
              Number(digits[4]) * 3 +
              Number(digits[5]) * 2;
            imoValid = sum % 10 === Number(digits[6]);
          } else {
            imoValid = false;
          }
        }

        const isHub = ['AE', 'TR', 'KZ', 'HK', 'AM', 'KG'].includes(upperCountry);
        const matchesKnown =
          lowerName.includes('sokolov') ||
          lowerName.includes('al-noor') ||
          lowerName.includes('horizon') ||
          lowerName.includes('demir') ||
          (payload.vesselImo || '').includes('9321483');

        if (matchesKnown) {
          return {
            screeningEventId: `evt-man-${Date.now().toString(36)}`,
            status: 'HELD',
            durationMs: 36,
            datasetVersionId: DEMO_DATASET_VERSION,
            transshipmentRisk: isHub ? 'HIGH' : 'MEDIUM',
            imoChecksumValid: imoValid,
            fiftyPercentAggregateOwnershipPct: lowerName.includes('horizon') ? 60 : undefined,
            topMatches: [
              {
                canonicalId: lowerName.includes('horizon') ? 'NK-2d9e41b0' : 'NK-8f3c91a4',
                caption: lowerName.includes('horizon') ? 'Al-Noor Horizon General Trading LLC' : 'Viktor Petrovich SOKOLOV',
                programTier: lowerName.includes('horizon') ? 'TIER_1_STRICT' : 'TIER_2_STANDARD',
                finalScore: (payload.vesselImo || '').includes('9321483') ? 1.0 : 0.94,
                matchedAlias: payload.partyName,
                datasets: ['us_ofac_sdn', 'eu_fsf'],
              },
            ],
          };
        }

        return {
          screeningEventId: `evt-man-${Date.now().toString(36)}`,
          status: 'CLEAR',
          durationMs: 28,
          datasetVersionId: DEMO_DATASET_VERSION,
          transshipmentRisk: isHub ? 'MEDIUM' : 'LOW',
          imoChecksumValid: imoValid,
          topMatches: [],
        };
      }
    );
  }

  async screenTradeDocument(file: File): Promise<DocumentScreeningResult> {
    const formData = new FormData();
    formData.append('file', file);

    return this.requestWithFallback<DocumentScreeningResult>(
      '/api/v1/screen/document',
      { method: 'POST', body: formData },
      () => ({
        fileName: file.name,
        documentType: file.name.toLowerCase().includes('bol') ? 'BILL_OF_LADING' : 'COMMERCIAL_INVOICE',
        pageCount: 2,
        extractedParties: [
          {
            role: 'SHIPPER',
            name: 'Nordic Precision Exports GmbH',
            countryCode: 'DE',
            pageNumber: 1,
            excerpt: 'SHIPPER / EXPORTER: Nordic Precision Exports GmbH, Hamburg, DE',
            screeningStatus: 'CLEAR',
            score: 0.12,
          },
          {
            role: 'CONSIGNEE',
            name: 'Al-Noor Horizon Trading FZE',
            countryCode: 'AE',
            pageNumber: 1,
            excerpt: 'CONSIGNEE: Al-Noor Horizon Trading FZE, JAFZA South Plot S204, Dubai, UAE',
            screeningStatus: 'HIT',
            score: 0.97,
            matchedEntity: 'Al-Noor Horizon General Trading LLC (OFAC NPWMD / SDGT)',
          },
          {
            role: 'NOTIFY_PARTY',
            name: 'Caspian Logistics Brokerage LLC',
            countryCode: 'KZ',
            pageNumber: 1,
            excerpt: 'NOTIFY PARTY: Caspian Logistics Brokerage LLC, Almaty, Kazakhstan',
            screeningStatus: 'CLEAR',
            score: 0.34,
          },
          {
            role: 'VESSEL',
            name: 'M/V BALTIC STAR',
            countryCode: 'PA',
            vesselImo: 'IMO 9321483',
            pageNumber: 2,
            excerpt: 'OCEAN VESSEL / VOYAGE: M/V BALTIC STAR — IMO 9321483 — PORT OF DISCHARGE: JEBEL ALI',
            screeningStatus: 'HIT',
            score: 1.0,
            matchedEntity: 'M/V BALTIC STAR (Hard IMO 9321483 Match — OFAC SDN)',
          },
        ],
      })
    );
  }

  // --- Policies, Whitelist, Billing, Settings ---

  async getPolicy(): Promise<MerchantPolicyConfig> {
    return this.requestWithFallback('/api/v1/policies', { method: 'GET' }, () =>
      structuredClone(this.demoPolicy)
    );
  }

  async updatePolicy(policy: MerchantPolicyConfig): Promise<MerchantPolicyConfig> {
    return this.requestWithFallback(
      '/api/v1/policies',
      { method: 'PUT', body: JSON.stringify(policy) },
      () => {
        this.demoPolicy = structuredClone(policy);
        return structuredClone(this.demoPolicy);
      }
    );
  }

  async getWhitelist(): Promise<WhitelistEntry[]> {
    return this.requestWithFallback('/api/v1/whitelist', { method: 'GET' }, () =>
      structuredClone(this.demoWhitelist)
    );
  }

  async deleteWhitelistEntry(whitelistId: string): Promise<void> {
    await this.requestWithFallback(
      `/api/v1/whitelist/${encodeURIComponent(whitelistId)}`,
      { method: 'DELETE' },
      () => {
        this.demoWhitelist = this.demoWhitelist.filter((w) => w.whitelistId !== whitelistId);
        return undefined;
      }
    );
  }

  async getBillingSummary(): Promise<BillingSummary> {
    return this.requestWithFallback('/api/v1/billing/summary', { method: 'GET' }, () =>
      structuredClone(DEMO_BILLING)
    );
  }

  async getConnectors(): Promise<ConnectorCardInfo[]> {
    return structuredClone(DEMO_CONNECTORS);
  }

  async listApiKeys(): Promise<ApiKeySummary[]> {
    return this.requestWithFallback('/api/v1/api-keys', { method: 'GET' }, () =>
      structuredClone(this.demoApiKeys)
    );
  }

  async createApiKey(name: string, scopes: string[]): Promise<ApiKeySummary> {
    return this.requestWithFallback(
      '/api/v1/api-keys',
      { method: 'POST', body: JSON.stringify({ name, scopes }) },
      () => {
        const rand = Math.random().toString(36).slice(2, 10);
        const created: ApiKeySummary = {
          keyId: `key-${Date.now().toString(36)}`,
          name,
          prefix: `sg_live_${rand.slice(0, 4)}`,
          scopes,
          createdAt: new Date().toISOString(),
          plaintextSecretOnce: `sg_live_${rand}_${Math.random().toString(36).slice(2, 14)}`,
        };
        this.demoApiKeys.unshift({ ...created, plaintextSecretOnce: undefined });
        return created;
      }
    );
  }

  exportAuditLog(format: 'csv' | 'json'): { filename: string; mimeType: string; content: string } {
    const timestamp = new Date().toISOString().slice(0, 10);
    if (format === 'json') {
      return {
        filename: `sanctions-audit-export-${timestamp}.json`,
        mimeType: 'application/json',
        content: JSON.stringify(
          {
            exportedAt: new Date().toISOString(),
            datasetVersionId: DEMO_DATASET_VERSION,
            recordCount: this.demoCases.length,
            cases: this.demoCases,
          },
          null,
          2
        ),
      };
    }

    const header = [
      'case_id',
      'order_reference',
      'buyer_name',
      'buyer_country',
      'matched_entity',
      'program_tier',
      'score',
      'triage_state',
      'dataset_version_id',
      'order_value_usd',
      'dispositions_count',
    ].join(',');
    const rows = this.demoCases.map((c) =>
      [
        c.caseId,
        c.orderReference,
        `"${c.buyer.fullName.replace(/"/g, '""')}"`,
        c.buyer.countryCode,
        `"${c.sanctionedEntity.caption.replace(/"/g, '""')}"`,
        c.programTier,
        c.scoring.finalScore.toFixed(2),
        c.triageState,
        c.datasetVersionId,
        c.orderValueUsd.toFixed(2),
        c.dispositions.length,
      ].join(',')
    );

    return {
      filename: `sanctions-audit-export-${timestamp}.csv`,
      mimeType: 'text/csv;charset=utf-8',
      content: [header, ...rows].join('\n'),
    };
  }

  // --- Platform Admin Console ---

  async getAdminOpsOverview(): Promise<AdminOpsOverview> {
    return this.requestWithFallback('/api/v1/admin/ops/overview', { method: 'GET' }, () =>
      structuredClone(this.demoAdminOps)
    );
  }

  async rollbackDatasetVersion(): Promise<AdminOpsOverview> {
    return this.requestWithFallback(
      '/api/v1/admin/ops/rollback',
      { method: 'POST' },
      () => {
        const current = this.demoAdminOps.liveDatasetVersionId;
        this.demoAdminOps.liveDatasetVersionId = this.demoAdminOps.previousDatasetVersionId;
        this.demoAdminOps.previousDatasetVersionId = current;
        this.demoAdminOps.lastSwapAt = new Date().toISOString();
        return structuredClone(this.demoAdminOps);
      }
    );
  }

  async listAdminTenants(): Promise<AdminTenantRecord[]> {
    return this.requestWithFallback('/api/v1/admin/tenants', { method: 'GET' }, () =>
      structuredClone(this.demoTenants)
    );
  }

  async createEnterpriseTenant(payload: {
    name: string;
    slug: string;
    pricingTier: PricingTier;
    adminEmail: string;
    primaryDomain: string;
    ssoEnforced: boolean;
  }): Promise<AdminTenantRecord> {
    return this.requestWithFallback(
      '/api/v1/admin/tenants',
      { method: 'POST', body: JSON.stringify(payload) },
      () => {
        const tenant: AdminTenantRecord = {
          merchantId: `ent-${Date.now().toString(36)}`,
          name: payload.name.trim(),
          slug: payload.slug.trim() || payload.name.trim().toLowerCase().replace(/[^a-z0-9]+/g, '-'),
          onboardingSource: 'ADMIN_PROVISIONED',
          status: 'ACTIVE',
          pricingTier: payload.pricingTier,
          trialScreeningLimit: 500,
          usedScreenings: 0,
          ssoEnforced: payload.ssoEnforced,
          verifiedDomains: payload.primaryDomain.trim() ? [payload.primaryDomain.trim().toLowerCase()] : [],
          createdAt: new Date().toISOString(),
        };
        this.demoTenants.unshift(tenant);
        return structuredClone(tenant);
      }
    );
  }

  async updateTenantStatus(merchantId: string, status: TenantStatus, trialScreeningLimit?: number): Promise<AdminTenantRecord> {
    return this.requestWithFallback(
      `/api/v1/admin/tenants/${encodeURIComponent(merchantId)}/status`,
      { method: 'PATCH', body: JSON.stringify({ status, trialScreeningLimit }) },
      () => {
        const t = this.demoTenants.find((x) => x.merchantId === merchantId);
        if (!t) throw new Error('Tenant not found');
        t.status = status;
        if (typeof trialScreeningLimit === 'number') {
          t.trialScreeningLimit = trialScreeningLimit;
        }
        return structuredClone(t);
      }
    );
  }

  async getTenantOidcConfig(merchantId: string): Promise<TenantOidcConfig> {
    return this.requestWithFallback(
      `/api/v1/admin/tenants/${encodeURIComponent(merchantId)}/oidc`,
      { method: 'GET' },
      () => {
        if (this.demoTenantOidc[merchantId]) {
          return structuredClone(this.demoTenantOidc[merchantId]);
        }
        const tenant = this.demoTenants.find((t) => t.merchantId === merchantId);
        return {
          merchantId,
          displayName: `${tenant?.name || 'Enterprise'} OIDC`,
          registrationId: `tenant-${tenant?.slug || 'custom'}-oidc`,
          issuerUri: '',
          clientId: '',
          clientSecretMasked: '',
          groupClaimName: 'groups',
          groupRoleMap: {
            'compliance-admins': 'TENANT_ADMIN',
            'sanctions-leads': 'COMPLIANCE_LEAD',
            'trade-analysts': 'ANALYST',
          },
          ssoEnforced: tenant?.ssoEnforced ?? false,
          enabled: false,
          verifiedDomains: (tenant?.verifiedDomains || []).map((d) => ({
            domain: d,
            verified: true,
            dnsTxtToken: `sanctionsguard-verify=${d.replace(/\W/g, '').slice(0, 8)}`,
            verifiedAt: new Date().toISOString(),
          })),
        };
      }
    );
  }

  async saveTenantOidcConfig(
    merchantId: string,
    payload: {
      displayName: string;
      issuerUri: string;
      clientId: string;
      clientSecret?: string;
      groupClaimName: string;
      groupRoleMap: Record<string, TenantRole>;
      ssoEnforced: boolean;
      enabled: boolean;
    }
  ): Promise<TenantOidcConfig> {
    return this.requestWithFallback(
      `/api/v1/admin/tenants/${encodeURIComponent(merchantId)}/oidc`,
      { method: 'PUT', body: JSON.stringify(payload) },
      () => {
        const existing = this.demoTenantOidc[merchantId];
        const saved: TenantOidcConfig = {
          merchantId,
          displayName: payload.displayName,
          registrationId: existing?.registrationId || `tenant-${merchantId.slice(0, 8)}-oidc`,
          issuerUri: payload.issuerUri,
          clientId: payload.clientId,
          clientSecretMasked: payload.clientSecret ? `••••••••••••••••${payload.clientSecret.slice(-4)}` : existing?.clientSecretMasked || '••••••••••••••••',
          groupClaimName: payload.groupClaimName,
          groupRoleMap: payload.groupRoleMap,
          ssoEnforced: payload.ssoEnforced,
          enabled: payload.enabled,
          verifiedDomains: existing?.verifiedDomains || [],
        };
        this.demoTenantOidc[merchantId] = saved;
        const tenant = this.demoTenants.find((t) => t.merchantId === merchantId);
        if (tenant) {
          tenant.ssoEnforced = payload.ssoEnforced;
        }
        return structuredClone(saved);
      }
    );
  }

  async addVerifiedDomain(merchantId: string, domain: string): Promise<TenantOidcConfig> {
    const clean = domain.trim().toLowerCase();
    return this.requestWithFallback(
      `/api/v1/admin/tenants/${encodeURIComponent(merchantId)}/domains`,
      { method: 'POST', body: JSON.stringify({ domain: clean }) },
      () => {
        const current =
          this.demoTenantOidc[merchantId] ||
          ({
            merchantId,
            displayName: 'Corporate OIDC',
            registrationId: `tenant-${merchantId.slice(0, 8)}-oidc`,
            issuerUri: '',
            clientId: '',
            clientSecretMasked: '',
            groupClaimName: 'groups',
            groupRoleMap: { 'compliance-admins': 'TENANT_ADMIN' },
            ssoEnforced: false,
            enabled: false,
            verifiedDomains: [],
          } as TenantOidcConfig);
        if (!current.verifiedDomains.some((d) => d.domain === clean)) {
          current.verifiedDomains.push({
            domain: clean,
            verified: true,
            dnsTxtToken: `sanctionsguard-verify=${Math.random().toString(36).slice(2, 12)}`,
            verifiedAt: new Date().toISOString(),
          });
        }
        this.demoTenantOidc[merchantId] = current;
        const tenant = this.demoTenants.find((t) => t.merchantId === merchantId);
        if (tenant && !tenant.verifiedDomains.includes(clean)) {
          tenant.verifiedDomains.push(clean);
        }
        return structuredClone(current);
      }
    );
  }
}

export const apiClient = new SanctionsApiClient();
