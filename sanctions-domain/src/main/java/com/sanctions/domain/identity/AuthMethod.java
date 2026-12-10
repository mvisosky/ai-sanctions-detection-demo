package com.sanctions.domain.identity;

public enum AuthMethod {
    OIDC_SSO,
    SHOPIFY_SESSION_TOKEN,
    MAGIC_LINK,
    PASSKEY,
    SOCIAL_OIDC,
    API_KEY,
    PLATFORM_OIDC
}
