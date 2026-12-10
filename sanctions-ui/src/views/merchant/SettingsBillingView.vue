<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { Plug, KeyRound, CreditCard, Download, CheckCircle2, Plus, Copy } from 'lucide-vue-next';
import { apiClient } from '@/api/client';
import type { ApiKeySummary, BillingSummary, ConnectorCardInfo } from '@/types/compliance';

const connectors = ref<ConnectorCardInfo[]>([]);
const apiKeys = ref<ApiKeySummary[]>([]);
const billing = ref<BillingSummary | null>(null);

const newKeyName = ref('');
const createdKeySecret = ref<string | null>(null);
const exportMessage = ref<string | null>(null);

onMounted(async () => {
  const [c, k, b] = await Promise.all([
    apiClient.getConnectors(),
    apiClient.listApiKeys(),
    apiClient.getBillingSummary(),
  ]);
  connectors.value = c;
  apiKeys.value = k;
  billing.value = b;
});

const usagePct = computed(() => {
  if (!billing.value || billing.value.includedScreenings === 0) return 0;
  return Math.min(100, Math.round((billing.value.usedScreeningsThisPeriod / billing.value.includedScreenings) * 100));
});

async function handleCreateApiKey() {
  if (!newKeyName.value.trim()) return;
  const created = await apiClient.createApiKey(newKeyName.value.trim(), ['screen:write', 'cases:read', 'audit:export']);
  createdKeySecret.value = created.plaintextSecretOnce || null;
  apiKeys.value = await apiClient.listApiKeys();
  newKeyName.value = '';
}

function toggleConnector(item: ConnectorCardInfo) {
  item.connected = !item.connected;
  if (item.connected && !item.externalAccountLabel) {
    item.externalAccountLabel = 'Connected via Sandbox OAuth';
  }
}

function triggerAuditExport(format: 'csv' | 'json') {
  const file = apiClient.exportAuditLog(format);
  if (typeof window !== 'undefined' && typeof URL.createObjectURL === 'function') {
    const blob = new Blob([file.content], { type: file.mimeType });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = file.filename;
    a.click();
    URL.revokeObjectURL(url);
  }
  exportMessage.value = `Exported ${file.filename} (immutable OFAC 10-year audit package).`;
}
</script>

