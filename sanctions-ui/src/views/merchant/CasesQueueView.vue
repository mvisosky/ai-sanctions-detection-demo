<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { useRouter } from 'vue-router';
import { Search, Filter, RefreshCw, AlertOctagon, ShieldCheck, Clock } from 'lucide-vue-next';
import { useCasesStore } from '@/stores/casesStore';
import StatusPill from '@/components/StatusPill.vue';

const router = useRouter();
const casesStore = useCasesStore();

const searchQuery = ref('');
const tierFilter = ref<string>('ALL');
const stateFilter = ref<string>('ALL');
const statusFilter = ref<'ALL' | 'OPEN' | 'RESOLVED'>('ALL');

onMounted(() => {
  casesStore.fetchCases();
});

const filteredCases = computed(() => {
  const q = searchQuery.value.trim().toLowerCase();
  return casesStore.cases.filter((c) => {
    if (statusFilter.value !== 'ALL' && c.status !== statusFilter.value) return false;
    if (tierFilter.value !== 'ALL' && c.programTier !== tierFilter.value) return false;
    if (stateFilter.value !== 'ALL' && c.triageState !== stateFilter.value) return false;
    if (!q) return true;
    return (
      c.caseId.toLowerCase().includes(q) ||
      c.orderReference.toLowerCase().includes(q) ||
      c.buyer.fullName.toLowerCase().includes(q) ||
      c.sanctionedEntity.caption.toLowerCase().includes(q) ||
      c.buyer.countryCode.toLowerCase().includes(q)
    );
  });
});

function formatUsd(val: number): string {
  return new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD' }).format(val);
}

function openCase(caseId: string) {
  router.push(`/cases/${caseId}`);
}
</script>

