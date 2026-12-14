---
description: Core architecture, devcontainer build rules, compliance invariants, and workflow conventions for the Sanctions & Denied-Party Screening SaaS repository.
---

# AGENTS.md — Sanctions & Denied-Party Screening SaaS

This repository implements a **multi-tenant, plugin-first, AI-assisted Sanctions & Denied-Party Screening SaaS** built on **Java 25**, **Spring Boot 3.5**, **PostgreSQL 17**, **OpenSearch 2.19**, **RocksDB**, **LangChain4j (Gemini 4 Hydrogen / `gemini-4-hydrogen`)**, **LangGraph4j**, and **Vue 3**.

---

## 1. Devcontainer-First Toolchain Rule (Mandatory)

- **Always run Maven and Node/Vitest builds inside the Java 25 devcontainer** (`.devcontainer/Dockerfile`, service `devcontainer` in `docker-compose.yml`). Do **not** rely on host `mvn` or host JDK installations.
- Java 25 preview features (`--enable-preview` for JEP 505 `StructuredTaskScope`) are configured in the root `pom.xml` (`maven-compiler-plugin`, `maven-surefire-plugin`, `maven-failsafe-plugin`).
- On Windows PowerShell, quote Maven `-D` properties containing dots (e.g., `'-Dsurefire.failIfNoSpecifiedTests=false'`).

### Standard Verification Commands

