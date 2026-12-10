<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { Database, RotateCcw, CheckCircle2, AlertTriangle, Activity, Layers, ShieldCheck } from 'lucide-vue-next';
import { useAdminStore } from '@/stores/adminStore';

const adminStore = useAdminStore();
const rollbackNotice = ref<string | null>(null);

onMounted(() => {
  adminStore.fetchOverview();
});

async function handleRollback() {
  await adminStore.triggerDatasetRollback();
  rollbackNotice.value = `Atomic alias "${adminStore.opsOverview?.indexAlias}" swapped back to ${adminStore.opsOverview?.liveDatasetVersionId}. Action logged to platform_admin_audit_events.`;
}
</script>

<template>
  <div v-if="adminStore.opsOverview" class="stack-lg">
    <div class="page-header">
      <div>
        <h1 class="page-title">Platform Operations & OpenSanctions Index Health</h1>
        <p class="page-subtitle">
          Cross-tenant dataset lifecycle, atomic alias swap rollback, transactional outbox backlog/DLQ, and Shadow-Mode AI drift telemetry.
        </p>
      </div>
      <button type="button" class="btn btn-danger" :disabled="adminStore.loading" @click="handleRollback">
        <RotateCcw :size="15" />
        <span>Rollback to {{ adminStore.opsOverview.previousDatasetVersionId }}</span>
      </button>
    </div>

    <div v-if="rollbackNotice" class="banner banner-warning">
      <AlertTriangle :size="17" />
      <span>{{ rollbackNotice }}</span>
    </div>

    <!-- Top KPI Grid -->
    <div class="grid-4">
      <div class="card">
        <div class="kpi-label">Live Dataset Version</div>
        <div class="kpi-value mono" style="font-size: 16px">{{ adminStore.opsOverview.liveDatasetVersionId }}</div>
        <div class="kpi-meta">{{ adminStore.opsOverview.indexedEntityCount.toLocaleString() }} entities · {{ adminStore.opsOverview.indexAlias }}</div>
      </div>
      <div class="card">
        <div class="kpi-label">Canary Verification</div>
        <div class="kpi-value" style="color: var(--success)">
          {{ adminStore.opsOverview.canariesPassed }} / {{ adminStore.opsOverview.canariesTotal }} PASSED
        </div>
        <div class="kpi-meta">Zero-downtime alias swap gate</div>
      </div>
      <div class="card">
        <div class="kpi-label">Webhook Outbox / DLQ</div>
        <div class="kpi-value">
          {{ adminStore.opsOverview.outboxPendingCount }} <span class="text-sm text-muted">pending</span> ·
          <span :style="{ color: adminStore.opsOverview.outboxDeadLetterCount > 0 ? 'var(--danger)' : 'var(--success)' }">
            {{ adminStore.opsOverview.outboxDeadLetterCount }} DLQ
          </span>
        </div>
        <div class="kpi-meta">{{ adminStore.opsOverview.outboxProcessingCount }} in-flight via SKIP LOCKED</div>
      </div>
      <div class="card">
        <div class="kpi-label">Median Stage 1–2 Latency</div>
        <div class="kpi-value">{{ adminStore.opsOverview.medianStage12LatencyMs }}ms</div>
        <div class="kpi-meta">{{ adminStore.opsOverview.activeTenantsCount }} active tenants</div>
      </div>
    </div>

    <!-- AI Drift & Guardrail Telemetry Gauges -->
    <div class="grid-2">
      <div class="card stack-md">
        <div class="card-header" style="margin-bottom: 0">
          <h2 class="card-title flex-row"><Activity :size="17" /> Shadow-Mode AI Override & Citation Drift</h2>
        </div>

        <div>
          <div class="flex-between text-sm" style="margin-bottom: 6px">
            <span class="font-semibold">Human Override Rate on AI Recommendations</span>
            <span class="mono font-bold">{{ adminStore.opsOverview.shadowModeOverrideRatePct.toFixed(1) }}% <span class="text-xs text-muted">(target &lt; 5.0%)</span></span>
          </div>
          <div class="progress-track">
            <div
              class="progress-fill"
              :class="adminStore.opsOverview.shadowModeOverrideRatePct > 5 ? 'danger' : 'success'"
              :style="{ width: `${Math.min(100, adminStore.opsOverview.shadowModeOverrideRatePct * 10)}%` }"
            ></div>
          </div>
        </div>

        <div>
          <div class="flex-between text-sm" style="margin-bottom: 6px">
            <span class="font-semibold">Citation Verifier Fail-Closed Rate</span>
            <span class="mono font-bold">{{ adminStore.opsOverview.citationFailureRatePct.toFixed(1) }}% <span class="text-xs text-muted">(target &lt; 1.0%)</span></span>
          </div>
          <div class="progress-track">
            <div
              class="progress-fill"
              :class="adminStore.opsOverview.citationFailureRatePct > 1 ? 'warning' : 'success'"
              :style="{ width: `${Math.min(100, adminStore.opsOverview.citationFailureRatePct * 20)}%` }"
            ></div>
          </div>
        </div>

        <div class="banner banner-info text-xs">
          <ShieldCheck :size="16" style="flex-shrink: 0" />
          <span>Every CitationVerifier failure deterministically escalates to <code>ESCALATED_L2</code> (`RULE_00`) and logs to `triage_agent_runs`.</span>
        </div>
      </div>

      <!-- 5/5 Canary Smoke Suite Table -->
      <div class="card">
        <div class="card-header">
          <h2 class="card-title flex-row"><Database :size="17" /> Pre-Swap OpenSanctions Canary Suite</h2>
          <span class="pill pill-auto-cleared">
            <Layers :size="12" />
            5/5 Verified
          </span>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>Canary Check</th>
                <th>Query</th>
                <th>Latency</th>
                <th>Status</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="c in adminStore.opsOverview.canaries" :key="c.name">
                <td class="font-semibold text-sm">{{ c.name }}</td>
                <td class="mono text-xs">{{ c.query }}</td>
                <td class="mono text-xs text-muted">{{ c.latencyMs }}ms</td>
                <td>
                  <span class="pill" :class="c.passed ? 'pill-auto-cleared' : 'pill-danger'">
                    <CheckCircle2 :size="12" />
                    {{ c.passed ? 'PASS' : 'FAIL' }}
                  </span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>
  </div>
</template>
