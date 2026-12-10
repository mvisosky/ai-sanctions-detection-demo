import { describe, it, expect, beforeEach, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createRouter, createMemoryHistory } from 'vue-router';
import SignupView from '@/views/auth/SignupView.vue';

function createTestRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/signup', component: SignupView },
      { path: '/login', component: { template: '<div>Login</div>' } },
      { path: '/cases', component: { template: '<div>Cases</div>' } },
    ],
  });
}

describe('SignupView — Self-Signup & Corporate Domain-Collision Guard', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    // Simulate offline/demo backend fallback cleanly
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')));
  });

  it('blocks shadow-tenant creation and displays Corporate SSO redirect banner for sso_enforced domains', async () => {
    const router = createTestRouter();
    await router.push('/signup');
    await router.isReady();

    const wrapper = mount(SignupView, {
      global: { plugins: [createPinia(), router] },
    });

    expect(wrapper.get('[data-testid="trial-badge"]').text()).toContain('7-Day Free Trial');

    await wrapper.get('#org-name').setValue('Acme Shadow Workspace');
    await wrapper.get('#signup-email').setValue('newbie@acmeglobal.com');
    await wrapper.get('form').trigger('submit.prevent');
    await flushPromises();

    const banner = wrapper.find('[data-testid="sso-collision-banner"]');
    expect(banner.exists()).toBe(true);
    expect(banner.text()).toContain('Corporate SSO Required');
    expect(banner.text()).toContain('Acme Global Logistics Corp');
    expect(wrapper.find('[data-testid="quickstart-checklist"]').exists()).toBe(false);

    await wrapper.get('[data-testid="redirect-corporate-sso-btn"]').trigger('click');
    await flushPromises();
    expect(router.currentRoute.value.path).toBe('/login');
  });

  it('provisions a 7-day trial workspace and displays post-signup quickstart checklist for SMB/B2B domains', async () => {
    const router = createTestRouter();
    await router.push('/signup');
    await router.isReady();

    const wrapper = mount(SignupView, {
      global: { plugins: [createPinia(), router] },
    });

    await wrapper.get('#org-name').setValue('Fjord Industrial Parts AB');
    await wrapper.get('#signup-email').setValue('founder@fjordparts.se');
    await wrapper.get('#connector-select').setValue('NETSUITE');
    await wrapper.get('form').trigger('submit.prevent');
    await flushPromises();

    expect(wrapper.find('[data-testid="sso-collision-banner"]').exists()).toBe(false);
    const checklist = wrapper.find('[data-testid="quickstart-checklist"]');
    expect(checklist.exists()).toBe(true);
    expect(checklist.text()).toContain('Fjord Industrial Parts AB');
    expect(checklist.text()).toContain('50 screenings / 7 days');
  });
});
