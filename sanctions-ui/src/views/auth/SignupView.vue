<script setup lang="ts">
import { ref } from 'vue';
import { useRouter, RouterLink } from 'vue-router';
import {
  ShieldAlert,
  Sparkles,
  Building2,
  CheckCircle2,
  ArrowRight,
  AlertTriangle,
} from 'lucide-vue-next';
import { useAuthStore } from '@/stores/authStore';
import type { ConnectorType, SelfSignupResponse } from '@/types/compliance';

const router = useRouter();
const authStore = useAuthStore();

const organizationName = ref('');
const workEmail = ref('');
const primaryConnector = ref<ConnectorType>('SHOPIFY');
const signupResponse = ref<SelfSignupResponse | null>(null);
const validationError = ref<string | null>(null);

const connectors: Array<{ value: ConnectorType; label: string }> = [
  { value: 'SHOPIFY', label: 'Shopify Storefront (Phase 1)' },
  { value: 'SHIPSTATION', label: 'ShipStation (Shipping)' },
  { value: 'WOOCOMMERCE', label: 'WooCommerce' },
  { value: 'BIGCOMMERCE', label: 'BigCommerce' },
  { value: 'NETSUITE', label: 'Oracle NetSuite (B2B ERP)' },
  { value: 'SALESFORCE', label: 'Salesforce CRM' },
  { value: 'DIRECT_API', label: 'Direct REST / Webhook API' },
];

const quickstartSteps = ref([
  { id: 'connect', title: 'Connect your storefront or ERP webhook', done: false, route: '/settings' },
  { id: 'screen', title: 'Run your first ad-hoc party or PDF invoice screen', done: false, route: '/screen' },
  { id: 'policy', title: 'Verify Suggest-Only / Shadow Mode compliance policy', done: false, route: '/policies' },
  { id: 'cases', title: 'Inspect the Held Orders queue & AI citation dossier', done: false, route: '/cases' },
]);

async function handleSignup() {
  validationError.value = null;
  signupResponse.value = null;

  if (organizationName.value.trim().length < 2) {
    validationError.value = 'Please enter your organization name.';
    return;
  }
  if (!workEmail.value.includes('@')) {
    validationError.value = 'Please enter a valid work email.';
    return;
  }

  signupResponse.value = await authStore.submitSelfSignup({
    organizationName: organizationName.value.trim(),
    workEmail: workEmail.value.trim(),
    primaryConnector: primaryConnector.value,
  });
}

function goToCorporateSso() {
  router.push('/login');
}

function openWorkspace(path = '/cases') {
  router.push(path);
}
</script>

