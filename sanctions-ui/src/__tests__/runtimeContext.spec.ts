import { describe, it, expect, vi } from 'vitest';
import { detectRuntimeShell, getShopifySessionToken } from '@/shell/runtimeContext';

describe('runtimeContext shell detection', () => {
  it('detects SHOPIFY_EMBEDDED when ?host= query parameter is present', () => {
    const ctx = detectRuntimeShell({
      location: { pathname: '/cases', search: '?host=YWRtaW4uc2hvcGlmeS5jb20&shop=demo.myshopify.com' },
    });

    expect(ctx.mode).toBe('SHOPIFY_EMBEDDED');
    expect(ctx.isEmbeddedShopify).toBe(true);
    expect(ctx.isPlatformAdmin).toBe(false);
    expect(ctx.isStandaloneWeb).toBe(false);
    expect(ctx.shopifyHost).toBe('YWRtaW4uc2hvcGlmeS5jb20');
    expect(ctx.shopifyShop).toBe('demo.myshopify.com');
  });

  it('detects SHOPIFY_EMBEDDED when window.shopify App Bridge v4 is injected', async () => {
    const mockIdToken = vi.fn().mockResolvedValue('eyJhbGciOiJIUzI1NiJ9.shopify.token');
    const mockWin = {
      location: { pathname: '/cases', search: '' },
      shopify: { idToken: mockIdToken, config: { shop: 'nordic.myshopify.com' } },
    };

    const ctx = detectRuntimeShell(mockWin);
    expect(ctx.mode).toBe('SHOPIFY_EMBEDDED');
    expect(ctx.isEmbeddedShopify).toBe(true);

    const token = await getShopifySessionToken(mockWin);
    expect(token).toBe('eyJhbGciOiJIUzI1NiJ9.shopify.token');
    expect(mockIdToken).toHaveBeenCalledOnce();
  });

  it('detects PLATFORM_ADMIN for /admin and /admin/* routes', () => {
    const rootAdmin = detectRuntimeShell({
      location: { pathname: '/admin', search: '' },
    });
    expect(rootAdmin.mode).toBe('PLATFORM_ADMIN');
    expect(rootAdmin.isPlatformAdmin).toBe(true);

    const nestedAdmin = detectRuntimeShell({
      location: { pathname: '/admin/tenants/123/sso', search: '?host=ignored-in-admin' },
    });
    expect(nestedAdmin.mode).toBe('PLATFORM_ADMIN');
    expect(nestedAdmin.isPlatformAdmin).toBe(true);
    expect(nestedAdmin.isEmbeddedShopify).toBe(false);
  });

  it('defaults to STANDALONE_WEB for standard merchant routes without Shopify bridge', async () => {
    const mockWin = {
      location: { pathname: '/cases', search: '' },
    };
    const ctx = detectRuntimeShell(mockWin);

    expect(ctx.mode).toBe('STANDALONE_WEB');
    expect(ctx.isStandaloneWeb).toBe(true);
    expect(ctx.isEmbeddedShopify).toBe(false);
    expect(ctx.isPlatformAdmin).toBe(false);
    expect(await getShopifySessionToken(mockWin)).toBeNull();
  });
});
