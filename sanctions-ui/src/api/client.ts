import { ref } from 'vue';
import { detectRuntimeShell, getShopifySessionToken } from '@/shell/runtimeContext';
import type {
  AdminOpsOverview,
  AdminTenantRecord,
  ApiKeySummary,
  BillingSummary,
  CaseDispositionRecord,
  ComplianceCase,
  ConnectorCardInfo,
  ConnectorType,
  DispositionDecision,
  DocumentScreeningResult,
  DomainDiscoveryResponse,
  ManualScreeningPayload,
  ManualScreeningResult,
  MerchantPolicyConfig,
  NameMatchChannel,
  PricingTier,
  ProgramTier,
  SelfSignupRequest,
  SelfSignupResponse,
  TenantOidcConfig,
  TenantRole,
  TenantStatus,
  TransshipmentRisk,
  TriageState,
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

export interface BackendPrincipal {
  userId: string;
  email: string;
  tenantId?: string;
  tenantRoles?: string[];
  platformRoles?: string[];
  authMethod?: string;
}

function safeJsonParse<T>(raw: unknown, fallback: T): T {
  if (typeof raw !== 'string' || !raw.trim()) {
    return fallback;
  }
  try {
    return JSON.parse(raw) as T;
  } catch {
    return fallback;
  }
}

function normalizeEntityType(raw: unknown): 'PERSON' | 'ORGANIZATION' | 'VESSEL' {
  const val = String(raw || '').toUpperCase();
  if (val === 'VESSEL') return 'VESSEL';
  if (val === 'PERSON') return 'PERSON';
  return 'ORGANIZATION';
}

function normalizeProgramTier(raw: unknown): ProgramTier {
  const val = String(raw || '').toUpperCase();
  if (val === 'TIER_1_STRICT' || val === 'TIER_2_STANDARD' || val === 'PEP_WATCHLIST') {
    return val;
  }
  return 'TIER_2_STANDARD';
}

function normalizeNameMatchChannel(raw: unknown): NameMatchChannel {
  const val = String(raw || '').toUpperCase();
  const valid: NameMatchChannel[] = [
    'EXACT',
    'TRANSLITERATION',
    'NICKNAME',
    'SEMANTIC',
    'PHONETIC',
    'FUZZY',
    'INITIAL',
  ];
  return (valid as string[]).includes(val) ? (val as NameMatchChannel) : 'FUZZY';
}

/** Turns Stage 2 name evidence into short phrases; exact word matches are left out as self-evident. */
export function describeNameEvidence(raw: unknown): string[] {
  if (!Array.isArray(raw)) {
    return [];
  }
  return raw
    .filter((ev: any) => ev && normalizeNameMatchChannel(ev.channel) !== 'EXACT')
    .map((ev: any) => {
      const detail = String(ev.detail ?? '').trim();
      const reason = detail || normalizeNameMatchChannel(ev.channel).toLowerCase();
      return `${String(ev.queryToken ?? '')} ≈ ${String(ev.candidateToken ?? '')} (${reason})`;
    });
}

function normalizeTransshipmentRisk(raw: unknown): TransshipmentRisk {
  const val = String(raw || '').toUpperCase();
  if (val === 'HIGH' || val === 'MEDIUM' || val === 'LOW') {
    return val;
  }
  return 'LOW';
}

function normalizeTriageState(raw: unknown): TriageState {
  const val = String(raw || '').toUpperCase();
  const valid: TriageState[] = [
    'ALERT_INGESTED',
    'DETERMINISTIC_PRECHECK',
    'PARALLEL_ENRICHMENT',
    'EVIDENCE_SYNTHESIS',
    'CITATION_VERIFIER',
    'POLICY_GATE',
    'ESCALATED_L2',
    'AWAITING_RFI',
    'AUTO_CLEARED',
    'HUMAN_REVIEW_FAST_TRACK',
    'WHITELIST_CLEARED',
  ];
  if (valid.includes(val as TriageState)) {
    return val as TriageState;
  }
  return 'ALERT_INGESTED';
}

function isResolvedQueueStatus(raw: unknown, resolvedAt?: unknown): boolean {
  if (resolvedAt) return true;
  const val = String(raw || '').toUpperCase();
  return val === 'RESOLVED' || val === 'BLOCKED' || val === 'WHITELIST_CLEARED' || val === 'AUTO_CLEARED';
}

function mapAlertWorkQueueItemToCase(item: Record<string, any>): ComplianceCase {
  const summary = safeJsonParse<Record<string, any>>(item.summaryJson, {});
  const triageState = normalizeTriageState(item.status);
  const score = Number(item.matchScore ?? 0);
  const canonicalId = String(item.matchedCanonicalId || (summary.sanctionedTerritoryHit ? 'TERRITORY-BLOCK' : 'UNSPECIFIED'));

  return {
    caseId: String(item.alertId || item.screeningEventId || ''),
    screeningEventId: String(item.screeningEventId || ''),
    orderReference: String(item.externalOrderId || item.alertId || 'MANUAL'),
    connectorType: (summary.connectorType as ConnectorType) || 'DIRECT_API',
    createdAt: String(item.createdAt || new Date().toISOString()),
    orderValueUsd: Number(summary.orderValueUsd ?? 0),
    currency: 'USD',
    status: isResolvedQueueStatus(item.status, item.resolvedAt) ? 'RESOLVED' : 'OPEN',
    triageState,
    shadowMode: Boolean(summary.shadowMode ?? true),
    programTier: normalizeProgramTier(summary.programTier),
    transshipmentRisk: normalizeTransshipmentRisk(summary.transshipmentRisk),
    transshipmentHubCountry: summary.buyerCountry || undefined,
    fulfillmentHoldId: item.fulfillmentHoldId || undefined,
    datasetVersionId: String(summary.datasetVersionId || 'live'),
    buyer: {
      fullName: String(summary.buyerName || item.externalOrderId || 'Unknown Counterparty'),
      entityType: normalizeEntityType(summary.buyerEntityType),
      email: '',
      countryCode: String(summary.buyerCountry || 'N/A'),
      city: String(summary.buyerCity || ''),
      address: [summary.buyerCity, summary.buyerCountry].filter(Boolean).join(', ') || 'Not supplied',
    },
    sanctionedEntity: {
      canonicalId,
      caption: String(summary.matchedCaption || canonicalId),
      entityType: normalizeEntityType(summary.buyerEntityType),
      datasets: Array.isArray(summary.sanctionPrograms) ? summary.sanctionPrograms : [],
      programIds: Array.isArray(summary.sanctionPrograms) ? summary.sanctionPrograms : [],
      countries: Array.isArray(summary.entityCountries) ? summary.entityCountries : [],
      birthDates: [],
      idNumbers: [],
      strongNames: summary.matchedCaption ? [String(summary.matchedCaption)] : [],
      remarks: summary.sanctionedTerritoryReason
        ? String(summary.sanctionedTerritoryReason)
        : 'Matched via live OpenSanctions two-stage screening.',
    },
    scoring: {
      finalScore: score,
      nameSimilarity: score,
      jaroWinkler: score,
      tokenSetRatio: score,
      phoneticOverlap: 0,
      hardIdMatch: score >= 1.0,
      corroboratedWeakAlias: false,
      matchedAlias: String(summary.matchedCaption || canonicalId),
      adjustments: [],
      nameEvidence: [],
    },
    triageRun: {
      runId: String(item.latestTriageRunId || 'pending'),
      modelProvider: 'Google Gemini',
      modelVersion: 'gemini-4-hydrogen',
      systemPromptSha256: '—',
      citationVerificationValid: Boolean(item.latestTriageRunId),
      citationVerificationErrors: [],
      triggeredRuleIds: [],
      targetState: triageState,
      toolLedger: [],
      dispositionMemo: {
        recommendedAction: (item.aiRecommendedAction as any) || 'ESCALATE_L2',
        confidenceScore: Number(item.aiConfidenceScore ?? 0),
        summaryRationale: item.latestTriageRunId
          ? 'Open case dossier to inspect full verified L1 triage memo and tool ledger.'
          : 'Awaiting L1 triage completion or human analyst review.',
        citedEvidence: [],
        missingIdentifiers: [],
      },
    },
    dispositions: [],
  };
}

function mapCaseDetailResponseToCase(detail: Record<string, any>): ComplianceCase {
  const base = mapAlertWorkQueueItemToCase(detail.alert || {});
  const evt = detail.screeningEvent || null;
  const reqPayload = evt ? safeJsonParse<Record<string, any>>(evt.inputPayloadJson, {}) : {};
  const breakdown = evt ? safeJsonParse<Record<string, any>>(evt.scoreBreakdownJson, {}) : {};
  const topCandidate = breakdown.topCandidate || (Array.isArray(breakdown.candidates) ? breakdown.candidates[0] : null);
  const entity = topCandidate?.entity || null;

  if (evt) {
    base.datasetVersionId = String(evt.datasetVersionId || base.datasetVersionId);
    base.connectorType = (evt.connectorType as ConnectorType) || base.connectorType;
    base.transshipmentRisk = normalizeTransshipmentRisk(evt.transshipmentRiskLevel ?? base.transshipmentRisk);
  }

  if (reqPayload && Object.keys(reqPayload).length > 0) {
    const city = String(reqPayload.shippingCity || base.buyer.city || '');
    const country = String(reqPayload.shippingCountry || base.buyer.countryCode || '');
    base.orderValueUsd = Number(reqPayload.orderValueUsd ?? base.orderValueUsd);
    base.buyer = {
      fullName: String(reqPayload.partyName || base.buyer.fullName),
      entityType: normalizeEntityType(reqPayload.entityTypeHint ?? base.buyer.entityType),
      companyName: reqPayload.companyName || undefined,
      email: String(reqPayload.email || ''),
      countryCode: country || 'N/A',
      city,
      address: [city, reqPayload.shippingRegion, country].filter(Boolean).join(', ') || 'Not supplied',
      ipCountryCode: reqPayload.ipAddress || undefined,
      dateOfBirth: reqPayload.birthDate || (reqPayload.birthYear ? String(reqPayload.birthYear) : undefined),
      taxOrRegId: Array.isArray(reqPayload.idNumbers) && reqPayload.idNumbers.length > 0
        ? reqPayload.idNumbers.join(', ')
        : undefined,
      orderNotes: reqPayload.orderNotes || undefined,
    };
  }

  if (entity) {
    const strongNames: string[] = entity.strong_names || entity.strongNames || [];
    const programs: string[] = entity.sanction_programs || entity.sanctionPrograms || [];
    const countries: string[] = entity.countries || [];
    const birthDates: string[] = entity.birth_dates || entity.birthDates || [];
    const idNumbers: string[] = entity.id_numbers || entity.idNumbers || [];
    base.programTier = normalizeProgramTier(entity.program_tier ?? entity.programTier);
    base.sanctionedEntity = {
      canonicalId: String(entity.canonical_id || entity.canonicalId || base.sanctionedEntity.canonicalId),
      caption: strongNames[0] || String(entity.canonical_id || entity.canonicalId || base.sanctionedEntity.caption),
      entityType: normalizeEntityType(entity.schema_type ?? entity.schemaType),
      datasets: programs,
      programIds: programs,
      countries,
      birthDates,
      idNumbers,
      strongNames,
      remarks: evt?.sanctionedTerritoryReason
        ? String(evt.sanctionedTerritoryReason)
        : `OpenSanctions canonical entity ${entity.canonical_id || entity.canonicalId || ''}`,
    };
  }

  if (topCandidate) {
    base.scoring = {
      finalScore: Number(topCandidate.finalScore ?? base.scoring.finalScore),
      nameSimilarity: Number(topCandidate.nameSimilarity ?? 0),
      jaroWinkler: Number(topCandidate.jaroWinkler ?? 0),
      tokenSetRatio: Number(topCandidate.tokenSetRatio ?? 0),
      phoneticOverlap: Number(topCandidate.phoneticOverlap ?? 0),
      hardIdMatch: Boolean(topCandidate.hardIdMatch),
      corroboratedWeakAlias: Boolean(topCandidate.corroboratedWeakAlias),
      matchedAlias: String(topCandidate.matchedAlias || base.sanctionedEntity.caption),
      adjustments: Array.isArray(topCandidate.adjustments)
        ? topCandidate.adjustments.map((adj: any) => ({
            code: String(adj.code || 'DELTA'),
            label: String(adj.code || 'Adjustment').replace(/_/g, ' '),
            delta: Number(adj.delta ?? 0),
            reason: String(adj.explanation || adj.detail || adj.reason || ''),
          }))
        : [],
      nameEvidence: Array.isArray(topCandidate.nameEvidence)
        ? topCandidate.nameEvidence.map((ev: any) => ({
            queryToken: String(ev.queryToken ?? ''),
            candidateToken: String(ev.candidateToken ?? ''),
            channel: normalizeNameMatchChannel(ev.channel),
            similarity: Number(ev.similarity ?? 0),
            detail: String(ev.detail ?? ''),
          }))
        : [],
    };
  }

  const triage = detail.latestTriageRun || null;
  if (triage) {
    const memo = triage.rawDispositionMemo || {};
    base.triageState = normalizeTriageState(triage.targetState ?? base.triageState);
    base.shadowMode = Boolean(triage.policyConfigSnapshot?.shadowModeEnabled ?? base.shadowMode);
    base.triageRun = {
      runId: String(triage.triageRunId || base.triageRun.runId),
      modelProvider: String(triage.modelProvider || 'Google Gemini'),
      modelVersion: String(triage.modelVersion || 'gemini-4-hydrogen'),
      systemPromptSha256: String(triage.systemPromptSha256 || '—'),
      citationVerificationValid: Boolean(triage.citationVerificationValid),
      citationVerificationErrors: Array.isArray(triage.citationVerificationErrors)
        ? triage.citationVerificationErrors
        : [],
      triggeredRuleIds: Array.isArray(triage.triggeredRuleIds) ? triage.triggeredRuleIds.map(String) : [],
      targetState: normalizeTriageState(triage.targetState),
      toolLedger: Array.isArray(triage.toolLedger)
        ? triage.toolLedger.map((t: any) => ({
            toolCallId: String(t.toolCallId || ''),
            toolName: String(t.toolName || ''),
            status: (t.status as any) || 'OK',
            durationMs: Number(t.latencyMs ?? t.durationMs ?? 0),
            payloadSummary: String(t.errorMessage || t.payloadJson || '').slice(0, 180),
          }))
        : [],
      dispositionMemo: {
        recommendedAction: (memo.recommendedAction as any) || 'ESCALATE_L2',
        confidenceScore: Number(memo.confidenceScore ?? 0),
        summaryRationale: String(memo.summaryRationale || memo.rationale || 'No LLM synthesis rationale recorded.'),
        citedEvidence: Array.isArray(memo.citedEvidence)
          ? memo.citedEvidence.map((c: any) => ({
              attribute: c.attribute || 'NAME_STRUCTURE',
              buyerValue: String(c.buyerValue || ''),
              sanctionValue: String(c.sanctionValue || ''),
              toolCallId: String(c.toolCallId || ''),
              sourceJsonPath: String(c.sourceJsonPath || '$'),
              exactSourceExcerpt: String(c.exactSourceExcerpt || ''),
              hardExclusion: Boolean(c.hardExclusion),
              contradictsSanctionMatch: Boolean(c.contradictsSanctionMatch ?? c.contradictsMatch ?? true),
            }))
          : [],
        missingIdentifiers: Array.isArray(memo.missingIdentifiers) ? memo.missingIdentifiers : [],
      },
    };
  }

  if (Array.isArray(detail.dispositions)) {
    base.dispositions = detail.dispositions.map((d: any) => ({
      dispositionId: String(d.dispositionId || ''),
      actorType: d.actorType === 'HUMAN' ? 'HUMAN_ANALYST' : d.actorType === 'AI_AGENT' ? 'AI_POLICY_AUTO' : 'SYSTEM',
      actorId: String(d.actorId || 'unknown'),
      decision: d.decision as DispositionDecision,
      rationale: String(d.rationale || ''),
      overrodeAiRecommendation: Boolean(d.overrodeAiRecommendation),
      createdAt: String(d.createdAt || new Date().toISOString()),
    }));
  }

  return base;
}

class SanctionsApiClient {
  public readonly demoFallbackActive = ref(false);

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

  private async requestWithFallback<T, TRaw = T>(
    path: string,
    init: RequestInit,
    fallback: () => T,
    mapResponse?: (raw: TRaw) => T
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
      this.demoFallbackActive.value = false;
      if (response.status === 204) {
        return (mapResponse ? mapResponse(undefined as TRaw) : (undefined as T));
      }
      const raw = (await response.json()) as TRaw;
      return mapResponse ? mapResponse(raw) : (raw as unknown as T);
    } catch {
      this.demoFallbackActive.value = true;
      return fallback();
    }
  }

  // --- Auth & Self-Signup ---

  async getCurrentPrincipal(): Promise<BackendPrincipal | null> {
    try {
      const headers = await this.buildHeaders();
      const response = await fetch('/api/v1/auth/me', {
        method: 'GET',
        credentials: 'include',
        headers,
      });
      if (!response.ok) {
        return null;
      }
      this.demoFallbackActive.value = false;
      return (await response.json()) as BackendPrincipal;
    } catch {
      return null;
    }
  }

  async logout(): Promise<void> {
    try {
      await fetch('/api/v1/auth/logout', { method: 'POST', credentials: 'include' });
    } catch {
      // ignore offline logout
    }
  }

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

  async requestMagicLink(email: string): Promise<{ sent: boolean; message: string; devToken?: string }> {
    return this.requestWithFallback(
      '/api/v1/auth/magic-link/request',
      { method: 'POST', body: JSON.stringify({ email }) },
      () => ({
        sent: true,
        message: `One-time sign-in link sent to ${email} (expires in 15 minutes).`,
      })
    );
  }

  async verifyMagicLink(
    token: string
  ): Promise<{ authenticated: boolean; sessionToken?: string; principal?: BackendPrincipal; message: string } | null> {
    try {
      const headers = await this.buildHeaders({ 'Content-Type': 'application/json' });
      const response = await fetch('/api/v1/auth/magic-link/verify', {
        method: 'POST',
        credentials: 'include',
        headers,
        body: JSON.stringify({ token }),
      });
      if (!response.ok) {
        return null;
      }
      this.demoFallbackActive.value = false;
      return await response.json();
    } catch {
      return null;
    }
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
    return this.requestWithFallback<ComplianceCase[], Record<string, any>[]>(
      '/api/v1/cases',
      { method: 'GET' },
      () => structuredClone(this.demoCases),
      (rows) => (Array.isArray(rows) ? rows.map(mapAlertWorkQueueItemToCase) : [])
    );
  }

  async getCaseById(caseId: string): Promise<ComplianceCase | null> {
    return this.requestWithFallback<ComplianceCase | null, Record<string, any>>(
      `/api/v1/cases/${encodeURIComponent(caseId)}`,
      { method: 'GET' },
      () => {
        const found = this.demoCases.find((c) => c.caseId === caseId);
        return found ? structuredClone(found) : null;
      },
      (raw) => (raw && raw.alert ? mapCaseDetailResponseToCase(raw) : null)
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

    try {
      const headers = await this.buildHeaders({ 'Content-Type': 'application/json' });
      const response = await fetch(`/api/v1/cases/${encodeURIComponent(caseId)}/disposition`, {
        method: 'POST',
        credentials: 'include',
        headers,
        body: JSON.stringify({ decision: payload.decision, rationale: trimmed }),
      });
      if (!response.ok) {
        throw new Error(`HTTP ${response.status}`);
      }
      this.demoFallbackActive.value = false;
      const body = (await response.json()) as Record<string, any>;
      const refreshed = await this.getCaseById(caseId);
      const disp = body.disposition || {};
      const mappedDisposition: CaseDispositionRecord = {
        dispositionId: String(disp.dispositionId || `disp-${Date.now().toString(36)}`),
        actorType: disp.actorType === 'HUMAN' ? 'HUMAN_ANALYST' : 'SYSTEM',
        actorId: String(disp.actorId || payload.actorEmail),
        decision: (disp.decision as DispositionDecision) || payload.decision,
        rationale: String(disp.rationale || trimmed),
        overrodeAiRecommendation: Boolean(disp.overrodeAiRecommendation),
        createdAt: String(disp.createdAt || new Date().toISOString()),
      };
      if (!refreshed) {
        throw new Error(`Case ${caseId} could not be reloaded after disposition.`);
      }
      return { updatedCase: refreshed, disposition: mappedDisposition };
    } catch {
      this.demoFallbackActive.value = true;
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
  }

  // --- Manual & Document Screening ---

  async runManualScreen(payload: ManualScreeningPayload): Promise<ManualScreeningResult> {
    const backendBody = {
      partyName: payload.partyName,
      companyName: payload.entityType === 'ORGANIZATION' ? payload.partyName : undefined,
      entityType: payload.entityType === 'ORGANIZATION' ? 'COMPANY' : payload.entityType,
      countryCode: payload.countryCode.trim().toUpperCase(),
      city: payload.city || undefined,
      birthDate: payload.dateOfBirth || undefined,
      vesselImo: payload.vesselImo || undefined,
      idNumbers: payload.idNumber ? [payload.idNumber.trim()] : [],
      transactionValueUsd: payload.orderValueUsd ?? 0,
    };

    return this.requestWithFallback<ManualScreeningResult, Record<string, any>>(
      '/api/v1/screen',
      { method: 'POST', body: JSON.stringify(backendBody) },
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
                matchReasons: [],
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
      },
      (raw) => {
        const res = raw.screeningResult || raw;
        const rawStatus = String(res.status || 'CLEARED');
        const status: ManualScreeningResult['status'] =
          rawStatus === 'HELD_SANCTIONED_TERRITORY'
            ? 'BLOCKED_TERRITORY'
            : rawStatus === 'HELD_FOR_REVIEW'
              ? 'HELD'
              : 'CLEAR';
        const candidates: any[] = Array.isArray(res.candidates) ? res.candidates : [];
        return {
          screeningEventId: String(res.screeningEventId || ''),
          status,
          durationMs: Number(res.stage1LatencyMs ?? 0) + Number(res.stage2LatencyMs ?? 0),
          datasetVersionId: String(res.datasetVersionId || 'live'),
          transshipmentRisk: normalizeTransshipmentRisk(res.transshipmentRiskLevel),
          territoryBlocked: res.sanctionedTerritoryReason || undefined,
          imoChecksumValid: raw.imoValidation ? Boolean(raw.imoValidation.valid) : undefined,
          fiftyPercentAggregateOwnershipPct: raw.fiftyPercentOwnershipEvaluation?.aggregateSanctionedOwnershipPct
            ? Number(raw.fiftyPercentOwnershipEvaluation.aggregateSanctionedOwnershipPct)
            : undefined,
          topMatches: candidates.slice(0, 5).map((c) => {
            const entity = c.entity || {};
            const strongNames: string[] = entity.strong_names || entity.strongNames || [];
            const programs: string[] = entity.sanction_programs || entity.sanctionPrograms || [];
            return {
              canonicalId: String(entity.canonical_id || entity.canonicalId || ''),
              caption: strongNames[0] || String(c.matchedAlias || entity.canonical_id || 'Matched Entity'),
              programTier: normalizeProgramTier(entity.program_tier ?? entity.programTier),
              finalScore: Number(c.finalScore ?? 0),
              matchedAlias: String(c.matchedAlias || strongNames[0] || ''),
              datasets: programs,
              matchReasons: describeNameEvidence(c.nameEvidence),
            };
          }),
        };
      }
    );
  }

  async screenTradeDocument(file: File): Promise<DocumentScreeningResult> {
    const formData = new FormData();
    formData.append('file', file);

    return this.requestWithFallback<DocumentScreeningResult, Record<string, any>>(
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
      }),
      (raw) => {
        const extractedDoc = raw.extractedDocument || {};
        const partyResults: any[] = Array.isArray(raw.partyResults) ? raw.partyResults : [];
        return {
          fileName: String(raw.fileName || file.name),
          documentType: extractedDoc.documentType === 'BILL_OF_LADING' ? 'BILL_OF_LADING' : 'COMMERCIAL_INVOICE',
          pageCount: Number(extractedDoc.pageCount ?? 1),
          extractedParties: partyResults.map((p: any, idx: number) => {
            const sr = p.screeningResult || {};
            const top = sr.topCandidate;
            const ent = top?.entity || {};
            const strongNames: string[] = ent.strong_names || ent.strongNames || [];
            const rawStatus = String(sr.status || 'CLEARED');
            const screeningStatus =
              rawStatus === 'HELD_SANCTIONED_TERRITORY'
                ? 'TERRITORY_BLOCK'
                : rawStatus === 'HELD_FOR_REVIEW'
                  ? 'HIT'
                  : 'CLEAR';
            return {
              role: (['SHIPPER', 'CONSIGNEE', 'NOTIFY_PARTY', 'VESSEL'][idx % 4] as any),
              name: String(p.partyName || ''),
              countryCode: String(ent.countries?.[0] || 'N/A'),
              pageNumber: 1,
              excerpt: String(p.partyRoleReference || p.partyName || ''),
              screeningStatus,
              score: Number(sr.topScore ?? 0),
              matchedEntity: top ? (strongNames[0] || ent.canonical_id || ent.canonicalId) : undefined,
            };
          }),
        };
      }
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
    return this.requestWithFallback<WhitelistEntry[], Record<string, any>[]>(
      '/api/v1/whitelist',
      { method: 'GET' },
      () => structuredClone(this.demoWhitelist),
      (rows) =>
        Array.isArray(rows)
          ? rows.map((w) => ({
              whitelistId: String(w.whitelistId || ''),
              merchantId: String(w.merchantId || ''),
              partyName: String(w.partyName || w.matchedCanonicalId || 'Whitelisted Counterparty'),
              partyCountry: String(w.partyCountry || '—'),
              partyFingerprintHash: String(w.partyFingerprintHash || ''),
              matchedCanonicalId: String(w.matchedCanonicalId || ''),
              matchedEntityCaption: String(w.matchedEntityCaption || w.matchedCanonicalId || ''),
              datasetVersionId: String(w.datasetVersionId || ''),
              approvedBy: String(w.approvedBy || 'Compliance Analyst'),
              rationale: String(w.rationale || 'Approved via case disposition'),
              createdAt: String(w.createdAt || new Date().toISOString()),
              invalidatedAt: w.invalidatedAt || undefined,
              invalidationReason: w.invalidationReason || undefined,
            }))
          : []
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
    return this.requestWithFallback<BillingSummary, Record<string, any>>(
      '/api/v1/billing/summary',
      { method: 'GET' },
      () => structuredClone(DEMO_BILLING),
      (raw) => ({
        tier: (raw.pricingTier as PricingTier) || 'SHOPIFY_STARTER',
        monthlyBaseUsd: Number(raw.monthlyBaseUsd ?? 29),
        includedScreenings: Number(raw.includedScreenings ?? 50),
        usedScreeningsThisPeriod: Number(raw.usedScreenings ?? 0),
        overagePerScreeningUsd: Number(raw.overageRateUsd ?? 0.2),
        trialActive: raw.tenantStatus === 'TRIAL_ACTIVE',
        trialEndsAt: raw.trialEndsAt || undefined,
        billingCycleEnd: String(raw.periodEnd || new Date().toISOString()),
      })
    );
  }

  async getConnectors(): Promise<ConnectorCardInfo[]> {
    return structuredClone(DEMO_CONNECTORS);
  }

  async listApiKeys(): Promise<ApiKeySummary[]> {
    return this.requestWithFallback<ApiKeySummary[], Record<string, any>[]>(
      '/api/v1/api-keys',
      { method: 'GET' },
      () => structuredClone(this.demoApiKeys),
      (rows) =>
        Array.isArray(rows)
          ? rows.map((k) => ({
              keyId: String(k.apiKeyId || k.keyId || ''),
              name: String(k.name || ''),
              prefix: String(k.keyPrefix || k.prefix || ''),
              scopes: Array.isArray(k.scopes) ? k.scopes : [],
              createdAt: String(k.createdAt || new Date().toISOString()),
              lastUsedAt: k.lastUsedAt || undefined,
            }))
          : []
    );
  }

  async createApiKey(name: string, scopes: string[]): Promise<ApiKeySummary> {
    return this.requestWithFallback<ApiKeySummary, Record<string, any>>(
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
      },
      (raw) => {
        const k = raw.key || raw;
        return {
          keyId: String(k.apiKeyId || k.keyId || ''),
          name: String(k.name || name),
          prefix: String(k.keyPrefix || k.prefix || ''),
          scopes: Array.isArray(k.scopes) ? k.scopes : scopes,
          createdAt: String(k.createdAt || new Date().toISOString()),
          lastUsedAt: k.lastUsedAt || undefined,
          plaintextSecretOnce: raw.plaintextKey || undefined,
        };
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