<template>
  <div class="auth-page">
    <div class="signup-card card">
      <div class="flex-between flex-wrap" style="margin-bottom: 18px">
        <div class="flex-row">
          <div class="auth-logo">
            <ShieldAlert :size="22" />
          </div>
          <div>
            <h1 class="page-title" style="font-size: 20px">Create your SanctionsGuard Workspace</h1>
            <p class="page-subtitle">Self-service SMB & B2B onboarding in under 60 seconds.</p>
          </div>
        </div>
        <span class="pill pill-shadow-mode" data-testid="trial-badge">
          <Sparkles :size="12" />
          7-Day Free Trial · 50 Screenings
        </span>
      </div>

      <!-- Corporate Domain-Collision Guard Banner -->
      <div
        v-if="signupResponse?.status === 'CORPORATE_SSO_REQUIRED'"
        class="banner banner-warning"
        style="margin-bottom: 18px"
        data-testid="sso-collision-banner"
      >
        <AlertTriangle :size="20" style="flex-shrink: 0; margin-top: 2px" />
        <div class="stack-sm" style="flex: 1">
          <div class="font-bold">
            Corporate SSO Required — {{ signupResponse.existingTenantName }}
          </div>
          <p style="margin: 0">{{ signupResponse.message }}</p>
          <div class="flex-row flex-wrap" style="margin-top: 4px">
            <button
              type="button"
              class="btn btn-primary btn-sm"
              data-testid="redirect-corporate-sso-btn"
              @click="goToCorporateSso"
            >
              <Building2 :size="14" />
              <span>Sign in with {{ signupResponse.ssoProviderName || 'Corporate SSO' }}</span>
            </button>
          </div>
        </div>
      </div>

      <!-- Post-Signup Quickstart Checklist -->
      <div v-if="signupResponse?.status === 'CREATED'" class="stack-md" data-testid="quickstart-checklist">
        <div class="banner banner-success">
          <CheckCircle2 :size="18" style="flex-shrink: 0; margin-top: 2px" />
          <div>
            <div class="font-bold">Workspace "{{ signupResponse.organizationName }}" is ready!</div>
            <div class="text-sm">{{ signupResponse.message }}</div>
          </div>
        </div>

        <div class="card" style="background: var(--bg-subtle)">
          <div class="flex-between" style="margin-bottom: 10px">
            <h2 class="card-title">Post-Signup Quickstart Checklist</h2>
            <span class="pill pill-info">
              Trial Quota: {{ signupResponse.trialScreeningLimit }} screenings / {{ signupResponse.trialDays }} days
            </span>
          </div>
          <div class="stack-sm">
            <div
              v-for="step in quickstartSteps"
              :key="step.id"
              class="quickstart-row"
            >
              <label class="flex-row" style="cursor: pointer">
                <input v-model="step.done" type="checkbox" />
                <span :class="{ 'line-through text-muted': step.done }">{{ step.title }}</span>
              </label>
              <button type="button" class="btn btn-sm btn-secondary" @click="openWorkspace(step.route)">
                Open →
              </button>
            </div>
          </div>
        </div>

        <button type="button" class="btn btn-primary" @click="openWorkspace('/cases')">
          <span>Enter Compliance Workspace</span>
          <ArrowRight :size="15" />
        </button>
      </div>

      <!-- Self-Signup Form -->
      <form v-else class="stack-sm" @submit.prevent="handleSignup">
        <div class="field">
          <label class="field-label" for="org-name">Organization / Store Name</label>
          <input
            id="org-name"
            v-model="organizationName"
            type="text"
            class="input"
            placeholder="e.g. Harborlight Marine Supply LLC"
            required
          />
        </div>

        <div class="field">
          <label class="field-label" for="signup-email">Work Email</label>
          <input
            id="signup-email"
            v-model="workEmail"
            type="email"
            class="input"
            placeholder="you@company.com"
            required
          />
          <span class="field-hint">
            Corporate domains with SSO enforced (e.g. <code>@acmeglobal.com</code>) automatically route to your enterprise IdP to prevent shadow tenants.
          </span>
        </div>

        <div class="field">
          <label class="field-label" for="connector-select">Primary Connector</label>
          <select id="connector-select" v-model="primaryConnector" class="select">
            <option v-for="c in connectors" :key="c.value" :value="c.value">
              {{ c.label }}
            </option>
          </select>
        </div>

        <div class="banner banner-info" style="margin-bottom: 10px">
          <div class="text-sm">
            <strong>Safe Compliance Defaults:</strong> New workspaces start in <strong>Suggest-Only / Shadow Mode</strong> (0.88 match threshold, zero autonomous releases) until your team opts in.
          </div>
        </div>

        <div v-if="validationError" class="banner banner-danger">{{ validationError }}</div>

        <button type="submit" class="btn btn-primary" :disabled="authStore.loading" data-testid="signup-submit-btn">
          <span>Create Free Trial Workspace</span>
          <ArrowRight :size="15" />
        </button>
      </form>

      <div class="auth-footer">
        <span class="text-muted text-sm">Already have an account or enterprise SSO?</span>
        <RouterLink to="/login" class="font-semibold text-sm">Sign in →</RouterLink>
      </div>
    </div>
  </div>
</template>

<style scoped>
.auth-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: radial-gradient(circle at top left, var(--brand-soft), transparent 45%), var(--bg-app);
}

.signup-card {
  width: 100%;
  max-width: 580px;
  padding: 28px;
}

.auth-logo {
  width: 42px;
  height: 42px;
  border-radius: 10px;
  background: linear-gradient(135deg, #4f46e5, #6366f1);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.quickstart-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 9px 11px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-sm);
}

.line-through {
  text-decoration: line-through;
}

.auth-footer {
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
}
</style>
