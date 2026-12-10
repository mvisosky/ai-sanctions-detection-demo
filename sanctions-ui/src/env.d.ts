/// <reference types="vite/client" />

declare module '*.vue' {
  import type { DefineComponent } from 'vue';
  const component: DefineComponent<object, object, unknown>;
  export default component;
}

interface ShopifyAppBridge {
  idToken(): Promise<string>;
  config?: {
    shop?: string;
    host?: string;
    apiKey?: string;
  };
  toast?: {
    show(message: string, options?: { isError?: boolean; duration?: number }): void;
  };
}

declare global {
  interface Window {
    shopify?: ShopifyAppBridge;
  }
}

export {};
