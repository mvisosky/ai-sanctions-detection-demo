<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import {
  ArrowLeft,
  ShieldCheck,
  ShieldAlert,
  Sparkles,
  CheckCircle2,
  Ban,
  AlertTriangle,
  FileCheck2,
  Terminal,
} from 'lucide-vue-next';
import { useCasesStore } from '@/stores/casesStore';
import { useAuthStore } from '@/stores/authStore';
import type { DispositionDecision, NameMatchChannel } from '@/types/compliance';
import StatusPill from '@/components/StatusPill.vue';
import CitationPill from '@/components/CitationPill.vue';
import ScoreBar from '@/components/ScoreBar.vue';

const props = defineProps<{
  caseId?: string;
}>();

const route = useRoute();
const router = useRouter();
const casesStore = useCasesStore();
const authStore = useAuthStore();

const rationale = ref('');
const submissionError = ref<string | null>(null);
const submissionSuccess = ref<string | null>(null);

const resolvedCaseId = computed(() => props.caseId || String(route.params.id || ''));
const activeCase = computed(() => casesStore.activeCase);

const NAME_CHANNEL_LABELS: Record<NameMatchChannel, string> = {
  EXACT: 'Exact',
  TRANSLITERATION: 'Spelling or transliteration variant',
  NICKNAME: 'Nickname or cognate',
  SEMANTIC: 'Same meaning',
  PHONETIC: 'Sounds alike',
  FUZZY: 'Close spelling',
  INITIAL: 'Initial',
};

function nameChannelLabel(channel: NameMatchChannel): string {
  return NAME_CHANNEL_LABELS[channel] ?? channel;
}

const trimmedRationaleLength = computed(() => rationale.value.trim().length);
const isRationaleValid = computed(() => trimmedRationaleLength.value >= 10);

async function loadCase() {
  if (resolvedCaseId.value) {
    await casesStore.fetchCase(resolvedCaseId.value);
  }
}

onMounted(loadCase);
watch(resolvedCaseId, loadCase);

async function executeDecision(decision: DispositionDecision) {
  submissionError.value = null;
  submissionSuccess.value = null;

  if (!isRationaleValid.value) {
    submissionError.value =
      'Mandatory compliance audit rationale must be at least 10 characters (OFAC 10-year recordkeeping requirement).';
    return;
  }

  if (!activeCase.value) return;

  try {
    await casesStore.submitDisposition(
      activeCase.value.caseId,
      decision,
      rationale.value.trim(),
      authStore.session?.email || 'analyst@sanctionsguard.local'
    );
    submissionSuccess.value = `Disposition "${decision.replace(/_/g, ' ')}" recorded immutably to audit ledger.`;
    rationale.value = '';
  } catch (e) {
    submissionError.value = e instanceof Error ? e.message : 'Unable to record disposition.';
  }
}
</script>

