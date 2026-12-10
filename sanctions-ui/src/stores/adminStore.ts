import { defineStore } from 'pinia';
import { ref } from 'vue';
import { apiClient } from '@/api/client';
import type {
  AdminOpsOverview,
  AdminTenantRecord,
  PricingTier,
  TenantOidcConfig,
  TenantRole,
  TenantStatus,
} from '@/types/compliance';

export const useAdminStore = defineStore('admin', () => {
  const opsOverview = ref<AdminOpsOverview | null>(null);
  const tenants = ref<AdminTenantRecord[]>([]);
  const activeOidcConfig = ref<TenantOidcConfig | null>(null);
  const loading = ref(false);
  const error = ref<string | null>(null);

  async function fetchOverview() {
    loading.value = true;
    error.value = null;
    try {
      opsOverview.value = await apiClient.getAdminOpsOverview();
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to load platform overview';
    } finally {
      loading.value = false;
    }
  }

  async function triggerDatasetRollback() {
    loading.value = true;
    try {
      opsOverview.value = await apiClient.rollbackDatasetVersion();
    } finally {
      loading.value = false;
    }
  }

  async function fetchTenants() {
    loading.value = true;
    error.value = null;
    try {
      tenants.value = await apiClient.listAdminTenants();
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Failed to load tenants';
    } finally {
      loading.value = false;
    }
  }

  async function onboardEnterpriseTenant(payload: {
    name: string;
    slug: string;
    pricingTier: PricingTier;
    adminEmail: string;
    primaryDomain: string;
    ssoEnforced: boolean;
  }) {
    loading.value = true;
    try {
      const created = await apiClient.createEnterpriseTenant(payload);
      tenants.value = [created, ...tenants.value.filter((t) => t.merchantId !== created.merchantId)];
      return created;
    } finally {
      loading.value = false;
    }
  }

  async function patchTenantStatus(merchantId: string, status: TenantStatus, trialScreeningLimit?: number) {
    const updated = await apiClient.updateTenantStatus(merchantId, status, trialScreeningLimit);
    const idx = tenants.value.findIndex((t) => t.merchantId === merchantId);
    if (idx >= 0) {
      tenants.value[idx] = updated;
    }
    return updated;
  }

  async function fetchTenantOidc(merchantId: string) {
    loading.value = true;
    try {
      activeOidcConfig.value = await apiClient.getTenantOidcConfig(merchantId);
      return activeOidcConfig.value;
    } finally {
      loading.value = false;
    }
  }

  async function saveTenantOidc(
    merchantId: string,
    payload: {
      displayName: string;
      issuerUri: string;
      clientId: string;
      clientSecret?: string;
      groupClaimName: string;
      groupRoleMap: Record<string, TenantRole>;
      ssoEnforced: boolean;
      enabled: boolean;
    }
  ) {
    loading.value = true;
    try {
      activeOidcConfig.value = await apiClient.saveTenantOidcConfig(merchantId, payload);
      return activeOidcConfig.value;
    } finally {
      loading.value = false;
    }
  }

  async function addDomain(merchantId: string, domain: string) {
    activeOidcConfig.value = await apiClient.addVerifiedDomain(merchantId, domain);
    return activeOidcConfig.value;
  }

  return {
    opsOverview,
    tenants,
    activeOidcConfig,
    loading,
    error,
    fetchOverview,
    triggerDatasetRollback,
    fetchTenants,
    onboardEnterpriseTenant,
    patchTenantStatus,
    fetchTenantOidc,
    saveTenantOidc,
    addDomain,
  };
});
