---
name: add-platform-connector
description: >-
  Implement or extend an e-commerce, shipping, automation, or B2B ERP/CRM connector (Shopify,
  ShipStation, EasyPost, WooCommerce, BigCommerce, Zapier, Make, NetSuite, Salesforce, HubSpot),
  webhook ingress/outbox handling, and matching Vue 3 UI integration. Use whenever adding or
  updating connectors in sanctions-connectors/, sanctions-api-app/, or sanctions-ui/.
---

# Platform Connector Implementation Runbook

All third-party storefront, shipping, and ERP integrations plug into the core screening & triage engine through shared SPI ports in `sanctions-domain` and `sanctions-connectors/`.

## 1. Backend Connector Checklist

1. **Choose Module:**
   - Shopify App Store wedge → `sanctions-connectors/connector-shopify`
   - Shipping / E-Commerce / No-Code (ShipStation, EasyPost, WooCommerce, BigCommerce, Zapier, Make) → `sanctions-connectors/connector-shipping`
   - B2B ERP / CRM / Maritime / Trade Docs (NetSuite, Salesforce, HubSpot) → `sanctions-connectors/connector-b2b-erp`
2. **Implement Domain Ports:**
   - Implement `FulfillmentHoldPort` (`applyHold`, `releaseHold`). Use a non-destructive hold handle/tag (e.g., `sanctions-check-v1`) so holds never collide with 3PL/fraud apps. **Never implement automatic refunds.** Release holds strictly using the persisted `externalHoldId`.
   - Implement `WebhookScreeningParser` to normalize inbound platform payloads into canonical `ScreeningRequest` (minimizing PII/PCD to screening-essential fields only).
3. **Webhook Security & Fast-ACK Outbox:**
   - Verify platform webhook signatures against exact cached raw request bytes using constant-time `MessageDigest.isEqual` (`401 Unauthorized` on failure).
   - Enqueue into `webhook_outbox` with `UNIQUE (connector_type, external_webhook_id)` via `WebhookOutboxRepository.enqueueIdempotent(...)` and return `200 OK` immediately (`< 500 ms`).
   - Encrypt any stored connector OAuth/API credentials via `EnvelopeCryptoService`.
4. **Spring Wiring:**
   - Register the new adapter bean in `SanctionsApiConfiguration` so `ShippingConnectorRegistry` auto-discovers both its `FulfillmentHoldPort` and `WebhookScreeningParser`.
   - Add the new `ConnectorType` enum value in `sanctions-domain` if not already present.

## 2. Frontend UI Integration (`sanctions-ui`)

- Add/update the connector metadata card in `sanctions-ui/src/views/merchant/SettingsBillingView.vue`, connector option in `SignupView.vue`, and TypeScript union types in `sanctions-ui/src/types/compliance.ts`.
- If the connector supports embedded iframe sessions (like Shopify App Bridge v4), extend `sanctions-ui/src/shell/runtimeContext.ts` and add a matching Spring Security session-token filter in `sanctions-api-app/src/main/java/com/sanctions/api/auth/`.

## 3. Testing & Verification

- Write unit + WireMock tests for webhook signature verification, payload parsing, hold placement/release, and API rate-limit/throttle backoff.
- **Important:** For WireMock tests over plaintext `http://localhost`, build Spring's `RestClient` with `new JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build())` to prevent HTTP/2 upgrade `RST_STREAM` failures.
- Run verification inside the devcontainer:
  ```powershell
  docker compose run --rm devcontainer mvn test -B -pl sanctions-connectors/connector-shopify,sanctions-connectors/connector-shipping,sanctions-connectors/connector-b2b-erp,sanctions-api-app -am '-Dsurefire.failIfNoSpecifiedTests=false'
  docker compose run --rm -w /workspace/sanctions-ui devcontainer sh -c "npm test -- --run && npm run build"
  ```
