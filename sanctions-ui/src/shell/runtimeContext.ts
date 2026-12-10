import type { ShellMode } from '@/types/compliance';

export interface RuntimeShellContext {
  mode: ShellMode;
  isEmbeddedShopify: boolean;
  isPlatformAdmin: boolean;
  isStandaloneWeb: boolean;
  shopifyHost?: string;
  shopifyShop?: string;
  pathname: string;
}

export interface RuntimeLocationLike {
  pathname: string;
  search: string;
}

export interface RuntimeWindowLike {
  location: RuntimeLocationLike;
  shopify?: {
    idToken?: () => Promise<string>;
    config?: {
      shop?: string;
      host?: string;
    };
  };
}

/**
 * Deterministically detects which of the 3 runtime shell modes is active:
 * 1. PLATFORM_ADMIN: Path starts with `/admin`
 * 2. SHOPIFY_EMBEDDED: `?host=` query param present or `window.shopify` App Bridge v4 injected
 * 3. STANDALONE_WEB: Default B2B / SMB web app mode
 */
export function detectRuntimeShell(win: RuntimeWindowLike = window): RuntimeShellContext {
  const pathname = win.location?.pathname || '/';
  const search = win.location?.search || '';
  const params = new URLSearchParams(search);

  const hostParam = params.get('host') || win.shopify?.config?.host || undefined;
  const shopParam = params.get('shop') || win.shopify?.config?.shop || undefined;
  const hasShopifyBridge = Boolean(win.shopify && typeof win.shopify.idToken === 'function');
  const isPlatformAdmin = pathname === '/admin' || pathname.startsWith('/admin/');
  const isEmbeddedShopify = !isPlatformAdmin && (Boolean(hostParam) || hasShopifyBridge || params.get('embedded') === '1');

  let mode: ShellMode = 'STANDALONE_WEB';
  if (isPlatformAdmin) {
    mode = 'PLATFORM_ADMIN';
  } else if (isEmbeddedShopify) {
    mode = 'SHOPIFY_EMBEDDED';
  }

  return {
    mode,
    isEmbeddedShopify,
    isPlatformAdmin,
    isStandaloneWeb: mode === 'STANDALONE_WEB',
    shopifyHost: hostParam,
    shopifyShop: shopParam,
    pathname,
  };
}

/**
 * Obtains a Shopify App Bridge v4 Session Token (`idToken()`) when running embedded.
 * Returns null in standalone web or platform admin modes.
 */
export async function getShopifySessionToken(win: RuntimeWindowLike = window): Promise<string | null> {
  if (win.shopify && typeof win.shopify.idToken === 'function') {
    try {
      return await win.shopify.idToken();
    } catch {
      return null;
    }
  }
  return null;
}
