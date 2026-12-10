<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { useRouter } from 'vue-router';
import { Building2, Plus, KeyRound, ShieldAlert, X, CheckCircle2 } from 'lucide-vue-next';
import { useAdminStore } from '@/stores/adminStore';
import type { PricingTier, TenantStatus } from '@/types/compliance';
import StatusPill from '@/components/StatusPill.vue';

const router = useRouter();
const adminStore = useAdminStore();

const showWizard = ref(false);
const wizardName = ref('');
const wizardSlug = ref('');
const wizardTier = ref<PricingTier>('B2B_ENTERPRISE');
const wizardAdminEmail = ref('');
const wizardDomain = ref('');
const wizardSsoEnforced = ref(true);
const wizardNotice = ref<string | null>(null);

onMounted(() => {
  adminStore.fetchTenants();
});

function openWizard() {
  wizardNotice.value = null;
  showWizard.value = true;
}

async function submitWizard() {
  if (!wizardName.value.trim() || !wizardAdminEmail.value.trim()) return;
  const created = await adminStore.onboardEnterpriseTenant({
    name: wizardName.value.trim(),
    slug: wizardSlug.value.trim(),
    pricingTier: wizardTier.value,
    adminEmail: wizardAdminEmail.value.trim(),
    primaryDomain: wizardDomain.value.trim(),
    ssoEnforced: wizardSsoEnforced.value,
  });
  showWizard.value = false;
  wizardNotice.value = `Provisioned enterprise tenant "${created.name}" (${created.merchantId}) and logged to platform_admin_audit_events.`;
  wizardName.value = '';
  wizardSlug.value = '';
  wizardAdminEmail.value = '';
  wizardDomain.value = '';
}

async function handleStatusChange(merchantId: string, status: TenantStatus) {
  await adminStore.patchTenantStatus(merchantId, status);
}

async function increaseTrialQuota(merchantId: string, currentLimit: number) {
  await adminStore.patchTenantStatus(merchantId, 'TRIAL_ACTIVE', currentLimit + 50);
}
</script>

