<script setup lang="ts">
import { computed } from 'vue';

const props = defineProps<{
  label: string;
  score: number;
  weight?: string;
}>();

const pct = computed(() => Math.round(Math.max(0, Math.min(1, props.score)) * 100));
const tone = computed(() => {
  if (props.score >= 0.9) return 'danger';
  if (props.score >= 0.8) return 'warning';
  return 'success';
});
</script>

<template>
  <div class="score-bar-row">
    <div class="flex-between text-xs" style="margin-bottom: 4px">
      <span class="font-semibold">
        {{ label }}
        <span v-if="weight" class="text-muted">({{ weight }})</span>
      </span>
      <span class="mono font-bold">{{ (score * 100).toFixed(1) }}%</span>
    </div>
    <div class="progress-track">
      <div class="progress-fill" :class="tone" :style="{ width: `${pct}%` }"></div>
    </div>
  </div>
</template>

<style scoped>
.score-bar-row {
  margin-bottom: 8px;
}
</style>
