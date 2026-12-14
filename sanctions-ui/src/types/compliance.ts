export type ShellMode = 'SHOPIFY_EMBEDDED' | 'STANDALONE_WEB' | 'PLATFORM_ADMIN';

export type ProgramTier = 'TIER_1_STRICT' | 'TIER_2_STANDARD' | 'PEP_WATCHLIST';
export type TransshipmentRisk = 'LOW' | 'MEDIUM' | 'HIGH';
export type TriageState =
  | 'ALERT_INGESTED'
  | 'DETERMINISTIC_PRECHECK'
  | 'PARALLEL_ENRICHMENT'
  | 'EVIDENCE_SYNTHESIS'
  | 'CITATION_VERIFIER'
  | 'POLICY_GATE'
  | 'ESCALATED_L2'
  | 'AWAITING_RFI'
  | 'AUTO_CLEARED'
  | 'HUMAN_REVIEW_FAST_TRACK'
  | 'WHITELIST_CLEARED';

export type RecommendedAction = 'RECOMMEND_CLEAR' | 'REQUEST_RFI' | 'ESCALATE_L2';

export type DispositionDecision =
  | 'RELEASE_FALSE_POSITIVE'
  | 'RELEASE_WHITELIST'
  | 'CONFIRM_BLOCK'
  | 'ESCALATE_L2'
  | 'REQUEST_RFI'
  | 'AUTO_CLEAR';

export type EvidenceAttribute =
  | 'DATE_OF_BIRTH'
  | 'CORPORATE_REGISTRY'
  | 'ENTITY_TYPE'
  | 'GEOGRAPHY'
  | 'IDENTIFIER'
  | 'NAME_STRUCTURE'
  | 'TRANSSHIPMENT'
  | 'ORDER_HISTORY';

export type OnboardingSource = 'SHOPIFY_INSTALL' | 'SELF_SIGNUP' | 'ADMIN_PROVISIONED';
export type TenantStatus = 'TRIAL_ACTIVE' | 'ACTIVE' | 'SUSPENDED';

export type ConnectorType =
  | 'SHOPIFY'
  | 'SHIPSTATION'
  | 'EASYPOST'
  | 'WOOCOMMERCE'
  | 'BIGCOMMERCE'
  | 'ZAPIER'
  | 'MAKE'
  | 'NETSUITE'
  | 'SALESFORCE'
  | 'HUBSPOT'
  | 'DIRECT_API';

export type PricingTier =
  | 'SHOPIFY_STARTER'
  | 'SHOPIFY_GROWTH'
  | 'SHOPIFY_SCALE'
  | 'B2B_PRO'
  | 'B2B_ENTERPRISE';

export type TenantRole = 'TENANT_ADMIN' | 'COMPLIANCE_LEAD' | 'ANALYST' | 'READ_ONLY';
export type PlatformRole = 'PLATFORM_SUPER_ADMIN' | 'PLATFORM_OPS' | 'PLATFORM_SUPPORT';

export interface UserSession {
  userId: string;
  email: string;
  displayName: string;
  merchantId: string;
  merchantName: string;
  tenantRole: TenantRole;
  platformRole?: PlatformRole;
  authMethod: 'SHOPIFY_SESSION_TOKEN' | 'TENANT_OIDC' | 'MAGIC_LINK' | 'SOCIAL_OIDC' | 'DEMO';
  onboardingSource: OnboardingSource;
  tenantStatus: TenantStatus;
  trialRemaining?: number;
  trialLimit?: number;
}

export interface DomainDiscoveryResponse {
  email: string;
  domain: string;
  ssoRequired: boolean;
  ssoEnforced: boolean;
  tenantId?: string;
  tenantName?: string;
  providerDisplayName?: string;
  authorizationUrl?: string;
  allowedMethods: Array<'OIDC_SSO' | 'MAGIC_LINK' | 'PASSKEY' | 'GOOGLE_OIDC' | 'MICROSOFT_OIDC'>;
}

export interface SelfSignupRequest {
  organizationName: string;
  workEmail: string;
  primaryConnector: ConnectorType;
}

export interface SelfSignupResponse {
  status: 'CREATED' | 'CORPORATE_SSO_REQUIRED';
  merchantId?: string;
  organizationName?: string;
  trialScreeningLimit?: number;
  trialDays?: number;
  sessionToken?: string;
  existingTenantName?: string;
  ssoProviderName?: string;
  ssoAuthorizationUrl?: string;
  message: string;
}

