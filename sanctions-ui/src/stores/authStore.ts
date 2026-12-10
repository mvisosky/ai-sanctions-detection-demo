import { defineStore } from 'pinia';
import { ref, computed } from 'vue';
import { apiClient } from '@/api/client';
import { DEMO_SESSION } from '@/api/mockData';
import { detectRuntimeShell, type RuntimeShellContext } from '@/shell/runtimeContext';
import type {
  DomainDiscoveryResponse,
  SelfSignupRequest,
  SelfSignupResponse,
  UserSession,
} from '@/types/compliance';

export const useAuthStore = defineStore('auth', () => {
  const session = ref<UserSession | null>(structuredClone(DEMO_SESSION));
  const theme = ref<'light' | 'dark'>('light');
  const shell = ref<RuntimeShellContext>(detectRuntimeShell());
  const discoveryResult = ref<DomainDiscoveryResponse | null>(null);
  const lastSignupResult = ref<SelfSignupResponse | null>(null);
  const loading = ref(false);
  const error = ref<string | null>(null);

  const isAuthenticated = computed(() => session.value !== null);
  const isPlatformAdminUser = computed(() => Boolean(session.value?.platformRole));
  const isDemoMode = computed(() => apiClient.demoFallbackActive.value || session.value?.authMethod === 'DEMO');

  async function hydrateSession(): Promise<boolean> {
    const principal = await apiClient.getCurrentPrincipal();
    if (!principal || !principal.tenantId) {
      return false;
    }
    const email = principal.email || 'user@sanctionsguard.local';
    const tenantRole = (principal.tenantRoles?.[0] as UserSession['tenantRole']) || 'TENANT_ADMIN';
    const platformRole = principal.platformRoles?.[0] as UserSession['platformRole'] | undefined;
    session.value = {
      userId: principal.userId,
      email,
      displayName: email.split('@')[0],
      merchantId: principal.tenantId,
      merchantName: session.value?.merchantId === principal.tenantId ? session.value.merchantName : `Workspace ${principal.tenantId.slice(0, 8)}`,
      tenantRole,
      platformRole,
      authMethod: (principal.authMethod as UserSession['authMethod']) || 'MAGIC_LINK',
      onboardingSource: session.value?.onboardingSource || 'SELF_SIGNUP',
      tenantStatus: session.value?.tenantStatus || 'TRIAL_ACTIVE',
      trialRemaining: session.value?.trialRemaining,
      trialLimit: session.value?.trialLimit,
    };
    return true;
  }

  function refreshShellContext(pathname?: string) {
    if (pathname) {
      shell.value = detectRuntimeShell({
        location: { pathname, search: window.location.search },
        shopify: window.shopify,
      });
    } else {
      shell.value = detectRuntimeShell();
    }
  }

  function toggleTheme() {
    theme.value = theme.value === 'light' ? 'dark' : 'light';
    if (typeof document !== 'undefined') {
      document.documentElement.setAttribute('data-theme', theme.value);
    }
  }

  async function discoverEmail(email: string): Promise<DomainDiscoveryResponse> {
    loading.value = true;
    error.value = null;
    try {
      const res = await apiClient.discoverHomeRealm(email);
      discoveryResult.value = res;
      return res;
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Discovery failed';
      throw e;
    } finally {
      loading.value = false;
    }
  }

  async function sendMagicLink(email: string): Promise<{ message: string; devToken?: string }> {
    loading.value = true;
    error.value = null;
    try {
      const res = await apiClient.requestMagicLink(email);
      return { message: res.message, devToken: res.devToken };
    } finally {
      loading.value = false;
    }
  }

  async function verifyMagicLink(token: string): Promise<boolean> {
    loading.value = true;
    error.value = null;
    try {
      const res = await apiClient.verifyMagicLink(token);
      if (!res || !res.authenticated || !res.principal) {
        return false;
      }
      const p = res.principal;
      if (!p.tenantId) {
        error.value = 'No workspace is linked to this email yet. Create a workspace via Self-Signup first.';
        return false;
      }
      session.value = {
        userId: p.userId,
        email: p.email,
        displayName: p.email.split('@')[0],
        merchantId: p.tenantId,
        merchantName: `Workspace ${p.tenantId.slice(0, 8)}`,
        tenantRole: (p.tenantRoles?.[0] as UserSession['tenantRole']) || 'TENANT_ADMIN',
        platformRole: p.platformRoles?.[0] as UserSession['platformRole'] | undefined,
        authMethod: 'MAGIC_LINK',
        onboardingSource: 'SELF_SIGNUP',
        tenantStatus: 'ACTIVE',
      };
      return true;
    } finally {
      loading.value = false;
    }
  }

  async function submitSelfSignup(payload: SelfSignupRequest): Promise<SelfSignupResponse> {
    loading.value = true;
    error.value = null;
    try {
      const res = await apiClient.selfSignup(payload);
      lastSignupResult.value = res;
      if (res.status === 'CREATED' && res.merchantId) {
        session.value = {
          userId: `usr-${Date.now().toString(36)}`,
          email: payload.workEmail.trim().toLowerCase(),
          displayName: payload.workEmail.split('@')[0],
          merchantId: res.merchantId,
          merchantName: res.organizationName || payload.organizationName,
          tenantRole: 'TENANT_ADMIN',
          authMethod: apiClient.demoFallbackActive.value ? 'DEMO' : 'MAGIC_LINK',
          onboardingSource: 'SELF_SIGNUP',
          tenantStatus: 'TRIAL_ACTIVE',
          trialRemaining: res.trialScreeningLimit ?? 50,
          trialLimit: res.trialScreeningLimit ?? 50,
        };
      }
      return res;
    } catch (e) {
      error.value = e instanceof Error ? e.message : 'Self-signup failed';
      throw e;
    } finally {
      loading.value = false;
    }
  }

  function signInDemo(email?: string) {
    session.value = {
      ...structuredClone(DEMO_SESSION),
      email: email?.trim() || DEMO_SESSION.email,
    };
  }

  async function signOut() {
    await apiClient.logout();
    session.value = null;
    discoveryResult.value = null;
  }

  return {
    session,
    theme,
    shell,
    discoveryResult,
    lastSignupResult,
    loading,
    error,
    isAuthenticated,
    isPlatformAdminUser,
    isDemoMode,
    hydrateSession,
    refreshShellContext,
    toggleTheme,
    discoverEmail,
    sendMagicLink,
    verifyMagicLink,
    submitSelfSignup,
    signInDemo,
    signOut,
  };
});
