<script setup lang="ts">
import { computed, watch } from 'vue';
import { useRoute, useRouter, RouterLink } from 'vue-router';
import {
  ShieldAlert,
  Inbox,
  ScanSearch,
  SlidersHorizontal,
  CheckCircle2,
  Settings,
  Building2,
  Activity,
  Sun,
  Moon,
  LogOut,
  Layers,
  Store,
  Lock,
} from 'lucide-vue-next';
import { useAuthStore } from '@/stores/authStore';
import { useCasesStore } from '@/stores/casesStore';
import StatusPill from './StatusPill.vue';

const route = useRoute();
const router = useRouter();
const authStore = useAuthStore();
const casesStore = useCasesStore();

watch(
  () => route.path,
  (path) => {
    authStore.refreshShellContext(path);
  },
  { immediate: true }
);

const isEmbedded = computed(() => authStore.shell.isEmbeddedShopify);
const isAdminMode = computed(() => authStore.shell.isPlatformAdmin);

const merchantNav = [
  { to: '/cases', label: 'Held Orders Queue', icon: Inbox },
  { to: '/screen', label: 'Manual & PDF Screen', icon: ScanSearch },
  { to: '/policies', label: 'Policy & Auto-Clear', icon: SlidersHorizontal },
  { to: '/whitelist', label: 'Whitelist', icon: CheckCircle2 },
  { to: '/settings', label: 'Connectors & Billing', icon: Settings },
];

const adminNav = [
  { to: '/admin', label: 'Ops & Dataset Health', icon: Activity },
  { to: '/admin/tenants', label: 'Tenants & Onboarding', icon: Building2 },
];

function handleLogout() {
  authStore.signOut();
  router.push('/login');
}
</script>

<template>
  <div class="shell-layout" :class="{ 'shell-embedded': isEmbedded }">
    <!-- Sidebar (Hidden in Shopify Embedded Mode to fit cleanly inside Shopify Admin chrome) -->
    <aside v-if="!isEmbedded" class="sidebar">
      <div class="sidebar-brand">
        <div class="brand-icon">
          <ShieldAlert :size="20" />
        </div>
        <div>
          <div class="brand-name">SanctionsGuard</div>
          <div class="brand-sub">
            {{ isAdminMode ? 'Platform Admin Console' : 'Trade Compliance AI' }}
          </div>
        </div>
      </div>

      <nav class="sidebar-nav">
        <div class="nav-section-label">
          {{ isAdminMode ? 'Platform Operations' : 'Compliance Workspace' }}
        </div>
        <RouterLink
          v-for="item in isAdminMode ? adminNav : merchantNav"
          :key="item.to"
          :to="item.to"
          class="nav-item"
          :class="{ active: route.path === item.to || (item.to !== '/admin' && route.path.startsWith(item.to + '/')) }"
        >
          <component :is="item.icon" :size="17" />
          <span>{{ item.label }}</span>
          <span
            v-if="item.to === '/cases' && casesStore.openCasesCount > 0"
            class="nav-badge"
          >
            {{ casesStore.openCasesCount }}
          </span>
        </RouterLink>

        <div class="nav-divider"></div>

        <div class="nav-section-label">Switch Shell Mode</div>
        <RouterLink v-if="!isAdminMode && authStore.isPlatformAdminUser" to="/admin" class="nav-item">
          <Lock :size="16" />
          <span>Platform Admin Console</span>
        </RouterLink>
        <RouterLink v-if="isAdminMode" to="/cases" class="nav-item">
          <Layers :size="16" />
          <span>Merchant Workspace</span>
        </RouterLink>
        <RouterLink to="/login" class="nav-item">
          <LogOut :size="16" />
          <span>SSO / Login Screen</span>
        </RouterLink>
        <RouterLink to="/signup" class="nav-item">
          <Store :size="16" />
          <span>Self-Signup Flow</span>
        </RouterLink>
      </nav>

      <div class="sidebar-footer">
        <div v-if="authStore.session" class="user-card">
          <div class="user-name">{{ authStore.session.displayName }}</div>
          <div class="user-meta">{{ authStore.session.merchantName }}</div>
          <div class="flex-row" style="margin-top: 6px">
            <StatusPill :value="authStore.session.tenantStatus" />
          </div>
        </div>
        <div class="flex-between" style="margin-top: 10px">
          <button type="button" class="btn btn-sm btn-ghost sidebar-btn" @click="authStore.toggleTheme()">
            <Sun v-if="authStore.theme === 'dark'" :size="14" />
            <Moon v-else :size="14" />
            <span>{{ authStore.theme === 'dark' ? 'Light' : 'Dark' }}</span>
          </button>
          <button type="button" class="btn btn-sm btn-ghost sidebar-btn" @click="handleLogout">
            <LogOut :size="14" />
            <span>Sign out</span>
          </button>
        </div>
      </div>
    </aside>

    <!-- Main Workspace Column -->
    <div class="main-col">
      <!-- Compact Top Bar (acts as full navigation bar in Shopify Embedded Mode) -->
      <header class="topbar">
        <div class="flex-row flex-wrap">
          <span class="pill" :class="isEmbedded ? 'pill-auto-cleared' : isAdminMode ? 'pill-escalated' : 'pill-info'">
            {{ isEmbedded ? 'SHOPIFY EMBEDDED APP' : isAdminMode ? 'PLATFORM ADMIN' : 'STANDALONE WEB' }}
          </span>
          <span v-if="authStore.isDemoMode" class="pill pill-shadow-mode">
            DEMO / OFFLINE FALLBACK · <RouterLink to="/signup" style="color: inherit; text-decoration: underline">Sign up for Live API</RouterLink>
          </span>
          <span v-else class="pill pill-auto-cleared">
            LIVE API CONNECTED
          </span>
          <nav v-if="isEmbedded" class="embedded-nav">
            <RouterLink
              v-for="item in merchantNav"
              :key="item.to"
              :to="item.to"
              class="embedded-link"
              :class="{ active: route.path.startsWith(item.to) }"
            >
              {{ item.label }}
            </RouterLink>
          </nav>
        </div>

        <div class="flex-row">
          <span v-if="authStore.session?.tenantStatus === 'TRIAL_ACTIVE'" class="pill pill-warning">
            7-Day Trial · {{ authStore.session.trialRemaining ?? 50 }}/{{ authStore.session.trialLimit ?? 50 }} left
          </span>
          <button
            v-if="isEmbedded"
            type="button"
            class="btn btn-sm btn-secondary"
            @click="authStore.toggleTheme()"
          >
            <Sun v-if="authStore.theme === 'dark'" :size="14" />
            <Moon v-else :size="14" />
          </button>
        </div>
      </header>

      <main class="main-content">
        <slot />
      </main>
    </div>
  </div>