<template>
  <div class="stack-lg">
    <div class="page-header">
      <div>
        <h1 class="page-title">Held Orders & Compliance Alert Queue</h1>
        <p class="page-subtitle">
          Orders held automatically by deterministic Stage 0–2 screening and enriched by fail-closed Gemini L1 triage.
        </p>
      </div>
      <div class="flex-row">
        <button type="button" class="btn btn-secondary" :disabled="casesStore.loading" @click="casesStore.fetchCases()">
          <RefreshCw :size="15" />
          <span>Refresh Queue</span>
        </button>
      </div>
    </div>

    <!-- KPI Summary Row -->
    <div class="grid-4">
      <div class="card">
        <div class="kpi-label">Open Holds</div>
        <div class="kpi-value">{{ casesStore.openCasesCount }}</div>
        <div class="kpi-meta flex-row text-xs"><Clock :size="13" /> Fulfillment paused pending review</div>
      </div>
      <div class="card">
        <div class="kpi-label">Escalated L2 (Strict / High Risk)</div>
        <div class="kpi-value" style="color: var(--danger)">{{ casesStore.escalatedCount }}</div>
        <div class="kpi-meta flex-row text-xs"><AlertOctagon :size="13" /> Mandatory senior analyst review</div>
      </div>
      <div class="card">
        <div class="kpi-label">AI Fast-Track (Shadow Mode)</div>
        <div class="kpi-value" style="color: var(--info)">{{ casesStore.fastTrackCount }}</div>
        <div class="kpi-meta flex-row text-xs"><ShieldCheck :size="13" /> Hard exclusion cited, awaiting sign-off</div>
      </div>
      <div class="card">
        <div class="kpi-label">Total Queue Records</div>
        <div class="kpi-value">{{ casesStore.cases.length }}</div>
        <div class="kpi-meta text-xs">Immutable audit ledger linked</div>
      </div>
    </div>

    <!-- Filters Bar -->
    <div class="card">
      <div class="filter-bar">
        <div class="search-box">
          <Search :size="15" class="search-icon" />
          <input
            v-model="searchQuery"
            type="text"
            class="input"
            style="padding-left: 34px"
            placeholder="Search order #, buyer, sanctioned entity, country..."
          />
        </div>
        <div class="flex-row flex-wrap">
          <Filter :size="15" class="text-muted" />
          <select v-model="statusFilter" class="select" style="width: auto">
            <option value="ALL">All Statuses</option>
            <option value="OPEN">Open Holds</option>
            <option value="RESOLVED">Resolved</option>
          </select>
          <select v-model="tierFilter" class="select" style="width: auto">
            <option value="ALL">All Program Tiers</option>
            <option value="TIER_1_STRICT">TIER_1_STRICT</option>
            <option value="TIER_2_STANDARD">TIER_2_STANDARD</option>
            <option value="PEP_WATCHLIST">PEP_WATCHLIST</option>
          </select>
          <select v-model="stateFilter" class="select" style="width: auto">
            <option value="ALL">All Triage States</option>
            <option value="ESCALATED_L2">ESCALATED_L2</option>
            <option value="HUMAN_REVIEW_FAST_TRACK">HUMAN_REVIEW_FAST_TRACK</option>
            <option value="AWAITING_RFI">AWAITING_RFI</option>
            <option value="AUTO_CLEARED">AUTO_CLEARED</option>
          </select>
        </div>
      </div>

      <div class="table-wrap" style="margin-top: 14px">
        <table class="data-table">
          <thead>
            <tr>
              <th>Order / Case</th>
              <th>Buyer / Counterparty</th>
              <th>Matched Sanctioned Entity</th>
              <th>Score</th>
              <th>Program Tier & Hub</th>
              <th>L1 Triage State</th>
              <th>Order Value</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="item in filteredCases"
              :key="item.caseId"
              class="clickable"
              @click="openCase(item.caseId)"
            >
              <td>
                <div class="font-bold">{{ item.orderReference }}</div>
                <div class="text-xs mono text-muted">{{ item.caseId }} · {{ item.connectorType }}</div>
              </td>
              <td>
                <div class="font-semibold">{{ item.buyer.fullName }}</div>
                <div class="text-xs text-muted">{{ item.buyer.city }}, {{ item.buyer.countryCode }}</div>
              </td>
              <td>
                <div class="font-semibold">{{ item.sanctionedEntity.caption }}</div>
                <div class="text-xs mono text-muted">{{ item.sanctionedEntity.canonicalId }} · {{ item.sanctionedEntity.programIds.join(', ') }}</div>
              </td>
              <td>
                <span
                  class="pill mono"
                  :class="item.scoring.finalScore >= 0.94 ? 'pill-danger' : 'pill-warning'"
                >
                  {{ item.scoring.finalScore.toFixed(2) }}
                </span>
              </td>
              <td>
                <div class="flex-row flex-wrap" style="gap: 5px">
                  <StatusPill :value="item.programTier" />
                  <StatusPill
                    v-if="item.transshipmentRisk !== 'LOW'"
                    :value="item.transshipmentRisk"
                    :label="`HUB ${item.transshipmentHubCountry || ''} · ${item.transshipmentRisk}`"
                  />
                </div>
              </td>
              <td>
                <div class="flex-row flex-wrap" style="gap: 5px">
                  <StatusPill :value="item.triageState" />
                  <StatusPill v-if="item.shadowMode" value="SHADOW_MODE" />
                </div>
              </td>
              <td class="font-semibold mono">{{ formatUsd(item.orderValueUsd) }}</td>
            </tr>
            <tr v-if="filteredCases.length === 0">
              <td colspan="7" class="text-muted" style="text-align: center; padding: 28px">
                <div>No compliance cases match the active filters.</div>
                <div v-if="casesStore.cases.length === 0" style="margin-top: 10px">
                  <button type="button" class="btn btn-primary btn-sm" @click="router.push('/screen')">
                    Run a Live Party Screen →
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<style scoped>
.filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.search-box {
  position: relative;
  flex: 1;
  min-width: 240px;
}

.search-icon {
  position: absolute;
  left: 11px;
  top: 50%;
  transform: translateY(-50%);
  color: var(--text-muted);
}
</style>