<template>
  <div class="stack-lg">
    <div class="page-header">
      <div>
        <h1 class="page-title">Multi-Tenant Directory & Enterprise Onboarding</h1>
        <p class="page-subtitle">
          Manage Shopify Installs, Self-Signup trials, and Admin-Provisioned Enterprise tenants, trial quotas, status controls, and federated OIDC SSO.
        </p>
      </div>
      <button type="button" class="btn btn-primary" data-testid="open-wizard-btn" @click="openWizard">
        <Plus :size="15" />
        <span>Onboard Enterprise Tenant</span>
      </button>
    </div>

    <div v-if="wizardNotice" class="banner banner-success" data-testid="wizard-success-banner">
      <CheckCircle2 :size="16" />
      <span>{{ wizardNotice }}</span>
    </div>

    <div class="card">
      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>Tenant / Slug</th>
              <th>Onboarding Source</th>
              <th>Status</th>
              <th>Pricing Tier & Usage</th>
              <th>Corporate SSO & Domains</th>
              <th>Controls</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="t in adminStore.tenants" :key="t.merchantId" data-testid="tenant-row">
              <td>
                <div class="font-bold flex-row" style="gap: 6px">
                  <Building2 :size="15" class="text-muted" />
                  <span>{{ t.name }}</span>
                </div>
                <div class="text-xs mono text-muted">{{ t.slug }} · {{ t.merchantId }}</div>
              </td>
              <td>
                <StatusPill :value="t.onboardingSource" />
              </td>
              <td>
                <StatusPill :value="t.status" />
              </td>
              <td>
                <div class="font-semibold text-sm">{{ t.pricingTier.replace(/_/g, ' ') }}</div>
                <div class="text-xs mono text-muted">
                  {{ t.usedScreenings.toLocaleString() }} used
                  <span v-if="t.status === 'TRIAL_ACTIVE'"> / {{ t.trialScreeningLimit }} trial cap</span>
                </div>
              </td>
              <td>
                <div class="flex-row flex-wrap" style="gap: 5px">
                  <span class="pill" :class="t.ssoEnforced ? 'pill-auto-cleared' : 'pill-neutral'">
                    {{ t.ssoEnforced ? 'SSO ENFORCED' : 'SSO OPTIONAL' }}
                  </span>
                  <span v-for="d in t.verifiedDomains" :key="d" class="pill pill-info mono text-xs">
                    {{ d }}
                  </span>
                </div>
              </td>
              <td>
                <div class="flex-row flex-wrap" style="gap: 6px">
                  <button
                    type="button"
                    class="btn btn-sm btn-secondary"
                    @click="router.push(`/admin/tenants/${t.merchantId}/sso`)"
                  >
                    <KeyRound :size="13" />
                    <span>OIDC SSO</span>
                  </button>
                  <button
                    v-if="t.status === 'TRIAL_ACTIVE'"
                    type="button"
                    class="btn btn-sm btn-secondary"
                    @click="increaseTrialQuota(t.merchantId, t.trialScreeningLimit)"
                  >
                    +50 Trial
                  </button>
                  <button
                    v-if="t.status !== 'ACTIVE'"
                    type="button"
                    class="btn btn-sm btn-success"
                    @click="handleStatusChange(t.merchantId, 'ACTIVE')"
                  >
                    Activate
                  </button>
                  <button
                    v-else
                    type="button"
                    class="btn btn-sm btn-danger"
                    @click="handleStatusChange(t.merchantId, 'SUSPENDED')"
                  >
                    Suspend
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- Enterprise Tenant Onboarding Wizard Modal -->
    <div v-if="showWizard" class="modal-backdrop" data-testid="onboarding-wizard-modal">
      <div class="modal-panel">
        <div class="flex-between" style="margin-bottom: 14px">
          <div class="flex-row">
            <ShieldAlert :size="19" style="color: var(--brand-primary)" />
            <h2 class="card-title" style="font-size: 17px">Enterprise Tenant Onboarding Wizard</h2>
          </div>
          <button type="button" class="btn btn-ghost btn-sm" @click="showWizard = false">
            <X :size="16" />
          </button>
        </div>

        <form class="stack-sm" @submit.prevent="submitWizard">
          <div class="field">
            <label class="field-label" for="wiz-name">Legal Organization Name</label>
            <input
              id="wiz-name"
              v-model="wizardName"
              class="input"
              placeholder="e.g. Global Maritime Freight AG"
              required
            />
          </div>

          <div class="grid-2">
            <div class="field">
              <label class="field-label" for="wiz-slug">Tenant Slug</label>
              <input id="wiz-slug" v-model="wizardSlug" class="input mono" placeholder="global-maritime" />
            </div>
            <div class="field">
              <label class="field-label" for="wiz-tier">Commercial Plan</label>
              <select id="wiz-tier" v-model="wizardTier" class="select">
                <option value="B2B_ENTERPRISE">B2B Enterprise ($999/mo · 25,000)</option>
                <option value="B2B_PRO">B2B Pro ($299/mo · 5,000)</option>
                <option value="SHOPIFY_SCALE">Shopify Scale ($199/mo · 2,000)</option>
              </select>
            </div>
          </div>

          <div class="grid-2">
            <div class="field">
              <label class="field-label" for="wiz-email">Initial Tenant Admin Email</label>
              <input
                id="wiz-email"
                v-model="wizardAdminEmail"
                type="email"
                class="input"
                placeholder="ciso@globalmaritime.com"
                required
              />
            </div>
            <div class="field">
              <label class="field-label" for="wiz-domain">Corporate Verified Domain</label>
              <input
                id="wiz-domain"
                v-model="wizardDomain"
                class="input mono"
                placeholder="globalmaritime.com"
              />
            </div>
          </div>

          <label class="flex-row" style="margin: 6px 0 12px; cursor: pointer">
            <input v-model="wizardSsoEnforced" type="checkbox" />
            <span class="text-sm font-semibold">
              Enforce Corporate OIDC SSO (prevents self-signup shadow tenants on verified domains)
            </span>
          </label>

          <div class="flex-between" style="margin-top: 8px">
            <button type="button" class="btn btn-secondary" @click="showWizard = false">Cancel</button>
            <button type="submit" class="btn btn-primary" data-testid="wizard-submit-btn">
              Provision Enterprise Tenant
            </button>
          </div>
        </form>
      </div>
    </div>
  </div>
</template>
