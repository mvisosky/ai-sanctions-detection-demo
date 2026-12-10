<script setup lang="ts">
import { ref } from 'vue';
import { useRouter, RouterLink } from 'vue-router';
import { ShieldAlert, Mail, KeyRound, Building2, ArrowRight, CheckCircle2, Globe } from 'lucide-vue-next';
import { useAuthStore } from '@/stores/authStore';
import type { DomainDiscoveryResponse } from '@/types/compliance';

const router = useRouter();
const authStore = useAuthStore();

const email = ref('');
const discovery = ref<DomainDiscoveryResponse | null>(null);
const magicLinkSentMessage = ref<string | null>(null);
const magicLinkDevToken = ref<string | null>(null);
const ssoRedirectNotice = ref<string | null>(null);
const errorMessage = ref<string | null>(null);

async function handleDiscover() {
  errorMessage.value = null;
  magicLinkSentMessage.value = null;
  magicLinkDevToken.value = null;
  ssoRedirectNotice.value = null;

  if (!email.value.trim() || !email.value.includes('@')) {
    errorMessage.value = 'Enter a valid work email address.';
    return;
  }

  try {
    discovery.value = await authStore.discoverEmail(email.value.trim());
  } catch (e) {
    errorMessage.value = e instanceof Error ? e.message : 'Unable to discover sign-in method.';
  }
}

function handleCorporateSsoRedirect() {
  if (!discovery.value?.authorizationUrl) return;
  ssoRedirectNotice.value = `Redirecting to ${discovery.value.providerDisplayName} (${discovery.value.authorizationUrl})...`;
  authStore.signInDemo(email.value);
  setTimeout(() => {
    router.push('/cases');
  }, 350);
}

async function handleMagicLink() {
  errorMessage.value = null;
  const res = await authStore.sendMagicLink(email.value.trim());
  magicLinkSentMessage.value = res.message;
  magicLinkDevToken.value = res.devToken ?? null;
}

async function handleVerifyMagicLink() {
  errorMessage.value = null;
  if (magicLinkDevToken.value) {
    const ok = await authStore.verifyMagicLink(magicLinkDevToken.value);
    if (ok) {
      ssoRedirectNotice.value = 'Authenticated against live API via Magic Link. Loading workspace...';
      router.push('/cases');
      return;
    }
    errorMessage.value = authStore.error || 'Unable to verify magic link. If this is a new email, create a workspace via Self-Signup first.';
    return;
  }
  handlePasswordlessDemoContinue('Magic Link Verification');
}

function handlePasswordlessDemoContinue(provider: string) {
  ssoRedirectNotice.value = `Authenticated via ${provider}. Loading workspace...`;
  authStore.signInDemo(email.value.trim());
  router.push('/cases');
}
</script>