</template>

<style scoped>
.shell-layout {
  display: flex;
  min-height: 100vh;
}

.shell-embedded {
  display: block;
}

.sidebar {
  width: 256px;
  flex-shrink: 0;
  background: var(--bg-sidebar);
  color: var(--text-sidebar);
  display: flex;
  flex-direction: column;
  padding: 18px 14px;
  border-right: 1px solid rgba(255, 255, 255, 0.06);
}

.sidebar-brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 8px 18px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.08);
  margin-bottom: 14px;
}

.brand-icon {
  width: 36px;
  height: 36px;
  border-radius: 9px;
  background: linear-gradient(135deg, #4f46e5, #6366f1);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.brand-name {
  font-weight: 700;
  font-size: 15px;
  color: #fff;
}

.brand-sub {
  font-size: 11px;
  color: #94a3b8;
}

.sidebar-nav {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.nav-section-label {
  font-size: 10.5px;
  text-transform: uppercase;
  letter-spacing: 0.06em;
  color: #64748b;
  font-weight: 700;
  padding: 8px 10px 4px;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 10px;
  border-radius: var(--radius-sm);
  color: var(--text-sidebar);
  font-size: 13.5px;
  font-weight: 500;
  text-decoration: none;
  transition: background-color 0.14s ease, color 0.14s ease;
}

.nav-item:hover {
  background: var(--bg-sidebar-hover);
  color: #ffffff;
  text-decoration: none;
}

.nav-item.active {
  background: var(--bg-sidebar-active);
  color: var(--text-sidebar-active);
  font-weight: 600;
}

.nav-badge {
  margin-left: auto;
  background: #4f46e5;
  color: #fff;
  font-size: 11px;
  font-weight: 700;
  padding: 1px 7px;
  border-radius: 9999px;
}

.nav-divider {
  height: 1px;
  background: rgba(255, 255, 255, 0.08);
  margin: 12px 0;
}

.sidebar-footer {
  border-top: 1px solid rgba(255, 255, 255, 0.08);
  padding-top: 12px;
}

.user-card {
  padding: 8px 10px;
  border-radius: var(--radius-sm);
  background: rgba(255, 255, 255, 0.04);
}

.user-name {
  font-size: 13px;
  font-weight: 600;
  color: #f8fafc;
}

.user-meta {
  font-size: 11.5px;
  color: #94a3b8;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sidebar-btn {
  color: #cbd5e1;
}

.sidebar-btn:hover {
  background: rgba(255, 255, 255, 0.08);
  color: #fff;
}

.main-col {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.topbar {
  background: var(--bg-surface);
  border-bottom: 1px solid var(--border-subtle);
  padding: 10px 24px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.embedded-nav {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-left: 8px;
}

.embedded-link {
  padding: 5px 10px;
  border-radius: var(--radius-sm);
  font-size: 13px;
  font-weight: 600;
  color: var(--text-secondary);
}

.embedded-link.active {
  background: var(--brand-soft);
  color: var(--brand-primary);
}

.main-content {
  padding: 24px;
  max-width: 1380px;
  width: 100%;
  margin: 0 auto;
}
</style>
