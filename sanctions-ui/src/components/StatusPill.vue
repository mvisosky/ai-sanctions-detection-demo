<script setup lang="ts">
import { computed } from 'vue';

const props = defineProps<{
  value: string;
  label?: string;
}>();

const pillClass = computed(() => {
  switch (props.value) {
    case 'TIER_1_STRICT':
      return 'pill-tier-1';
    case 'TIER_2_STANDARD':
      return 'pill-tier-2';
    case 'HIGH':
    case 'RISK_HIGH':
    case 'BLOCKED_TERRITORY':
    case 'HIT':
    case 'SUSPENDED':
      return 'pill-risk-high';
    case 'MEDIUM':
    case 'RISK_MEDIUM':
    case 'AWAITING_RFI':
    case 'REQUEST_RFI':
    case 'TRIAL_ACTIVE':
    case 'HELD':
      return 'pill-rfi';
    case 'ESCALATED_L2':
    case 'ESCALATE_L2':
    case 'CONFIRM_BLOCK':
      return 'pill-escalated';
    case 'AUTO_CLEARED':
    case 'WHITELIST_CLEARED':
    case 'RECOMMEND_CLEAR':
    case 'CLEAR':
    case 'LOW':
    case 'ACTIVE':
    case 'OK':
      return 'pill-auto-cleared';
    case 'HUMAN_REVIEW_FAST_TRACK':
    case 'SHOPIFY_INSTALL':
    case 'ADMIN_PROVISIONED':
      return 'pill-fast-track';
    case 'SHADOW_MODE':
    case 'SELF_SIGNUP':
    case 'PEP_WATCHLIST':
      return 'pill-shadow-mode';
    default:
      return 'pill-neutral';
  }
});

const displayLabel = computed(() => {
  if (props.label) return props.label;
  return props.value.replace(/_/g, ' ');
});
</script>

<template>
  <span class="pill" :class="pillClass">{{ displayLabel }}</span>
</template>