<template>
  <div v-if="activeCase" class="stack-lg">
    <!-- Header -->
    <div class="page-header">
      <div>
        <button type="button" class="btn btn-ghost btn-sm" style="margin-bottom: 6px; padding-left: 0" @click="router.push('/cases')">
          <ArrowLeft :size="14" />
          <span>Back to Queue</span>
        </button>
        <div class="flex-row flex-wrap">
          <h1 class="page-title">{{ activeCase.orderReference }} — {{ activeCase.caseId }}</h1>
          <StatusPill :value="activeCase.triageState" />
          <StatusPill :value="activeCase.programTier" />
          <StatusPill
            v-if="activeCase.transshipmentRisk !== 'LOW'"
            :value="activeCase.transshipmentRisk"
            :label="`Transshipment: ${activeCase.transshipmentRisk}`"
          />
          <StatusPill v-if="activeCase.shadowMode" value="SHADOW_MODE" />
        </div>
        <p class="page-subtitle mono">
          Dataset: {{ activeCase.datasetVersionId }} · Screening Event: {{ activeCase.screeningEventId }} ·
          Order Value: ${{ activeCase.orderValueUsd.toLocaleString() }} {{ activeCase.currency }}
        </p>
      </div>
    </div>

    <!-- Side-by-side Buyer vs Sanctioned Entity Dossier -->
    <div class="grid-2">
      <div class="card">
        <div class="card-header">
          <h2 class="card-title">Buyer / Counterparty Dossier</h2>
          <span class="pill pill-neutral">{{ activeCase.buyer.entityType }}</span>
        </div>
        <dl class="dossier-grid">
          <dt>Full Name</dt>
          <dd class="font-semibold">{{ activeCase.buyer.fullName }}</dd>
          <dt>Company</dt>
          <dd>{{ activeCase.buyer.companyName || '—' }}</dd>
          <dt>Address</dt>
          <dd>{{ activeCase.buyer.address }}</dd>
          <dt>Country / IP Geo</dt>
          <dd class="mono">{{ activeCase.buyer.countryCode }} (IP: {{ activeCase.buyer.ipCountryCode || 'N/A' }})</dd>
          <dt>Date of Birth</dt>
          <dd class="mono">{{ activeCase.buyer.dateOfBirth || 'Not supplied' }}</dd>
          <dt>Tax / Registry ID</dt>
          <dd class="mono">{{ activeCase.buyer.taxOrRegId || 'Not supplied' }}</dd>
          <dt>Fulfillment Hold ID</dt>
          <dd class="mono text-xs">{{ activeCase.fulfillmentHoldId || 'None' }}</dd>
        </dl>
      </div>

      <div class="card">
        <div class="card-header">
          <h2 class="card-title">Matched Sanctioned Entity</h2>
          <span class="pill pill-tier-1 mono">{{ activeCase.sanctionedEntity.canonicalId }}</span>
        </div>
        <dl class="dossier-grid">
          <dt>Designated Caption</dt>
          <dd class="font-semibold">{{ activeCase.sanctionedEntity.caption }}</dd>
          <dt>Sanctions Lists</dt>
          <dd class="mono text-xs">{{ activeCase.sanctionedEntity.datasets.join(', ') }}</dd>
          <dt>Programs</dt>
          <dd class="mono text-xs">{{ activeCase.sanctionedEntity.programIds.join(', ') }}</dd>
          <dt>Jurisdictions</dt>
          <dd class="mono">{{ activeCase.sanctionedEntity.countries.join(', ') }}</dd>
          <dt>Listed DOBs</dt>
          <dd class="mono">{{ activeCase.sanctionedEntity.birthDates.join(', ') || 'None listed' }}</dd>
          <dt>Listed Identifiers</dt>
          <dd class="mono">{{ activeCase.sanctionedEntity.idNumbers.join(', ') || 'None listed' }}</dd>
          <dt>OFAC Remarks</dt>
          <dd class="text-sm text-secondary">{{ activeCase.sanctionedEntity.remarks }}</dd>
        </dl>
      </div>
    </div>

    <!-- Stage 2 Deterministic Score Breakdown & Tool Ledger -->
    <div class="grid-2">
      <div class="card">
        <div class="card-header">
          <h2 class="card-title">Stage 2 Deterministic Score Breakdown</h2>
          <span class="pill pill-danger mono">Final Score: {{ activeCase.scoring.finalScore.toFixed(2) }}</span>
        </div>

        <ScoreBar label="Jaro-Winkler Similarity" :score="activeCase.scoring.jaroWinkler" weight="45%" />
        <ScoreBar label="Token Set Ratio (TSR)" :score="activeCase.scoring.tokenSetRatio" weight="35%" />
        <ScoreBar label="DoubleMetaphone Phonetic Overlap" :score="activeCase.scoring.phoneticOverlap" weight="20%" />

        <template v-if="activeCase.scoring.nameEvidence.length">
          <div class="divider"></div>
          <div class="text-xs font-bold text-muted" style="text-transform: uppercase; margin-bottom: 4px">
            Name Match Evidence (Name Score: {{ activeCase.scoring.nameSimilarity.toFixed(2) }})
          </div>
          <div class="text-xs text-muted" style="margin-bottom: 8px">
            The name score is the higher of the weighted formula above and this word-by-word alignment.
          </div>
          <div class="stack-sm" data-testid="name-evidence">
            <div
              v-for="(ev, idx) in activeCase.scoring.nameEvidence"
              :key="idx"
              class="delta-row"
              data-testid="name-evidence-row"
            >
              <div>
                <div class="font-semibold text-sm mono">
                  {{ ev.queryToken }}
                  <span class="text-muted">{{ ev.channel === 'EXACT' ? '=' : '≈' }}</span>
                  {{ ev.candidateToken }}
                </div>
                <div class="text-xs text-muted">
                  {{ nameChannelLabel(ev.channel) }}<template v-if="ev.detail"> · {{ ev.detail }}</template>
                </div>
              </div>
              <span class="pill pill-neutral mono">{{ ev.similarity.toFixed(2) }}</span>
            </div>
          </div>
        </template>

        <div class="divider"></div>
        <div class="text-xs font-bold text-muted" style="text-transform: uppercase; margin-bottom: 8px">
          Contextual Score Deltas (Matched Alias: "{{ activeCase.scoring.matchedAlias }}")
        </div>
        <div class="stack-sm">
          <div v-for="adj in activeCase.scoring.adjustments" :key="adj.code" class="delta-row">
            <div>
              <div class="font-semibold text-sm">{{ adj.label }}</div>
              <div class="text-xs text-muted">{{ adj.reason }}</div>
            </div>
            <span class="pill mono" :class="adj.delta >= 0 ? 'pill-danger' : 'pill-auto-cleared'">
              {{ adj.delta >= 0 ? '+' : '' }}{{ adj.delta.toFixed(2) }}
            </span>
          </div>
        </div>
      </div>

      <div class="card">
        <div class="card-header">
          <h2 class="card-title">Bounded Parallel Enrichment Tool Ledger</h2>
          <span class="pill pill-neutral mono text-xs">
            <Terminal :size="12" />
            {{ activeCase.triageRun.modelVersion }}
          </span>
        </div>
        <div class="stack-sm">
          <div v-for="tool in activeCase.triageRun.toolLedger" :key="tool.toolCallId" class="tool-row">
            <div class="flex-between">
              <div class="flex-row">
                <span class="mono font-semibold text-sm">{{ tool.toolName }}</span>
                <span class="mono text-xs text-muted">{{ tool.toolCallId }}</span>
              </div>
              <div class="flex-row">
                <span class="text-xs mono text-muted">{{ tool.durationMs }}ms</span>
                <StatusPill :value="tool.status" />
              </div>
            </div>
            <div class="text-xs text-secondary" style="margin-top: 4px">{{ tool.payloadSummary }}</div>
          </div>
        </div>
        <div class="text-xs mono text-muted" style="margin-top: 12px">
          Prompt SHA-256: {{ activeCase.triageRun.systemPromptSha256.slice(0, 24) }}...
        </div>
      </div>
    </div>

    <!-- L1 Triage DispositionMemo + Verified Citation Pills -->
    <div class="card">
      <div class="card-header flex-wrap">
        <div class="flex-row">
          <Sparkles :size="18" style="color: var(--brand-primary)" />
          <h2 class="card-title">L1 AI Triage Disposition Memo & Verified Citations</h2>
        </div>
        <div class="flex-row flex-wrap">
          <StatusPill :value="activeCase.triageRun.dispositionMemo.recommendedAction" />
          <span class="pill pill-info mono">
            Confidence: {{ (activeCase.triageRun.dispositionMemo.confidenceScore * 100).toFixed(0) }}%
          </span>
          <span
            class="pill"
            :class="activeCase.triageRun.citationVerificationValid ? 'pill-auto-cleared' : 'pill-danger'"
            data-testid="citation-verifier-status"
          >
            <FileCheck2 :size="12" />
            {{ activeCase.triageRun.citationVerificationValid ? 'CITATIONS VERIFIED' : 'CITATION CHECK FAILED' }}
          </span>
        </div>
      </div>

      <!-- Shadow Mode Notice -->
      <div v-if="activeCase.shadowMode" class="banner banner-violet" style="margin-bottom: 14px" data-testid="shadow-mode-notice">
        <ShieldAlert :size="17" style="flex-shrink: 0; margin-top: 2px" />
        <div>
          <strong>Shadow Mode Active (Suggest-Only Policy):</strong> AI triage recommendations are logged for accuracy telemetry only. No fulfillment hold is released without an authorized human disposition.
        </div>
      </div>

      <p class="memo-summary">{{ activeCase.triageRun.dispositionMemo.summaryRationale }}</p>

      <div class="flex-row flex-wrap" style="margin-bottom: 14px">
        <span class="text-xs font-semibold text-muted">Triggered Policy Rules:</span>
        <span
          v-for="rule in activeCase.triageRun.triggeredRuleIds"
          :key="rule"
          class="pill pill-neutral mono text-xs"
        >
          {{ rule }}
        </span>
      </div>

      <div class="stack-sm">
        <CitationPill
          v-for="(ev, idx) in activeCase.triageRun.dispositionMemo.citedEvidence"
          :key="`${ev.toolCallId}-${idx}`"
          :evidence="ev"
        />
      </div>

      <div
        v-if="activeCase.triageRun.dispositionMemo.missingIdentifiers.length > 0"
        class="banner banner-warning"
        style="margin-top: 12px"
      >
        <AlertTriangle :size="16" style="flex-shrink: 0; margin-top: 2px" />
        <div>
          <strong>Missing Identifiers for Resolution:</strong>
          {{ activeCase.triageRun.dispositionMemo.missingIdentifiers.join(' · ') }}
        </div>
      </div>
    </div>

    <!-- Human Compliance Disposition Controls (Mandatory >= 10 char rationale) -->
    <div class="card">
      <div class="card-header">
        <h2 class="card-title">Compliance Officer Disposition (Immutable Audit Trail)</h2>
        <span class="text-xs mono" :style="{ color: isRationaleValid ? 'var(--success)' : 'var(--warning)' }" data-testid="rationale-counter">
          {{ trimmedRationaleLength }} / 10 min chars
        </span>
      </div>

      <div class="field">
        <label class="field-label" for="disposition-rationale">
          Mandatory Audit Rationale (minimum 10 characters required)
        </label>
        <textarea
          id="disposition-rationale"
          v-model="rationale"
          class="textarea"
          data-testid="rationale-input"
          placeholder="Document the deterministic or documentary basis for your compliance decision (e.g., 'Confirmed 34-year DOB mismatch against German Handelsregister DE-HRB-291044')..."
        ></textarea>
      </div>

      <div v-if="submissionError" class="banner banner-danger" style="margin-bottom: 12px" data-testid="rationale-error">
        {{ submissionError }}
      </div>
      <div v-if="submissionSuccess" class="banner banner-success" style="margin-bottom: 12px" data-testid="disposition-success">
        <CheckCircle2 :size="16" />
        <span>{{ submissionSuccess }}</span>
      </div>

      <div class="flex-row flex-wrap">
        <button
          type="button"
          class="btn btn-success"
          :disabled="!isRationaleValid || casesStore.loading"
          data-testid="btn-release-fp"
          @click="executeDecision('RELEASE_FALSE_POSITIVE')"
        >
          <ShieldCheck :size="15" />
          <span>Release Hold (False Positive)</span>
        </button>

        <button
          type="button"
          class="btn btn-primary"
          :disabled="!isRationaleValid || casesStore.loading"
          data-testid="btn-release-whitelist"
          @click="executeDecision('RELEASE_WHITELIST')"
        >
          <CheckCircle2 :size="15" />
          <span>Release & Whitelist</span>
        </button>

        <button
          type="button"
          class="btn btn-danger"
          :disabled="!isRationaleValid || casesStore.loading"
          data-testid="btn-confirm-block"
          @click="executeDecision('CONFIRM_BLOCK')"
        >
          <Ban :size="15" />
          <span>Confirm Block</span>
        </button>

        <button
          type="button"
          class="btn btn-warning"
          :disabled="!isRationaleValid || casesStore.loading"
          data-testid="btn-escalate-l2"
          @click="executeDecision('ESCALATE_L2')"
        >
          <AlertTriangle :size="15" />
          <span>Escalate L2</span>
        </button>
      </div>

      <!-- Recorded Disposition History -->
      <div v-if="activeCase.dispositions.length > 0" style="margin-top: 18px">
        <div class="text-xs font-bold text-muted" style="text-transform: uppercase; margin-bottom: 8px">
          Append-Only Disposition Ledger ({{ activeCase.dispositions.length }})
        </div>
        <div class="stack-sm">
          <div v-for="d in activeCase.dispositions" :key="d.dispositionId" class="tool-row" data-testid="disposition-entry">
            <div class="flex-between flex-wrap">
              <div class="flex-row">
                <StatusPill :value="d.decision" />
                <span class="text-xs font-semibold">{{ d.actorId }}</span>
                <span v-if="d.overrodeAiRecommendation" class="pill pill-warning">OVERRODE AI</span>
              </div>
              <span class="text-xs mono text-muted">{{ d.createdAt }}</span>
            </div>
            <div class="text-sm" style="margin-top: 6px">{{ d.rationale }}</div>
          </div>
        </div>
      </div>
    </div>
  </div>

  <div v-else class="card">
    <p class="text-muted">Loading compliance case dossier...</p>
  </div>
</template>

<style scoped>
.dossier-grid {
  display: grid;
  grid-template-columns: 140px 1fr;
  gap: 8px 12px;
  margin: 0;
  font-size: 13.5px;
}

.dossier-grid dt {
  color: var(--text-muted);
  font-weight: 600;
}

.dossier-grid dd {
  margin: 0;
  color: var(--text-primary);
}

.divider {
  height: 1px;
  background: var(--border-subtle);
  margin: 14px 0;
}

.delta-row,
.tool-row {
  padding: 9px 11px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
}

.delta-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.memo-summary {
  margin: 0 0 12px;
  font-size: 14px;
  line-height: 1.6;
  color: var(--text-primary);
}
</style>
