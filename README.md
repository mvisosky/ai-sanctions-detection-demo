# Sanctions & Denied-Party Screening SaaS Platform

A plugin-first, AI-assisted **Sanctions & Denied-Party Screening SaaS** built on **Java 25 (Virtual Threads & `StructuredTaskScope`)**, **Spring Boot**, **OpenSearch**, **PostgreSQL 17**, **RocksDB**, **LangChain4j (Gemini `gemini-2.5-pro`)**, **LangGraph4j**, and **Vue 3**.

---

## Architecture & Module Map

| Module | Responsibility |
| :--- | :--- |
| `sanctions-domain` | Pure Java 25 records, value objects, enums, and SPI port contracts (`KeyManagementPort`, `IpGeoPort`, `CorporateRegistryPort`, `FulfillmentHoldPort`, `WhitelistPort`). |
| `sanctions-persistence` | Flyway `V001`–`V011` migrations, monthly range-partitioned append-only audit tables (`screening_events`, `triage_agent_runs`, `case_dispositions`, `platform_admin_audit_events`) protected by `prevent_audit_mutation()` triggers (`42501`) and `REVOKE`, PostgreSQL RLS, `LocalDevKeyManagementAdapter` (`AES-256-GCM` envelope encryption), and Spring `JdbcClient` repositories. |
| `sanctions-etl-indexer` | Two-pass FollowTheMoney streaming NDJSON ingestion (`MappingIterator`) + embedded RocksDB side tables (`cf_sanctions`, `cf_identifications`, `cf_ownership`, `cf_directorships`), ICU4J `Any-Latin; Latin-ASCII` transliteration, corporate designator stripping, `strong_names` vs `weak_aliases` separation, OpenSearch strict schema (`icu_folding`, `double_metaphone`, `edge_ngram`/`ngram`), 5 canary checks, atomic `_aliases` swap, and delta whitelist invalidation. |
| `sanctions-etl-job` | Standalone Spring Boot CLI runner (`--manifest-path`, `--ftm-path`, `--dry-run`) isolating ETL I/O from latency-critical screening pods. |
| `sanctions-screening-engine` | Stage 0 local MaxMind MMDB IP geo & sanctioned-territory blocker (`Crimea`, `Donetsk`, `Luhansk`, `IR`, `KP`, `CU`) + Tier-1 transshipment hub detector (`AE`, `TR`, `KZ`, `HK`, `AM`, `KG`); Stage 1 OpenSearch recall (`size: 75`); Stage 2 Java 25 `DeterministicScoringEngine` (Hard Unique ID `1.00`, weighted JW/TSR/DoubleMetaphone, contextual deltas, corroborated `weakAlias` `0.86` floor). |
| `sanctions-triage-agent` | Fail-closed LangGraph4j `StateGraph`, Java 25 `StructuredTaskScope` (10s deadline) parallel enrichment gateway, LangChain4j Gemini `@AiService` (`gemini-2.5-pro`, `temperature = 0.0`, SHA-256 prompt registry, `<untrusted_buyer_data>` isolation), deterministic Jackson/JsonPath `CitationVerifier`, pure deterministic `PolicyGate` (`RULE_00`–`RULE_99`), parameterized JUnit 5 adversarial guardrail suite (`ADV-01`–`ADV-10`), and `@Tag("llm-eval")` nightly harness. |
| `sanctions-connectors/connector-shopify` | Raw-body `OncePerRequestFilter` HMAC-SHA256 verification (`401`), App Bridge v4 JWT validation, GraphQL `fulfillmentOrderHold` (`handle: "sanctions-check-v1"`) & `fulfillmentOrderReleaseHold`, Shopify Flow trigger, GDPR webhooks (preserving OFAC 10-year recordkeeping under 31 CFR § 501.601 / GDPR Art. 17(3)(b)), and Shopify Billing API recurring + idempotent usage overages. |
| `sanctions-connectors/connector-shipping` | Phase 2 SPI adapters & webhook parsers for ShipStation, EasyPost, WooCommerce, BigCommerce, Zapier, and Make. |
| `sanctions-connectors/connector-b2b-erp` | Phase 3 B2B adapters (NetSuite, Salesforce, HubSpot), OFAC 50% Rule transitive ownership evaluator, 7-digit Vessel IMO validator, and Apache PDFBox Commercial Invoice / Bill of Lading party extractor. |
| `sanctions-api-app` | Spring Boot runtime (`spring.threads.virtual.enabled=true`): multi-tenant Auth & Federation (dynamic per-tenant OIDC SSO + Home Realm Discovery, Shopify Session Token JWT, Passwordless Magic Link, **Self-Signup** with corporate domain-collision guard & trial caps, Scoped M2M API Keys), `SKIP LOCKED` transactional outbox worker, Merchant Case Review / Screening / Policy / Audit Export APIs, and Platform Admin Console APIs. |
| `sanctions-ui` | Co-located **Vue 3 + TypeScript + Vite** SPA supporting 3 runtime shells: Shopify Embedded Mode, Standalone Merchant/B2B Portal (`/login`, `/signup`, `/cases`, `/screen`, `/policies`, `/whitelist`, `/settings`), and Platform Admin Console (`/admin`, `/admin/tenants`, `/admin/tenants/:id/sso`). |

---

## Quick Start (Java 25 + Maven Devcontainer)

### 1. Build & Run Full Backend Test Suite (12 Maven Modules)
```bash
docker compose build devcontainer
docker compose run --rm devcontainer mvn test -B
```

### 2. Run PostgreSQL 17 Immutability, Partitioning & RLS Integration Tests
```bash
docker compose run --rm devcontainer mvn test -B -pl sanctions-persistence -Dtest=AuditImmutabilityAndPartitionIT
```

### 3. Build & Test Vue 3 UI (`sanctions-ui`)
```bash
docker compose run --rm -w /workspace/sanctions-ui devcontainer sh -c "npm install && npm test -- --run && npm run build"
```

### 4. Start Local Infrastructure Stack (PostgreSQL 17, OpenSearch 2.19 + ICU/Phonetic, Dex OIDC)
```bash
docker compose up -d postgres opensearch dex
```

### 5. Run Nightly Live Gemini Evaluation Harness (`@Tag("llm-eval")`)
```bash
GEMINI_API_KEY="<your-key>" docker compose run --rm -e GEMINI_API_KEY devcontainer \
  mvn test -B -pl sanctions-triage-agent -Dgroups=llm-eval -Dtest=GeminiLlmEvalHarnessTest
```
