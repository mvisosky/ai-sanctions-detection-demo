<script setup lang="ts">
import { computed, onMounted } from 'vue';
import { CheckCircle2, AlertTriangle, Trash2, ShieldCheck } from 'lucide-vue-next';
import { useCasesStore } from '@/stores/casesStore';

const casesStore = useCasesStore();

onMounted(() => {
  casesStore.fetchWhitelist();
});

const activeEntries = computed(() => casesStore.whitelist.filter((w) => !w.invalidatedAt));
const invalidatedEntries = computed(() => casesStore.whitelist.filter((w) => Boolean(w.invalidatedAt)));
</script>

<template>
  <div class="stack-lg">
    <div class="page-header">
      <div>
        <h1 class="page-title">Approved Counterparty Whitelist & Delta Invalidation</h1>
        <p class="page-subtitle">
          False-positive approvals remain valid only while the matched OpenSanctions entity's canonical SHA-256 content hash is unchanged. Any dataset delta automatically invalidates affected entries.
        </p>
      </div>
    </div>

    <!-- Delta-Invalidated Entries Highlight -->
    <div v-if="invalidatedEntries.length > 0" class="card" style="border-color: var(--warning-border)">
      <div class="card-header">
        <h2 class="card-title flex-row" style="color: var(--warning-text)">
          <AlertTriangle :size="18" />
          Delta-Invalidated Whitelist Entries ({{ invalidatedEntries.length }})
        </h2>
        <span class="pill pill-warning">RE-SCREENING REQUIRED ON NEXT ORDER</span>
      </div>

      <div class="stack-sm">
        <div v-for="entry in invalidatedEntries" :key="entry.whitelistId" class="invalidated-row">
          <div class="flex-between flex-wrap">
            <div>
              <span class="font-bold">{{ entry.partyName }}</span>
              <span class="mono text-xs text-muted"> ({{ entry.partyCountry }})</span>
              <span class="text-xs text-muted"> vs </span>
              <span class="font-semibold">{{ entry.matchedEntityCaption }}</span>
              <span class="mono text-xs text-muted"> [{{ entry.matchedCanonicalId }}]</span>
            </div>
            <span class="pill pill-danger mono text-xs">Original Dataset: {{ entry.datasetVersionId }}</span>
          </div>
          <div class="text-sm" style="color: var(--warning-text); margin-top: 6px">
            <strong>Invalidation Trigger:</strong> {{ entry.invalidationReason }}
          </div>
          <div class="text-xs text-muted mono" style="margin-top: 4px">
            Invalidated at {{ entry.invalidatedAt }} · Fingerprint {{ entry.partyFingerprintHash }}
          </div>
        </div>
      </div>
    </div>

    <!-- Active Whitelisted Counterparties -->
    <div class="card">
      <div class="card-header">
        <h2 class="card-title flex-row">
          <ShieldCheck :size="18" style="color: var(--success)" />
          Active Whitelisted Counterparties ({{ activeEntries.length }})
        </h2>
      </div>

      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>Counterparty</th>
              <th>Excluded Sanction Entity</th>
              <th>Dataset Version ID</th>
              <th>Approved By & Rationale</th>
              <th>Actions</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="entry in activeEntries" :key="entry.whitelistId">
              <td>
                <div class="font-bold">{{ entry.partyName }}</div>
                <div class="text-xs mono text-muted">{{ entry.partyCountry }} · {{ entry.partyFingerprintHash }}</div>
              </td>
              <td>
                <div class="font-semibold">{{ entry.matchedEntityCaption }}</div>
                <div class="text-xs mono text-muted">{{ entry.matchedCanonicalId }}</div>
              </td>
              <td>
                <span class="pill pill-auto-cleared mono text-xs">
                  <CheckCircle2 :size="12" />
                  {{ entry.datasetVersionId }}
                </span>
              </td>
              <td>
                <div class="text-sm">{{ entry.rationale }}</div>
                <div class="text-xs text-muted">{{ entry.approvedBy }} · {{ entry.createdAt.slice(0, 10) }}</div>
              </td>
              <td>
                <button
                  type="button"
                  class="btn btn-sm btn-secondary"
                  @click="casesStore.revokeWhitelist(entry.whitelistId)"
                >
                  <Trash2 :size="13" />
                  <span>Revoke</span>
                </button>
              </td>
            </tr>
            <tr v-if="activeEntries.length === 0">
              <td colspan="5" class="text-muted" style="text-align: center; padding: 24px">
                No active whitelist entries. Approve a false positive with "Release & Whitelist" to add one.
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<style scoped>
.invalidated-row {
  padding: 12px 14px;
  border-radius: var(--radius-sm);
  background: var(--warning-soft);
  border: 1px solid var(--warning-border);
}
</style>
