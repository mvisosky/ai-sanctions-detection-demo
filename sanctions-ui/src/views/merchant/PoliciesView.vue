<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { SlidersHorizontal, ShieldAlert, CheckCircle2, Save, AlertTriangle } from 'lucide-vue-next';
import { useCasesStore } from '@/stores/casesStore';
import type { MerchantPolicyConfig } from '@/types/compliance';

const casesStore = useCasesStore();
const form = ref<MerchantPolicyConfig | null>(null);
const savedBanner = ref(false);

onMounted(async () => {
  const loaded = await casesStore.fetchPolicy();
  form.value = structuredClone(loaded);
});

async function handleSave() {
  if (!form.value) return;
  savedBanner.value = false;
  await casesStore.savePolicy(form.value);
  savedBanner.value = true;
}

function toggleAutoClear(enabled: boolean) {
  if (!form.value) return;
  form.value.autoClearEnabled = enabled;
  form.value.shadowModeEnabled = !enabled;
}
</script>

<template>
  <div v-if="form" class="stack-lg">
    <div class="page-header">
      <div>
        <h1 class="page-title">Compliance Policy & Auto-Clear Guardrails</h1>
        <p class="page-subtitle">
          Configure deterministic screening thresholds, Suggest-Only vs Opt-In Auto-Clear mode, order value caps, and RFI rules.
        </p>
      </div>
      <button type="button" class="btn btn-primary" @click="handleSave">
        <Save :size="15" />
        <span>Save Policy Changes</span>
      </button>
    </div>

    <div v-if="savedBanner" class="banner banner-success">
      <CheckCircle2 :size="16" />
      <span>Policy configuration saved. Frozen snapshots are attached to every subsequent L1 triage run.</span>
    </div>

    <div class="grid-2">
      <!-- Threshold & Execution Mode -->
      <div class="card stack-md">
        <div class="card-header" style="margin-bottom: 0">
          <h2 class="card-title flex-row"><SlidersHorizontal :size="17" /> Screening Threshold & AI Mode</h2>
        </div>

        <div class="field" style="margin-bottom: 0">
          <div class="flex-between">
            <label class="field-label" for="threshold-slider">Stage 2 Deterministic Match Threshold</label>
            <span class="pill pill-info mono">{{ form.matchThreshold.toFixed(2) }}</span>
          </div>
          <input
            id="threshold-slider"
            v-model.number="form.matchThreshold"
            type="range"
            min="0.75"
            max="0.98"
            step="0.01"
          />
          <span class="field-hint">
            Default <code>0.88</code>. Lowering increases recall & review volume; raising tightens exactness. Hard Unique ID & Stage 0 Territory blocks always apply regardless of slider.
          </span>
        </div>

        <div class="mode-box">
          <div class="flex-between" style="margin-bottom: 8px">
            <span class="font-bold">AI Triage Execution Mode</span>
            <span class="pill" :class="form.autoClearEnabled ? 'pill-warning' : 'pill-shadow-mode'">
              {{ form.autoClearEnabled ? 'OPT-IN AUTO-CLEAR ACTIVE' : 'SUGGEST-ONLY (SHADOW MODE)' }}
            </span>
          </div>

          <div class="grid-2" style="gap: 10px">
            <button
              type="button"
              class="mode-option"
              :class="{ selected: !form.autoClearEnabled }"
              @click="toggleAutoClear(false)"
            >
              <div class="font-bold">Suggest-Only (Recommended Default)</div>
              <div class="text-xs text-muted">
                AI computes verified disposition memos & fast-track badges, but humans release every hold.
              </div>
            </button>
            <button
              type="button"
              class="mode-option"
              :class="{ selected: form.autoClearEnabled }"
              @click="toggleAutoClear(true)"
            >
              <div class="font-bold">Opt-In Auto-Clear (Guardrailed)</div>
              <div class="text-xs text-muted">
                Permits auto-release ONLY on verified hard exclusions below order value cap (never Tier-1 Strict).
              </div>
            </button>
          </div>

          <div v-if="form.autoClearEnabled" class="banner banner-warning" style="margin-top: 12px">
            <AlertTriangle :size="18" style="flex-shrink: 0; margin-top: 2px" />
            <div class="text-xs">
              <strong>Strict Liability Safety Notice:</strong> OFAC enforces strict liability. Even with Opt-In Auto-Clear enabled, the deterministic Policy Gate permanently blocks auto-clear on <code>TIER_1_STRICT</code> programs, <code>HIGH</code> transshipment risk, unverified citations, or orders above <strong>${{ form.autoClearMaxOrderValueUsd.toLocaleString() }}</strong>.
            </div>
          </div>
        </div>
      </div>

      <!-- Escalation Thresholds & RFI Settings -->
      <div class="card stack-md">
        <div class="card-header" style="margin-bottom: 0">
          <h2 class="card-title flex-row"><ShieldAlert :size="17" /> Order Value Escalation & RFI</h2>
        </div>

        <div class="field" style="margin-bottom: 0">
          <label class="field-label" for="esc-value">Mandatory L2 Escalation Order Value (USD)</label>
          <input
            id="esc-value"
            v-model.number="form.mandatoryEscalationOrderValueUsd"
            type="number"
            min="500"
            step="500"
            class="input mono"
          />
          <span class="field-hint">Orders at or above this amount always escalate directly to L2 human review (`RULE_04`).</span>
        </div>

        <div class="field" style="margin-bottom: 0">
          <label class="field-label" for="autoclear-cap">Opt-In Auto-Clear Max Order Value Cap (USD)</label>
          <input
            id="autoclear-cap"
            v-model.number="form.autoClearMaxOrderValueUsd"
            type="number"
            min="100"
            step="100"
            class="input mono"
            :disabled="!form.autoClearEnabled"
          />
          <span class="field-hint">Maximum order value eligible for guardrailed AI auto-clear when enabled.</span>
        </div>

        <div class="grid-2">
          <label class="toggle-card">
            <input v-model="form.rfiEnabled" type="checkbox" />
            <div>
              <div class="font-semibold text-sm">Enable Automated RFI</div>
              <div class="text-xs text-muted">Request DOB / Tax ID when identifiers are missing</div>
            </div>
          </label>
          <label class="toggle-card">
            <input v-model="form.pepScreeningEnabled" type="checkbox" />
            <div>
              <div class="font-semibold text-sm">PEP Watchlist Screening</div>
              <div class="text-xs text-muted">Flag Politically Exposed Persons (B2B enhanced DD)</div>
            </div>
          </label>
        </div>

        <div class="field" style="margin-bottom: 0">
          <label class="field-label" for="max-rfi">Maximum RFI Follow-Up Attempts</label>
          <input
            id="max-rfi"
            v-model.number="form.maxRfiAttempts"
            type="number"
            min="1"
            max="5"
            class="input mono"
            :disabled="!form.rfiEnabled"
          />
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.mode-box {
  padding: 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
}

.mode-option {
  text-align: left;
  padding: 12px;
  border-radius: var(--radius-sm);
  border: 1.5px solid var(--border-strong);
  background: var(--bg-surface);
  color: var(--text-primary);
  cursor: pointer;
}

.mode-option.selected {
  border-color: var(--brand-primary);
  background: var(--brand-soft);
}

.toggle-card {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 12px;
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-sm);
  background: var(--bg-subtle);
  cursor: pointer;
}
</style>