```powershell
# Full 13-module backend unit + adversarial guardrail suite
docker compose run --rm devcontainer mvn test -B

# Real OpenSearch 2.19 Testcontainers IT (ETL schema, bulk index, 8 canaries, Stage 1 recall, Stage 2 name matching)
docker compose run --rm devcontainer mvn test -B -pl sanctions-screening-engine -am '-Dtest=NameMatchingRecallIT' '-Dsurefire.failIfNoSpecifiedTests=false'

# PostgreSQL 17 Testcontainers IT (Flyway V001–V011, partitioning, 42501 immutability, RLS, SKIP LOCKED)
docker compose run --rm devcontainer mvn test -B -pl sanctions-persistence -am '-Dtest=AuditImmutabilityAndPartitionIT' '-Dsurefire.failIfNoSpecifiedTests=false'

# Vue 3 SPA unit tests + TypeScript check + production build
docker compose run --rm -w /workspace/sanctions-ui devcontainer sh -c "npm test -- --run && npm run build"

# Nightly / manual live Gemini evaluation harness (@Tag("llm-eval"), excluded from default mvn test)
docker compose run --rm -e GEMINI_API_KEY devcontainer mvn test -B -pl sanctions-triage-agent -am '-Dgroups=llm-eval' '-Dtest=GeminiLlmEvalHarnessTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

---

## 2. Module Boundaries & Architecture Rules

| Module | Allowed Dependencies & Strict Boundaries |
| :--- | :--- |
| `sanctions-domain` | **Zero Spring / JDBC / HTTP / LLM dependencies.** Pure Java 25 `record`s, enums, value objects, and SPI interfaces (`KeyManagementPort`, `IpGeoPort`, `CorporateRegistryPort`, `FulfillmentHoldPort`, `WhitelistPort`, `NameEmbeddingPort`). Records stored in `TriageAgentState` **must** implement `java.io.Serializable` for LangGraph4j state cloning. |
| `sanctions-name-matching` | **Zero Spring / JDBC / HTTP dependencies.** Shared name analysis used identically by the ETL and the screening engine: `ScriptAwareRomanizer`, `SpellingVariantFolder`, `PhoneticKeyEncoder`, `NameLexicon` (resource dictionaries under `name-matching/`), `NameAnalyzer`, `NameSearchKeys`, `TokenAlignmentScorer`, local `OnnxNameEmbeddingAdapter`. Any change to rules or dictionaries must bump `NameMatchingRuleset.VERSION`. |
| `sanctions-persistence` | Flyway `V001`–`V011`, Spring `JdbcClient` (no JPA/Hibernate on audit tables), `EnvelopeCryptoService` + `LocalDevKeyManagementAdapter` (`@Profile("!cloud-kms")`), `RlsSessionBinder`. |
| `sanctions-etl-indexer` & `sanctions-etl-job` | Streaming Jackson `MappingIterator` + embedded RocksDB (`AutoCloseable`), ICU4J transliteration, OpenSearch index lifecycle & atomic `_aliases` swap. Never load full FtM NDJSON files into heap. |
| `sanctions-screening-engine` | Stage 0 local MaxMind MMDB IP geo + sanctioned territory blocker, Stage 1 OpenSearch recall (`size: 75`), Stage 2 `DeterministicScoringEngine`. Name keys and name scoring come from `sanctions-name-matching`; do not re-implement normalization here. `DeterministicScoringEngine.normalizeNameForScoring` feeds persisted whitelist fingerprints and must not change. |
| `sanctions-triage-agent` | LangGraph4j `StateGraph`, Java 25 `StructuredTaskScope` (10s deadline) parallel enrichment, LangChain4j Gemini `@AiService`, deterministic `CitationVerifier`, pure deterministic `PolicyGate`. |
| `sanctions-connectors/*` | `connector-shopify` (Phase 1), `connector-shipping` (Phase 2), `connector-b2b-erp` (Phase 3: 50% Rule, IMO check-digit, PDFBox invoice extraction). |
| `sanctions-api-app` | Spring Boot runtime (`spring.threads.virtual.enabled=true`), multi-tenant auth federation (per-tenant OIDC SSO + Home Realm Discovery, Shopify App Bridge JWT, self-signup, Magic Link, M2M API keys), `SKIP LOCKED` outbox worker, Merchant & Platform Admin REST APIs. |
| `sanctions-ui` | Co-located Vue 3 + TypeScript + Vite SPA serving Shopify Embedded Mode, Standalone Merchant/B2B Portal (`/login`, `/signup`, `/cases`, `/screen`, `/policies`, `/whitelist`, `/settings`), and Platform Admin Console (`/admin/*`). |

---

## 3. Non-Negotiable Compliance & Safety Invariants

Never break or bypass these invariants without explicit user sign-off:

1. **Non-Destructive Fulfillment Holds Only:** Flagged orders **must** receive a Fulfillment Hold (e.g., Shopify `fulfillmentOrderHold` with `handle: "sanctions-check-v1"`). **Never** auto-refund flagged orders (violates OFAC strict-liability blocking rules). Release holds strictly by exact persisted hold ID.
2. **Immutable Audit Trail (OFAC 10-Year Recordkeeping — 31 CFR § 501.601):**
   - `screening_events`, `triage_agent_runs`, `case_dispositions`, and `platform_admin_audit_events` are strictly append-only, protected by `prevent_audit_mutation()` (`SQLSTATE 42501`) and `REVOKE UPDATE, DELETE, TRUNCATE`.
   - GDPR `customers/redact` and `shop/redact` webhooks may purge operational/cache/connector tables, but **must preserve immutable compliance audit records** under GDPR Art. 17(3)(b).
   - Human dispositions require a non-blank rationale of at least 10 characters and must record `overrode_ai_recommendation`.
3. **Fail-Closed AI Triage Guardrails:**
   - Default merchant mode is **Suggest-Only** (`autoClearEnabled = false`, `shadowModeEnabled = true`). Trial tenants cannot enable `autoClearEnabled`.
   - All buyer-controlled inputs must be escaped and wrapped inside `<untrusted_buyer_data>...</untrusted_buyer_data>` via `UntrustedDataXmlSanitizer`.
   - Every LLM citation must pass deterministic `CitationVerifier` (`toolCallId` exists & `OK`, valid `sourceJsonPath`, verbatim `exactSourceExcerpt`, `confidenceScore` in `[0.0, 1.0]`, contradiction required to clear, `hardExclusion == true` restricted strictly to `DATE_OF_BIRTH`, `CORPORATE_REGISTRY`, or `ENTITY_TYPE`). Any error fails closed to `ESCALATED_L2` (`RULE_00`).
   - `TIER_1_STRICT` sanctions (`RULE_01`), `HIGH` transshipment risk / sanctioned territories (`RULE_02`), and high-value orders (`RULE_03`) **always** escalate to `ESCALATED_L2` regardless of LLM output.
4. **Recall & Alias Isolation:**
   - `weak_aliases` must remain `index: false` in OpenSearch and stripped from `get_sanction_entity` primary triage fields. Uncorroborated weak aliases are never allowed to trigger alerts.
   - Derived name-search fields (`name_variants`, `name_keys`, `name_phonetic_keys`, `name_vectors`) are built from strong-name sources only (`EntityNormalizer.rawStrongNames`), never from `weakAlias`. They live outside `SanctionedEntityDocument`, are excluded from `content_hash` (so they never invalidate whitelist entries), and must not be returned by `get_sanction_entity`.
   - Nickname, phonetic, semantic and fuzzy name channels apply to strong names only. A name score with no anchored distinctive word stays capped (`sanctions.matching.soft-only-cap`).
   - Name evidence (`CandidateMatch.nameEvidence`) contains buyer-controlled tokens: never interpolate it into an LLM prompt without `UntrustedDataXmlSanitizer`.
   - Screened names must never be sent to an external service for embedding; `NameEmbeddingPort` implementations run locally.
   - Physical OpenSearch index swaps (`sanctions_entities_live`) must abort if any of the 8 canary smoke queries fail.
5. **Multi-Tenant Security & Self-Signup Guardrails:**
   - Every tenant-scoped DB query must scope by `merchant_id` AND bind PostgreSQL RLS via `RlsSessionBinder` (`SET LOCAL app.current_merchant_id`).
   - Standalone self-signup (`POST /api/v1/auth/signup`) must enforce the **corporate domain-collision guard** against `tenant_verified_domains`: if `sso_enforced = true`, redirect to corporate OIDC SSO rather than creating a shadow tenant.
   - Storefront OAuth tokens, PCD payloads, and tenant OIDC `client_secret` values must be encrypted at rest via `EnvelopeCryptoService` (`KeyManagementPort`). Never log raw webhook bodies, PII, or decrypted secrets.
6. **WireMock / JDK `HttpClient` Testing Note:**
   - When testing Spring `RestClient` against WireMock over plaintext `http://localhost`, configure `JdkClientHttpRequestFactory` with `HttpClient.Version.HTTP_1_1` to avoid HTTP/2 (`h2c`) `RST_STREAM` cancellations.

---

## 4. Workspace Agent Skills

Specialized step-by-step runbooks live under `.agents/skills/` and load automatically on demand:

- **`devcontainer-verify`**: Building and running Java 25 Maven tests, Testcontainers PostgreSQL ITs, and Vue 3 builds inside the devcontainer.
- **`sanctions-prompt-triage-safety`**: Editing triage prompts (`sanctions-triage-v1.txt`), LangGraph4j/LangChain4j Gemini synthesis, `CitationVerifier`, `PolicyGate`, `ADV-01`–`ADV-10` adversarial tests, and `@Tag("llm-eval")` runs.
- **`flyway-audit-migration`**: Authoring Flyway migrations, monthly audit partitions, immutability triggers, RLS policies, and `JdbcClient` repositories.
- **`opensanctions-etl-screening`**: Modifying two-pass RocksDB FtM ETL, OpenSearch analyzers/canaries/alias swaps, local MaxMind MMDB/territory rules, and Stage 2 deterministic scoring.
- **`add-platform-connector`**: Implementing storefront, shipping, automation, or B2B ERP/CRM connectors, webhook HMAC/outbox pipelines, and matching Vue 3 UI cards.
