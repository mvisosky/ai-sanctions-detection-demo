import { defineStore } from 'pinia';
import { ref, computed } from 'vue';
import { apiClient } from '@/api/client';
import type {
  ComplianceCase,
  DispositionDecision,
  MerchantPolicyConfig,
  WhitelistEntry,
} from '@/types/compliance';

export const useCasesStore = defineStore('cases', () => {
  const cases = ref<ComplianceCase[]>([]);
  const activeCase = ref<ComplianceCase | null>(null);
  const policy = ref<MerchantPolicyConfig | null>(null);
  const whitelist = ref<WhitelistEntry[]>([]);
  const loading = ref(false);
  const error = ref<string | null>(null);

  const openCasesCount = computed(() => cases.value.filter((c) => c.status === 'OPEN').length);
  const escalatedCount = computed(
    () => cases.value.filter((c) => c.status === 'OPEN' && c.triageState === 'ESCALATED_L2').length
  );
  const fastTrackCount = computed(
    () => cases.value.filter((c) => c.status === 'OPEN' && c.triageState === 'HUMAN_REVIEW_FAST_TRACK').length
  );

  async function fetchCases() {
    loading.value = true;
    error.value = null;
    try {
      cases.value = await apiClient.listCases();
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to load cases';
    } finally {
      loading.value = false;
    }
  }

  async function fetchCase(caseId: string) {
    loading.value = true;
    error.value = null;
    try {
      activeCase.value = await apiClient.getCaseById(caseId);
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to load case detail';
    } finally {
      loading.value = false;
    }
  }

  async function submitDisposition(
    caseId: string,
    decision: DispositionDecision,
    rationale: string,
    actorEmail: string
  ) {
    loading.value = true;
    error.value = null;
    try {
      const { updatedCase } = await apiClient.submitDisposition(caseId, {
        decision,
        rationale,
        actorEmail,
      });
      activeCase.value = updatedCase;
      const idx = cases.value.findIndex((c) => c.caseId === caseId);
      if (idx >= 0) {
        cases.value[idx] = updatedCase;
      }
      return updatedCase;
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Disposition failed';
      throw e;
    } finally {
      loading.value = false;
    }
  }

  async function fetchPolicy() {
    policy.value = await apiClient.getPolicy();
    return policy.value;
  }

  async function savePolicy(updated: MerchantPolicyConfig) {
    policy.value = await apiClient.updatePolicy(updated);
    return policy.value;
  }

  async function fetchWhitelist() {
    whitelist.value = await apiClient.getWhitelist();
    return whitelist.value;
  }

  async function revokeWhitelist(whitelistId: string) {
    await apiClient.deleteWhitelistEntry(whitelistId);
    whitelist.value = whitelist.value.filter((w) => w.whitelistId !== whitelistId);
  }

  return {
    cases,
    activeCase,
    policy,
    whitelist,
    loading,
    error,
    openCasesCount,
    escalatedCount,
    fastTrackCount,
    fetchCases,
    fetchCase,
    submitDisposition,
    fetchPolicy,
    savePolicy,
    fetchWhitelist,
    revokeWhitelist,
  };
});