<template>
  <div class="auth-page">
    <div class="auth-card card">
      <div class="auth-header">
        <div class="auth-logo">
          <ShieldAlert :size="24" />
        </div>
        <h1 class="page-title" style="font-size: 20px">Sign in to SanctionsGuard</h1>
        <p class="page-subtitle">
          Enter your work email for automatic Corporate SSO Home Realm Discovery or passwordless login.
        </p>
      </div>

      <form class="stack-md" @submit.prevent="handleDiscover">
        <div class="field" style="margin-bottom: 0">
          <label class="field-label" for="login-email">Work Email</label>
          <input
            id="login-email"
            v-model="email"
            type="email"
            class="input"
            placeholder="name@company.com"
            autocomplete="email"
            required
          />
          <span class="field-hint">
            Try <code>analyst@acmeglobal.com</code> (Enterprise Okta SSO) or <code>ops@harborlight.io</code> (Magic Link / Passkey).
          </span>
        </div>

        <div v-if="errorMessage" class="banner banner-danger">{{ errorMessage }}</div>

        <button type="submit" class="btn btn-primary" :disabled="authStore.loading" data-testid="discover-btn">
          <span>Continue with Email</span>
          <ArrowRight :size="15" />
        </button>
      </form>

      <!-- Discovery Result: Corporate OIDC SSO -->
      <div v-if="discovery && discovery.ssoRequired" class="discovery-box stack-md" data-testid="corporate-sso-panel">
        <div class="banner banner-info">
          <Building2 :size="18" style="flex-shrink: 0; margin-top: 2px" />
          <div>
            <div class="font-bold">Corporate SSO Detected — {{ discovery.tenantName }}</div>
            <div class="text-sm" style="margin-top: 2px">
              Domain <code>{{ discovery.domain }}</code> is federated via
              <strong>{{ discovery.providerDisplayName }}</strong>
              <span v-if="discovery.ssoEnforced"> (SSO Enforced)</span>.
            </div>
          </div>
        </div>
        <button
          type="button"
          class="btn btn-primary"
          data-testid="corporate-sso-redirect-btn"
          @click="handleCorporateSsoRedirect"
        >
          <Building2 :size="15" />
          <span>Continue to {{ discovery.providerDisplayName }}</span>
        </button>
      </div>

      <!-- Discovery Result: Passwordless / Social OIDC -->
      <div v-else-if="discovery && !discovery.ssoRequired" class="discovery-box stack-sm" data-testid="passwordless-panel">
        <div class="text-xs font-semibold text-muted" style="text-transform: uppercase; letter-spacing: 0.04em">
          Choose Sign-In Method for {{ discovery.email }}
        </div>

        <button type="button" class="btn btn-primary" data-testid="magic-link-btn" @click="handleMagicLink">
          <Mail :size="15" />
          <span>Send Passwordless Magic Link</span>
        </button>

        <button
          type="button"
          class="btn btn-secondary"
          data-testid="passkey-btn"
          @click="handlePasswordlessDemoContinue('WebAuthn Passkey')"
        >
          <KeyRound :size="15" />
          <span>Sign in with Passkey (WebAuthn)</span>
        </button>

        <div class="grid-2" style="gap: 8px; margin-top: 4px">
          <button
            type="button"
            class="btn btn-secondary"
            @click="handlePasswordlessDemoContinue('Google OIDC')"
          >
            <Globe :size="14" />
            <span>Google OIDC</span>
          </button>
          <button
            type="button"
            class="btn btn-secondary"
            @click="handlePasswordlessDemoContinue('Microsoft OIDC')"
          >
            <Globe :size="14" />
            <span>Microsoft OIDC</span>
          </button>
        </div>

        <div v-if="magicLinkSentMessage" class="banner banner-success" style="margin-top: 6px">
          <CheckCircle2 :size="16" style="flex-shrink: 0" />
          <div>
            <div>{{ magicLinkSentMessage }}</div>
            <button
              type="button"
              class="btn btn-sm btn-secondary"
              style="margin-top: 8px"
              @click="handleVerifyMagicLink"
            >
              {{ magicLinkDevToken ? 'Verify Magic Link & Sign In →' : 'Simulate Magic Link Click →' }}
            </button>
          </div>
        </div>
      </div>

      <div v-if="ssoRedirectNotice" class="banner banner-violet" style="margin-top: 12px">
        {{ ssoRedirectNotice }}
      </div>

      <div class="auth-footer">
        <span class="text-muted text-sm">New to SanctionsGuard?</span>
        <RouterLink to="/signup" class="font-semibold text-sm">Start a 7-day free trial →</RouterLink>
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
  background: radial-gradient(circle at top right, var(--brand-soft), transparent 45%), var(--bg-app);
}

.auth-card {
  width: 100%;
  max-width: 460px;
  padding: 28px;
}

.auth-header {
  text-align: center;
  margin-bottom: 22px;
}

.auth-logo {
  width: 46px;
  height: 46px;
  margin: 0 auto 12px;
  border-radius: 12px;
  background: linear-gradient(135deg, #4f46e5, #6366f1);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
}

.discovery-box {
  margin-top: 18px;
  padding-top: 18px;
  border-top: 1px solid var(--border-subtle);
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