export interface ScoreAdjustment {
  code: string;
  label: string;
  delta: number;
  reason: string;
}

export type NameMatchChannel =
  | 'EXACT'
  | 'TRANSLITERATION'
  | 'NICKNAME'
  | 'SEMANTIC'
  | 'PHONETIC'
  | 'FUZZY'
  | 'INITIAL';

/** One reason behind the name score: which part of the screened name matched which listed part, and how. */
export interface NameMatchEvidence {
  queryToken: string;
  candidateToken: string;
  channel: NameMatchChannel;
  similarity: number;
  detail: string;
}

export interface CitedEvidence {
  attribute: EvidenceAttribute;
  buyerValue: string;
  sanctionValue: string;
  toolCallId: string;
  sourceJsonPath: string;
  exactSourceExcerpt: string;
  hardExclusion: boolean;
  contradictsSanctionMatch: boolean;
}

export interface DispositionMemo {
  recommendedAction: RecommendedAction;
  confidenceScore: number;
  summaryRationale: string;
  citedEvidence: CitedEvidence[];
  missingIdentifiers: string[];
}

export interface ToolExecutionRecord {
  toolCallId: string;
  toolName: string;
  status: 'OK' | 'UNAVAILABLE' | 'TIMEOUT' | 'ERROR';
  durationMs: number;
  payloadSummary: string;
}

export interface CaseDispositionRecord {
  dispositionId: string;
  actorType: 'HUMAN_ANALYST' | 'AI_POLICY_AUTO' | 'SYSTEM';
  actorId: string;
  decision: DispositionDecision;
  rationale: string;
  overrodeAiRecommendation: boolean;
  createdAt: string;
}

export interface ComplianceCase {
  caseId: string;
  screeningEventId: string;
  orderReference: string;
  connectorType: ConnectorType;
  createdAt: string;
  orderValueUsd: number;
  currency: string;
  status: 'OPEN' | 'RESOLVED';
  triageState: TriageState;
  shadowMode: boolean;
  programTier: ProgramTier;
  transshipmentRisk: TransshipmentRisk;
  transshipmentHubCountry?: string;
  fulfillmentHoldId?: string;
  datasetVersionId: string;
  buyer: {
    fullName: string;
    entityType: 'PERSON' | 'ORGANIZATION' | 'VESSEL';
    companyName?: string;
    email: string;
    countryCode: string;
    city: string;
    address: string;
    ipCountryCode?: string;
    dateOfBirth?: string;
    taxOrRegId?: string;
    vesselImo?: string;
    orderNotes?: string;
  };
  sanctionedEntity: {
    canonicalId: string;
    caption: string;
    entityType: 'PERSON' | 'ORGANIZATION' | 'VESSEL';
    datasets: string[];
    programIds: string[];
    countries: string[];
    birthDates: string[];
    idNumbers: string[];
    strongNames: string[];
    remarks: string;
    ownershipPct?: number;
  };
  scoring: {
    finalScore: number;
    nameSimilarity: number;
    jaroWinkler: number;
    tokenSetRatio: number;
    phoneticOverlap: number;
    hardIdMatch: boolean;
    corroboratedWeakAlias: boolean;
    matchedAlias: string;
    adjustments: ScoreAdjustment[];
    nameEvidence: NameMatchEvidence[];
  };
  triageRun: {
    runId: string;
    modelProvider: string;
    modelVersion: string;
    systemPromptSha256: string;
    citationVerificationValid: boolean;
    citationVerificationErrors: string[];
    triggeredRuleIds: string[];
    targetState: TriageState;
    toolLedger: ToolExecutionRecord[];
    dispositionMemo: DispositionMemo;
  };
  dispositions: CaseDispositionRecord[];
}

export interface MerchantPolicyConfig {
  merchantId: string;
  matchThreshold: number;
  autoClearEnabled: boolean;
  shadowModeEnabled: boolean;
  rfiEnabled: boolean;
  maxRfiAttempts: number;
  mandatoryEscalationOrderValueUsd: number;
  autoClearMaxOrderValueUsd: number;
  pepScreeningEnabled: boolean;
}

