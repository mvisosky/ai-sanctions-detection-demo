<script setup lang="ts">
import type { CitedEvidence } from '@/types/compliance';
import { ShieldCheck, FileCode2, Ban } from 'lucide-vue-next';

defineProps<{
  evidence: CitedEvidence;
}>();
</script>

<template>
  <div class="citation-card" data-testid="citation-pill">
    <div class="flex-between flex-wrap" style="margin-bottom: 6px">
      <div class="flex-row flex-wrap">
        <span class="pill pill-info">
          <FileCode2 :size="12" />
          {{ evidence.attribute }}
        </span>
        <span v-if="evidence.hardExclusion" class="pill pill-auto-cleared" data-testid="hard-exclusion-badge">
          <ShieldCheck :size="12" />
          HARD EXCLUSION
        </span>
        <span v-else-if="evidence.contradictsSanctionMatch" class="pill pill-fast-track">
          CONTRADICTS MATCH
        </span>
        <span v-else class="pill pill-warning">
          <Ban :size="12" />
          CORROBORATES RISK
        </span>
      </div>
      <div class="flex-row text-xs mono text-muted">
        <span class="citation-meta" data-testid="citation-tool-call-id">{{ evidence.toolCallId }}</span>
        <span>·</span>
        <span class="citation-meta" data-testid="citation-json-path">{{ evidence.sourceJsonPath }}</span>
      </div>
    </div>

    <div class="citation-compare">
      <div>
        <span class="text-xs text-muted">Buyer Value:</span>
        <div class="font-semibold">{{ evidence.buyerValue }}</div>
      </div>
      <div>
        <span class="text-xs text-muted">Sanction Source Value:</span>
        <div class="font-semibold">{{ evidence.sanctionValue }}</div>
      </div>
    </div>

    <div class="citation-excerpt mono text-xs" data-testid="citation-excerpt">
      <span class="text-muted">Verbatim excerpt:</span>
      <code>"{{ evidence.exactSourceExcerpt }}"</code>
    </div>
  </div>
</template>

<style scoped>
.citation-card {
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  border-radius: var(--radius-sm);
  padding: 10px 12px;
}

.citation-compare {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin-bottom: 8px;
  font-size: 13px;
}

.citation-excerpt {
  padding: 6px 8px;
  border-radius: 4px;
  background: var(--bg-surface);
  border: 1px dashed var(--border-strong);
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.citation-meta {
  background: var(--bg-surface);
  padding: 1px 6px;
  border-radius: 4px;
  border: 1px solid var(--border-subtle);
}
</style>