<template>
  <div class="stack-lg">
    <div class="page-header">
      <div>
        <h1 class="page-title">Connectors, M2M API Keys, Billing & Regulator Export</h1>
        <p class="page-subtitle">
          Manage Storefront, Shipping, Automation, and B2B ERP integrations, scoped M2M credentials, metered billing, and audit exports.
        </p>
      </div>
    </div>

    <!-- Billing & Regulator Audit Export Row -->
    <div class="grid-2">
      <div v-if="billing" class="card stack-md">
        <div class="card-header" style="margin-bottom: 0">
          <h2 class="card-title flex-row"><CreditCard :size="17" /> Plan & Metered Screening Usage</h2>
          <span class="pill pill-info">{{ billing.tier.replace(/_/g, ' ') }}</span>
        </div>

        <div class="flex-between">
          <div>
            <div class="kpi-value" style="margin-top: 0">${{ billing.monthlyBaseUsd }}<span class="text-sm text-muted">/mo</span></div>
            <div class="text-xs text-muted">
              Includes {{ billing.includedScreenings.toLocaleString() }} screenings · ${{ billing.overagePerScreeningUsd.toFixed(2) }}/screening overage
            </div>
          </div>
          <div style="text-align: right">
            <div class="font-bold mono">{{ billing.usedScreeningsThisPeriod.toLocaleString() }} / {{ billing.includedScreenings.toLocaleString() }}</div>
            <div class="text-xs text-muted">Cycle ends {{ billing.billingCycleEnd.slice(0, 10) }}</div>
          </div>
        </div>

        <div>
          <div class="progress-track">
            <div
              class="progress-fill"
              :class="usagePct >= 90 ? 'danger' : usagePct >= 75 ? 'warning' : 'success'"
              :style="{ width: `${usagePct}%` }"
            ></div>
          </div>
          <div class="text-xs text-muted" style="margin-top: 6px">
            {{ usagePct }}% of monthly included quota consumed (idempotently metered per <code>screening_event_id</code>).
          </div>
        </div>
      </div>

      <div class="card stack-md">
        <div class="card-header" style="margin-bottom: 0">
          <h2 class="card-title flex-row"><Download :size="17" /> Regulator Audit Export (31 CFR § 501.601)</h2>
          <span class="pill pill-auto-cleared">10-YEAR IMMUTABLE LEDGER</span>
        </div>
        <p class="text-sm text-secondary" style="margin: 0">
          Export tamper-evident screening events, L1 triage citations, prompt SHA-256 hashes, dataset version IDs, and human officer dispositions for OFAC / EU regulatory examination.
        </p>
        <div class="flex-row flex-wrap">
          <button type="button" class="btn btn-primary" @click="triggerAuditExport('csv')">
            <Download :size="15" />
            <span>Download Audit CSV</span>
          </button>
          <button type="button" class="btn btn-secondary" @click="triggerAuditExport('json')">
            <Download :size="15" />
            <span>Download Full Evidence JSON</span>
          </button>
        </div>
        <div v-if="exportMessage" class="banner banner-success text-xs">
          <CheckCircle2 :size="15" />
          <span>{{ exportMessage }}</span>
        </div>
      </div>
    </div>

    <!-- Storefront, Shipping, Automation & B2B ERP Connector Cards -->
    <div class="card">
      <div class="card-header">
        <h2 class="card-title flex-row"><Plug :size="17" /> Storefront, Shipping & B2B ERP Connectors</h2>
        <span class="text-xs text-muted">{{ connectors.filter((c) => c.connected).length }} of {{ connectors.length }} connected</span>
      </div>

      <div class="grid-3">
        <div v-for="c in connectors" :key="c.type" class="connector-card">
          <div class="flex-between">
            <span class="font-bold">{{ c.name }}</span>
            <span class="pill" :class="c.connected ? 'pill-auto-cleared' : 'pill-neutral'">
              {{ c.connected ? 'CONNECTED' : c.phase }}
            </span>
          </div>
          <p class="text-xs text-secondary" style="margin: 6px 0 10px">{{ c.description }}</p>
          <div class="flex-between" style="margin-top: auto">
            <span class="text-xs mono text-muted">{{ c.externalAccountLabel || c.category }}</span>
            <button
              type="button"
              class="btn btn-sm"
              :class="c.connected ? 'btn-secondary' : 'btn-primary'"
              @click="toggleConnector(c)"
            >
              {{ c.connected ? 'Configure' : 'Connect' }}
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- Scoped M2M API Key Generator -->
    <div class="card stack-md">
      <div class="card-header" style="margin-bottom: 0">
        <h2 class="card-title flex-row"><KeyRound :size="17" /> Scoped M2M API Keys (<code>X-API-Key</code>)</h2>
      </div>

      <form class="flex-row flex-wrap" @submit.prevent="handleCreateApiKey">
        <input
          v-model="newKeyName"
          type="text"
          class="input"
          style="max-width: 340px"
          placeholder="Key label (e.g. ERP Production Sync)"
          required
        />
        <button type="submit" class="btn btn-primary">
          <Plus :size="15" />
          <span>Generate Scoped API Key</span>
        </button>
      </form>

      <div v-if="createdKeySecret" class="banner banner-warning">
        <Copy :size="16" style="flex-shrink: 0; margin-top: 2px" />
        <div>
          <div class="font-bold">Copy this secret now — it is stored as SHA-256 and will never be displayed again:</div>
          <code class="mono" style="display: inline-block; margin-top: 4px">{{ createdKeySecret }}</code>
        </div>
      </div>

      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>Key Name</th>
              <th>Prefix</th>
              <th>Scopes</th>
              <th>Created</th>
              <th>Last Used</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="k in apiKeys" :key="k.keyId">
              <td class="font-semibold">{{ k.name }}</td>
              <td class="mono text-xs">{{ k.prefix }}...</td>
              <td>
                <div class="flex-row flex-wrap" style="gap: 4px">
                  <span v-for="s in k.scopes" :key="s" class="pill pill-neutral mono text-xs">{{ s }}</span>
                </div>
              </td>
              <td class="text-xs text-muted">{{ k.createdAt.slice(0, 10) }}</td>
              <td class="text-xs text-muted">{{ k.lastUsedAt ? k.lastUsedAt.slice(0, 16).replace('T', ' ') : 'Never' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<style scoped>
.connector-card {
  display: flex;
  flex-direction: column;
  padding: 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
}
</style>