export interface WhitelistEntry {
  whitelistId: string;
  merchantId: string;
  partyName: string;
  partyCountry: string;
  partyFingerprintHash: string;
  matchedCanonicalId: string;
  matchedEntityCaption: string;
  datasetVersionId: string;
  approvedBy: string;
  rationale: string;
  createdAt: string;
  invalidatedAt?: string;
  invalidationReason?: string;
}

export interface ManualScreeningPayload {
  partyName: string;
  entityType: 'PERSON' | 'ORGANIZATION' | 'VESSEL';
  countryCode: string;
  city?: string;
  dateOfBirth?: string;
  idNumber?: string;
  vesselImo?: string;
  orderValueUsd?: number;
}

export interface ManualScreeningResult {
  screeningEventId: string;
  status: 'CLEAR' | 'HELD' | 'BLOCKED_TERRITORY';
  durationMs: number;
  datasetVersionId: string;
  transshipmentRisk: TransshipmentRisk;
  territoryBlocked?: string;
  imoChecksumValid?: boolean;
  fiftyPercentAggregateOwnershipPct?: number;
  topMatches: Array<{
    canonicalId: string;
    caption: string;
    programTier: ProgramTier;
    finalScore: number;
    matchedAlias: string;
    datasets: string[];
    /** Short human-readable reasons for the name match, e.g. "billy ≈ william (nickname of william)". */
    matchReasons: string[];
  }>;
}

export interface ExtractedDocumentParty {
  role: 'SHIPPER' | 'CONSIGNEE' | 'NOTIFY_PARTY' | 'VESSEL';
  name: string;
  countryCode: string;
  vesselImo?: string;
  pageNumber: number;
  excerpt: string;
  screeningStatus: 'CLEAR' | 'HIT' | 'TERRITORY_BLOCK';
  score: number;
  matchedEntity?: string;
}

export interface DocumentScreeningResult {
  fileName: string;
  documentType: 'COMMERCIAL_INVOICE' | 'BILL_OF_LADING';
  pageCount: number;
  extractedParties: ExtractedDocumentParty[];
}

export interface ConnectorCardInfo {
  type: ConnectorType;
  name: string;
  category: 'STOREFRONT' | 'SHIPPING' | 'AUTOMATION' | 'B2B_ERP';
  phase: string;
  connected: boolean;
  externalAccountLabel?: string;
  description: string;
}

export interface ApiKeySummary {
  keyId: string;
  name: string;
  prefix: string;
  scopes: string[];
  createdAt: string;
  lastUsedAt?: string;
  plaintextSecretOnce?: string;
}

export interface BillingSummary {
  tier: PricingTier;
  monthlyBaseUsd: number;
  includedScreenings: number;
  usedScreeningsThisPeriod: number;
  overagePerScreeningUsd: number;
  trialActive: boolean;
  trialEndsAt?: string;
  billingCycleEnd: string;
}

export interface CanaryCheckResult {
  name: string;
  query: string;
  expectedCanonicalId: string;
  passed: boolean;
  latencyMs: number;
}

export interface AdminOpsOverview {
  liveDatasetVersionId: string;
  previousDatasetVersionId: string;
  indexAlias: string;
  indexedEntityCount: number;
  lastSwapAt: string;
  canariesPassed: number;
  canariesTotal: number;
  canaries: CanaryCheckResult[];
  outboxPendingCount: number;
  outboxProcessingCount: number;
  outboxDeadLetterCount: number;
  shadowModeOverrideRatePct: number;
  citationFailureRatePct: number;
  medianStage12LatencyMs: number;
  activeTenantsCount: number;
}

export interface AdminTenantRecord {
  merchantId: string;
  name: string;
  slug: string;
  onboardingSource: OnboardingSource;
  status: TenantStatus;
  pricingTier: PricingTier;
  trialScreeningLimit: number;
  usedScreenings: number;
  trialEndsAt?: string;
  ssoEnforced: boolean;
  verifiedDomains: string[];
  createdAt: string;
}

export interface TenantOidcConfig {
  merchantId: string;
  displayName: string;
  registrationId: string;
  issuerUri: string;
  clientId: string;
  clientSecretMasked: string;
  groupClaimName: string;
  groupRoleMap: Record<string, TenantRole>;
  ssoEnforced: boolean;
  enabled: boolean;
  verifiedDomains: Array<{
    domain: string;
    verified: boolean;
    dnsTxtToken: string;
    verifiedAt?: string;
  }>;
}
