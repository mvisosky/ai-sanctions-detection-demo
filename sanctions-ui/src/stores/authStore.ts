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
  const isDemoMode = computed(() => apiClient.demoFallbackActive || session.value?.authMethod === 'DEMO');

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

  async function sendMagicLink(email: string): Promise<string> {
    loading.value = true;
    error.value = null;
    try {
      const res = await apiClient.requestMagicLink(email);
      return res.message;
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
          authMethod: 'MAGIC_LINK',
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

  function signOut() {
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
    refreshShellContext,
    toggleTheme,
    discoverEmail,
    sendMagicLink,
    submitSelfSignup,
    signInDemo,
    signOut,
  };
});
