import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router';

export const routes: RouteRecordRaw[] = [
  { path: '/', redirect: '/cases' },
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/auth/LoginView.vue'),
    meta: { layout: 'auth' },
  },
  {
    path: '/signup',
    name: 'signup',
    component: () => import('@/views/auth/SignupView.vue'),
    meta: { layout: 'auth' },
  },
  {
    path: '/cases',
    name: 'cases',
    component: () => import('@/views/merchant/CasesQueueView.vue'),
  },
  {
    path: '/cases/:id',
    name: 'case-detail',
    component: () => import('@/views/merchant/CaseDetailView.vue'),
  },
  {
    path: '/screen',
    name: 'manual-screen',
    component: () => import('@/views/merchant/ManualScreenView.vue'),
  },
  {
    path: '/policies',
    name: 'policies',
    component: () => import('@/views/merchant/PoliciesView.vue'),
  },
  {
    path: '/whitelist',
    name: 'whitelist',
    component: () => import('@/views/merchant/WhitelistView.vue'),
  },
  {
    path: '/settings',
    name: 'settings',
    component: () => import('@/views/merchant/SettingsBillingView.vue'),
  },
  {
    path: '/admin',
    name: 'admin-overview',
    component: () => import('@/views/admin/AdminOverviewView.vue'),
  },
  {
    path: '/admin/tenants',
    name: 'admin-tenants',
    component: () => import('@/views/admin/AdminTenantsView.vue'),
  },
  {
    path: '/admin/tenants/:id/sso',
    name: 'admin-tenant-sso',
    component: () => import('@/views/admin/AdminTenantSsoView.vue'),
  },
];

export const router = createRouter({
  history: createWebHistory(),
  routes,
});

export default router;
