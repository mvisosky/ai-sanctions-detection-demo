# Sanctions & Denied-Party Screening SaaS Platform

A plugin-first, AI-assisted **Sanctions & Denied-Party Screening SaaS** built on **Java 25 (Virtual Threads & `StructuredTaskScope`)**, **Spring Boot**, **OpenSearch**, **PostgreSQL 17**, **RocksDB**, **LangChain4j (Gemini 4 Hydrogen / `gemini-4-hydrogen`)**, **LangGraph4j**, and **Vue 3**.

> [!WARNING]
> **Local Development Reference Only:** This repository ships with local-dev KMS keys, default credentials, unauthenticated local OpenSearch, mock Dex OIDC, stubbed corporate registry data, and dev-only magic-link token responses. Review the [Security & Production Readiness Disclaimers](#security--production-readiness-disclaimers) before deploying outside localhost.

---

## System Architecture

```mermaid
flowchart TB
    subgraph Clients["Clients & Integrated Platforms"]
        UI["Vue 3 SPA (sanctions-ui): Shopify Embedded, Merchant Portal, Platform Admin"]
        ECOM["Storefronts & Shipping: Shopify, WooCommerce, BigCommerce, ShipStation, EasyPost, Zapier, Make"]
        ERP["B2B ERP, CRM & Trade Docs: NetSuite, Salesforce, HubSpot, PDF Invoices"]
    end

    subgraph Runtime["Online Runtime (sanctions-api-app - Java 25 Virtual Threads)"]
        AUTH["Auth & Multi-Tenant Federation (OIDC SSO, Shopify JWT, Self-Signup, Magic Link, M2M API Keys)"]
        CONN["Connectors & Webhook Ingress (HMAC Filter, SKIP LOCKED Outbox Worker, Fulfillment Hold)"]
        SCREEN["Two-Stage Screening Engine (Stage 0 Geo/Territory, Stage 1 Recall, Stage 2 Scoring)"]
        TRIAGE["L1 AI Triage Agent (LangGraph4j, StructuredTaskScope, CitationVerifier, PolicyGate)"]
    end

    subgraph ETL["Offline Sanctions Ingestion (sanctions-etl-job CLI)"]
        ETLJOB["Two-Pass FtM Streaming ETL (Jackson MappingIterator + ICU4J Normalizer)"]
        ROCKS["Embedded RocksDB (Ephemeral Per-Run Temp Dir: 4 LZ4 Column Families)"]
    end

    subgraph DataStores["Core Data & Local Infra"]
        OS[("OpenSearch 2.19 (sanctions_entities_live -> sanctions_entities_<ver>)")]
        PG[("PostgreSQL 17 (RLS, Outbox, Versions/Hashes/Ownership, Whitelists, Partitioned Immutable Audit)")]
        MMDB[("Local MaxMind GeoIP MMDB (IpGeoPort)")]
        KMS["Local Dev KMS / Cloud KMS (KeyManagementPort - AES-256-GCM)"]
    end

    subgraph External["External Services & Providers"]
        OPENSANC["OpenSanctions Feed (index.json + entities.ftm.json)"]
        GEMINI["Google Gemini API (gemini-4-hydrogen, Structured JSON Outputs)"]
        CORPREG["Corporate Registry / OpenCorporates (CorporateRegistryPort - Local Stub)"]
        IDP["Corporate IdP / Dex OIDC (SSO & Social Login)"]
    end

    UI --> AUTH
    UI --> CONN
    ECOM -->|"Webhooks / Holds / Billing"| CONN
    ERP -->|"Parties / Vessels / Invoices"| CONN

    AUTH --> IDP
    AUTH --> PG
    CONN --> PG
    CONN --> SCREEN
    CONN --> KMS

    SCREEN --> MMDB
    SCREEN -->|"Stage 1 Recall (size 75)"| OS
    SCREEN -->|"Whitelist & 50% Ownership"| PG
    SCREEN -->|"Flagged Alerts"| TRIAGE

    TRIAGE -->|"Entity & Context Enrichment"| OS
    TRIAGE -->|"Merchant History & Audit Persistence"| PG
    TRIAGE -->|"B2B Registry Check"| CORPREG
    TRIAGE -->|"Disposition Memo Synthesis"| GEMINI
    TRIAGE -->|"Auto-Clear Release / RFI"| CONN

    OPENSANC -->|"NDJSON Stream"| ETLJOB
    ETLJOB <-->|"Pass 1 Write / Pass 2 Prefix Join"| ROCKS
    ETLJOB -->|"Bulk Index, 8 Canaries, Atomic Alias Swap"| OS
    ETLJOB -->|"Versions, Content Hashes, Ownership Edges, Delta Whitelist Invalidation"| PG
```

### ETL Lifecycle: RocksDB, OpenSearch & PostgreSQL Population Order

```mermaid
sequenceDiagram
    autonumber
    participant Feed as OpenSanctions (index.json + entities.ftm.json)
    participant Job as sanctions-etl-job
    participant Rocks as Embedded RocksDB (Temp Dir)
    participant OS as OpenSearch 2.19
    participant PG as PostgreSQL 17

    Job->>Feed: Read index.json and compute deterministic dataset_version_id
    Job->>PG: Query active version & register new version as STAGING
    Job->>OS: Create physical index sanctions_entities_<ver> (refresh_interval=-1)

    Note over Job,Rocks: Pass 1 - Stream NDJSON edge records (bounded memory)
    Feed->>Job: Stream Sanction, Identification, Ownership, Directorship lines
    Job->>Rocks: Write prefix-keyed edges into 4 LZ4 column families

    Note over Job,PG: Pass 2 - Stream target entities & join side tables
    Feed->>Job: Stream Person, Company, Organization, LegalEntity, Vessel lines
    Job->>Rocks: Prefix-lookup sanctions, IDs, ownership, directorships
    Job->>OS: Bulk index normalized docs (2,000-doc batches, weak_aliases index=false)
    Job->>PG: Batch upsert sanction_entity_hashes & insert sanction_ownership_edges
    Job->>Rocks: Close & delete temporary RocksDB directory

    Note over Job,OS: Finalize, Canary Gate & Blue/Green Swap
    Job->>OS: Restore refresh_interval=1s, replicas, _forcemerge(max_num_segments=1)
    Job->>OS: Run 5 deterministic canary smoke queries (abort & mark FAILED if any fails)
    Job->>OS: Atomically swap sanctions_entities_live alias to sanctions_entities_<ver>

    Note over Job,PG: Atomic Activation & Delta Whitelist Invalidation
    Job->>PG: Activate new version (retire prior ACTIVE version)
    Job->>PG: Diff sanction_entity_hashes (prior vs new) & bind Platform Admin RLS
    Job->>PG: Invalidate affected merchant_customer_whitelist rows
```

### Data Store Responsibilities & Population Timeline

| Store | Lifespan & Role | What Is Populated | Consumed By |
| :--- | :--- | :--- | :--- |
| **Embedded RocksDB** | **Ephemeral per ETL run** (temporary directory opened in `try-with-resources` and deleted after Pass 2). Enables bounded-memory graph joins for FollowTheMoney edge records. | 4 LZ4-compressed column families keyed by `targetEntityId\0edgeId`: `cf_sanctions`, `cf_identifications`, `cf_ownership`, `cf_directorships`. | `sanctions-etl-job` Pass 2 only (never accessed by `sanctions-api-app`). |
| **OpenSearch 2.19** | **Persistent blue/green search store** for sub-35 ms fuzzy, phonetic, ICU-transliterated, and exact-ID candidate recall. | Versioned physical index `sanctions_entities_<dataset_version_id>` (`strong_names` + `.phonetic`/`.ngram`/`.keyword`, `weak_aliases` with `index: false`, `legal_forms`, `countries`, `birth_years`, `id_numbers`, `program_tier`, `content_hash`, plus derived `name_variants`, `name_keys`, `name_phonetic_keys`, `name_ruleset`, `name_vectors`) behind the atomic `sanctions_entities_live` alias. | `sanctions-screening-engine` (Stage 1 recall, `size: 75`) and `sanctions-triage-agent` (`get_sanction_entity`). |
| **PostgreSQL 17** | **System of record** for dataset versions, delta diffing, OFAC 50% Rule ownership graphs, multi-tenant operational state (RLS), and 10-year immutable audit trails. | **During ETL:** `sanction_dataset_versions`, `sanction_entity_hashes`, `sanction_ownership_edges`, and invalidations on `merchant_customer_whitelist`.<br>**During Online Runtime:** `merchants`, `connector_installations`, `merchant_policy_configs`, `webhook_outbox`, `alert_work_queue`, `rfi_requests`, billing/OIDC/API keys, and append-only partitioned audit tables (`screening_events`, `triage_agent_runs`, `case_dispositions`, `platform_admin_audit_events`). | `sanctions-api-app`, `sanctions-screening-engine` (whitelist & 50% ownership), `sanctions-triage-agent` (merchant context & audit logs), and `sanctions-etl-job` (delta diffing). |

**When each store is populated:**
1. **Offline ETL (`sanctions-etl-job`):**
   - **Startup & Staging:** Parses `index.json` -> registers `STAGING` row in PostgreSQL `sanction_dataset_versions` and creates physical OpenSearch index `sanctions_entities_<ver>` (`refresh_interval: -1`, `replicas: 0`).
   - **Pass 1 (RocksDB only):** Streams edge lines (`Sanction`, `Identification`, `Ownership`, `Directorship`) into RocksDB column families; neither OpenSearch nor PostgreSQL is written yet.
   - **Pass 2 (RocksDB -> OpenSearch + PostgreSQL):** Streams target entities (`Person`, `Company`, `Organization`, `LegalEntity`, `Vessel`), prefix-joins RocksDB edges, bulk-indexes 2,000-doc batches into OpenSearch, and batch-writes `sanction_entity_hashes` and `sanction_ownership_edges` into PostgreSQL. RocksDB is then closed and deleted.
   - **Finalize, Canary Gate & Atomic Swap:** Restores OpenSearch `refresh_interval: 1s` + `_forcemerge?max_num_segments=1`, runs 8 canary smoke queries (aborting and marking `FAILED` in PostgreSQL if any fails), swaps `sanctions_entities_live`, then transactionally activates the new version (retiring the prior `ACTIVE` version), diffs `sanction_entity_hashes`, binds platform-admin RLS, and invalidates changed `merchant_customer_whitelist` rows.
2. **Online Screening & Triage (`sanctions-api-app`):**
   - **Webhook Ingress:** HMAC-verified payloads are persisted to PostgreSQL `webhook_outbox` (`200 OK` returned immediately).
   - **Screening:** `OutboxScreeningWorker` claims rows via `FOR UPDATE SKIP LOCKED` -> checks local MaxMind MMDB & sanctioned territories (Stage 0) -> queries OpenSearch `sanctions_entities_live` (Stage 1) -> scores deterministically in Java 25 against PostgreSQL `merchant_customer_whitelist` & `sanction_ownership_edges` (Stage 2) -> appends immutable row to `screening_events`.
   - **Triage & Hold:** Flagged orders receive a non-destructive Fulfillment Hold (`handle: "sanctions-check-v1"`), run LangGraph4j + `StructuredTaskScope` parallel enrichment (OpenSearch entity lookup, PostgreSQL merchant history, Corporate Registry/OpenCorporates stub, transshipment check), synthesize via Gemini, pass `CitationVerifier` + `PolicyGate`, and append immutable records to `triage_agent_runs` and `case_dispositions`.

### L1 Triage Agent State Graph (LangGraph4j)

```mermaid
flowchart TD
    START(("START")) --> INGEST["ALERT_INGESTED: Freeze policy snapshot, model metadata, prompt SHA-256"]
    INGEST --> PRECHECK{"DETERMINISTIC_PRECHECK: Valid whitelist entry and no sanctioned territory hit?"}

    PRECHECK -->|"whitelisted -> WHITELIST_CLEARED"| EXEC
    PRECHECK -->|"enrich (default)"| ENRICH["PARALLEL_ENRICHMENT (Java 25 StructuredTaskScope, 10s deadline)"]

    subgraph Tools["Bounded Parallel Read-Only Tools (UNAVAILABLE on timeout/error)"]
        T1["get_sanction_entity (OpenSearch, weak_aliases stripped)"]
        T2["get_merchant_context (PostgreSQL history, IP geo, email age)"]
        T3["lookup_corporate_registry (CorporateRegistryPort / OpenCorporates stub)"]
        T4["check_transshipment_risk (LOW / MEDIUM / HIGH)"]
    end

    ENRICH --- Tools
    ENRICH --> SYNTH["EVIDENCE_SYNTHESIS: Wrap buyer input in untrusted_buyer_data XML -> Gemini 4 Hydrogen (gemini-4-hydrogen, JSON Schema)"]
    SYNTH --> VERIFY["CITATION_VERIFIER: Verify toolCallId OK, JsonPath, verbatim excerpt, hardExclusion allowlist"]
    VERIFY --> POLICY["POLICY_GATE (Pure Deterministic RULE_00..RULE_99)"]

    subgraph Decisions["PolicyGate Outcomes (Suggest-Only Default)"]
        D1["ESCALATED_L2: RULE_00 unverified, RULE_01 TIER_1_STRICT, RULE_02 HIGH risk, RULE_03 high value, RULE_04 AI escalate, RULE_06 max RFI, RULE_99 fallback"]
        D2["AWAITING_RFI: RULE_05 missing secondary IDs and attempts remaining"]
        D3["AUTO_CLEARED: RULE_08 autoClearEnabled + verified hardExclusion + conf >= 0.95 + LOW risk + below value cap"]
        D4["HUMAN_REVIEW_FAST_TRACK: RULE_09 verified false positive in Suggest-Only / shadow mode"]
    end

    POLICY --- Decisions
    POLICY --> EXEC["EXECUTE_ACTION: Release hold ONLY on AUTO_CLEARED / WHITELIST_CLEARED; queue RFI on AWAITING_RFI; keep hold otherwise"]
    EXEC --> AUDIT["PERSIST_AUDIT_LOG: Append immutable TriageRunRecord to PostgreSQL triage_agent_runs"]
    AUDIT --> ENDNODE(("END"))
```

---

## Architecture & Module Map

| Module | Responsibility |
| :--- | :--- |
| `sanctions-domain` | Pure Java 25 records, value objects, enums, and SPI port contracts (`KeyManagementPort`, `IpGeoPort`, `CorporateRegistryPort`, `FulfillmentHoldPort`, `WhitelistPort`). |
| `sanctions-name-matching` | Shared multilingual name-matching library used identically by the ETL (index keys) and the screening engine (query keys and scoring): script-aware romanization (BGN for Cyrillic, pinyin, Greek), spelling-variant folding, Double Metaphone + Daitch-Mokotoff phonetic keys with cross-language respellings, curated lexicons (nicknames/cognates, honorifics, particles, legal forms, business concepts), token-alignment scoring with per-word evidence, and an optional local ONNX embedding adapter. See [Name Matching](#name-matching). |
| `sanctions-persistence` | Flyway `V001`–`V011` migrations, monthly range-partitioned append-only audit tables (`screening_events`, `triage_agent_runs`, `case_dispositions`, `platform_admin_audit_events`) protected by `prevent_audit_mutation()` triggers (`42501`) and `REVOKE`, PostgreSQL RLS, `LocalDevKeyManagementAdapter` (`AES-256-GCM` envelope encryption), and Spring `JdbcClient` repositories. |
| `sanctions-etl-indexer` | Two-pass FollowTheMoney streaming NDJSON ingestion (`MappingIterator`) + embedded RocksDB side tables (`cf_sanctions`, `cf_identifications`, `cf_ownership`, `cf_directorships`), ICU4J `Any-Latin; Latin-ASCII` transliteration, corporate designator stripping, `strong_names` vs `weak_aliases` separation, derived name-search fields built from strong names only (`name_variants`, `name_keys`, `name_phonetic_keys`, `name_vectors`), OpenSearch strict schema (`icu_folding`, `double_metaphone`, `ngram`, nested `knn_vector`), 8 canary checks, atomic `_aliases` swap, and delta whitelist invalidation. |
| `sanctions-etl-job` | Standalone Spring Boot CLI runner (`--manifest-path`, `--ftm-path`, `--dry-run`, `--skip-db`) isolating ETL I/O from latency-critical screening pods; orchestrates two-pass RocksDB ingestion, OpenSearch canary checks & atomic alias swap, PostgreSQL dataset version registration, ownership-edge capture, and RLS-bound delta whitelist invalidation. |
| `sanctions-screening-engine` | Stage 0 local MaxMind MMDB IP geo & sanctioned-territory blocker (`Crimea`, `Donetsk`, `Luhansk`, `IR`, `KP`, `CU`) + Tier-1 transshipment hub detector (`AE`, `TR`, `KZ`, `HK`, `AM`, `KG`); Stage 1 OpenSearch recall (`size: 75`, expanded with romanization variants, name keys, phonetic keys, n-grams and optional vector search); Stage 2 Java 25 `DeterministicScoringEngine` (Hard Unique ID `1.00`, name score = best of weighted JW/TSR/DoubleMetaphone and token alignment, contextual deltas, corroborated `weakAlias` `0.86` floor, per-word match evidence). |
| `sanctions-triage-agent` | Fail-closed LangGraph4j `StateGraph`, Java 25 `StructuredTaskScope` (10s deadline) parallel enrichment gateway, LangChain4j Gemini `@AiService` (`gemini-4-hydrogen`, JSON Schema Structured Outputs, SHA-256 prompt registry, `<untrusted_buyer_data>` isolation), deterministic Jackson/JsonPath `CitationVerifier`, pure deterministic `PolicyGate` (`RULE_00`–`RULE_99`), parameterized JUnit 5 adversarial guardrail suite (`ADV-01`–`ADV-10`), and `@Tag("llm-eval")` nightly harness. |
| `sanctions-connectors/connector-shopify` | Raw-body `OncePerRequestFilter` HMAC-SHA256 verification (`401`), App Bridge v4 JWT validation, GraphQL `fulfillmentOrderHold` (`handle: "sanctions-check-v1"`) & `fulfillmentOrderReleaseHold`, Shopify Flow trigger, GDPR webhooks (preserving OFAC 10-year recordkeeping under 31 CFR § 501.601 / GDPR Art. 17(3)(b)), and Shopify Billing API recurring + idempotent usage overages. |
| `sanctions-connectors/connector-shipping` | Phase 2 SPI adapters & webhook parsers for ShipStation, EasyPost, WooCommerce, BigCommerce, Zapier, and Make. |
| `sanctions-connectors/connector-b2b-erp` | Phase 3 B2B adapters (NetSuite, Salesforce, HubSpot), OFAC 50% Rule transitive ownership evaluator, 7-digit Vessel IMO validator, and Apache PDFBox Commercial Invoice / Bill of Lading party extractor. |
| `sanctions-api-app` | Spring Boot runtime (`spring.threads.virtual.enabled=true`): multi-tenant Auth & Federation (dynamic per-tenant OIDC SSO + Home Realm Discovery, Shopify Session Token JWT, Passwordless Magic Link, **Self-Signup** with corporate domain-collision guard & trial caps, Scoped M2M API Keys), `SKIP LOCKED` transactional outbox worker, Merchant Case Review / Screening / Policy / Audit Export APIs, and Platform Admin Console APIs. |
| `sanctions-ui` | Co-located **Vue 3 + TypeScript + Vite** SPA supporting 3 runtime shells: Shopify Embedded Mode, Standalone Merchant/B2B Portal (`/login`, `/signup`, `/cases`, `/screen`, `/policies`, `/whitelist`, `/settings`), and Platform Admin Console (`/admin`, `/admin/tenants`, `/admin/tenants/:id/sso`). |

---

## Name Matching

A screened name is compared with listed names through several channels. The Stage 2 name score is the higher of the original weighted formula (`0.45·JW + 0.35·TSR + 0.20·DoubleMetaphone`) and a word-by-word alignment in which each pair of words scores by its strongest channel:

| Channel | Example | Word similarity | How it works |
| :--- | :--- | :--- | :--- |
| `EXACT` | Clinton = Clinton | 1.00 | Same word after case, diacritic and punctuation folding. |
| `TRANSLITERATION` | Abdul Rasheed ≈ Abd al-Rashid, Yuri Chaika ≈ Юрий Чайка | 0.96 | Script-aware romanization (BGN for Cyrillic), spelling-variant folding (`ee`/`i`, `y`/`i`/`j`, `w`/`v`, `kh`/`h`, `abdul`/`abd al`), word stems, and listed romanizations in the lexicon. |
| `NICKNAME` | William ≈ Will ≈ Bill ≈ Billy | 0.92 (cognates such as Juan/John 0.86) | Curated name classes; people only. |
| `SEMANTIC` | Eagles Pharma Inc ≈ Eagle Drugs Co. | 0.90 | Multilingual business-concept dictionary (pharma = drugs = farmacéutica = фармацевтика); organisations only. Optionally a local multilingual embedding model. |
| `PHONETIC` | Jesus ≈ Heyzeus ≈ Haezoos | 0.88 | Double Metaphone and Daitch-Mokotoff keys, also computed under other languages' letter values (Spanish `j` = `h`). |
| `FUZZY` | Clintn ≈ Clinton | Jaro-Winkler, max 0.95 | Jaro-Winkler ≥ 0.88 and within 1 edit (words up to 5 letters) or 2 edits. |

Titles (`Dr`, `Sheikh`, `Jr`) and legal forms (`Inc`, `Co`, `GmbH`, `OOO`, `S.A. de C.V.`) are ignored; particles (`bin`, `de`, `van`) and middle names weigh little; generic business words weigh half as much as the distinctive words of a company name. Every match records which words aligned and why (`nameEvidence`), shown on the case screen and stored in the immutable `screening_events` breakdown together with the ruleset version (`nameMatchingRuleset`).

**Guards against over-matching**

- A name score in which no distinctive word matched exactly, as a spelling variant, or by a strong fuzzy match is capped at `0.84`. Together with entity-type alignment (`+0.04`) that lands exactly on the default `0.88` threshold, so a pure sound-alike or nickname-only match holds an order only when nothing counts against it (a domestic non-nexus address, for example, brings it below).
- A different family name or a different distinctive company word is never outweighed: "Bill Smith" does not match "William Jones", and "Eagle Pharma" does not match "Falcon Drugs".
- `weak_aliases` take no part: no variant, key or vector is derived from them, and none of the channels above applies to them.

**Where the knowledge lives**

The dictionaries are plain text under `sanctions-name-matching/src/main/resources/name-matching/` (`given-names.txt`, `honorifics.txt`, `particles.txt`, `legal-forms.txt`, `business-concepts.txt`), one reviewable entry per line, in any script. After changing them or the folding rules, bump `NameMatchingRuleset.VERSION` and re-run the ETL: index keys and query keys only line up under the same ruleset, and the screening engine falls back to the original recall clause while the live index was built by a different one.

**Configuration** (`sanctions.matching.*`, all channels on by default)

| Property | Default | Meaning |
| :--- | :--- | :--- |
| `channels.transliteration` / `nickname` / `semantic` / `phonetic` / `fuzzy` | `true` | Switch a channel off, for example to compare alert volume. |
| `soft-only-cap` | `0.84` | Ceiling for a name score with no anchored distinctive word. |
| `semantic.embedding.model-path` | empty | Local ONNX model for multilingual semantic matching of organisation names; empty disables it. |
| `semantic.embedding.cosine-floor` / `cosine-full` / `anchored-cap` | `0.80` / `0.92` / `0.90` | Cosine at which an embedding match starts to count, reaches its cap, and the cap when a distinctive word also matches. |

**Optional: multilingual embedding model**

The dictionary covers the listed business terms. For synonyms and translations it does not list ("Bank of Russia" ≈ "Банк России" ≈ "Banque de Russie"), organisation names can also be compared by a sentence-embedding model that runs inside the JVM; no name is sent to any service.

```powershell
# Download paraphrase-multilingual-MiniLM-L12-v2 (about 118 MB, checksum-verified) into models/
docker compose run --rm devcontainer sh scripts/fetch-embedding-model.sh
```

Then set the two variables the script prints (`SANCTIONS_MATCHING_SEMANTIC_EMBEDDING_MODEL_PATH`, `..._MODEL_ID`) for **both** the ETL job and the API, and re-run the ETL so name vectors are written. The ETL and the API must use the same model file. The thresholds were calibrated on the pairs in `OnnxNameEmbeddingModelTest`: different organisations scored at most 0.75, synonym and translation pairs mostly 0.85 to 0.98. The model does not reliably translate a distinctive word ("Eagle" / "Aigle" scored 0.52), and an embedding match with no distinctive word in common is capped like any other soft-only match.

**Verifying name matching**

```powershell
# Library, ETL and engine unit tests (golden pairs, negative controls, scoring, recall query shape)
docker compose run --rm devcontainer mvn test -B -pl sanctions-name-matching,sanctions-etl-indexer,sanctions-screening-engine,sanctions-etl-job -am '-Dsurefire.failIfNoSpecifiedTests=false'

# End to end against a real OpenSearch 2.19 container: ETL schema, bulk index, 8 canaries, recall, scoring
docker compose run --rm devcontainer mvn test -B -pl sanctions-screening-engine -am '-Dtest=NameMatchingRecallIT' '-Dsurefire.failIfNoSpecifiedTests=false'

# Real embedding model (after fetching it)
docker compose run --rm devcontainer mvn test -B -pl sanctions-name-matching -am '-Dtest=OnnxNameEmbeddingModelTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dsanctions.embedding.model-path=/workspace/models/paraphrase-multilingual-MiniLM-L12-v2/model.onnx'
```

To try it in the UI, ingest `sanctions-screening-engine/src/test/resources/fixtures/name-matching-entities.ftm.json` (with any manifest, see Quick Start step 5) and screen `Heyzeus Garcia`, `Abdul Rasheed`, `Billy Clinton`, `Yuri Chaika` as persons and `Eagles Pharma Inc` as a company.

---

## Quick Start (Java 25 + Maven Devcontainer)

### 1. Build & Run Full Backend Test Suite (13 Maven Modules)
```bash
docker compose build devcontainer
docker compose run --rm devcontainer mvn test -B
```

### 2. Run PostgreSQL 17 Integration Tests (Audit Immutability, RLS & ETL Persistence)
```bash
docker compose run --rm devcontainer mvn test -B -pl sanctions-persistence -am '-Dtest=AuditImmutabilityAndPartitionIT' '-Dsurefire.failIfNoSpecifiedTests=false'
docker compose run --rm devcontainer mvn test -B -pl sanctions-etl-job -am '-Dtest=PostgresDatasetPersistenceIT' '-Dsurefire.failIfNoSpecifiedTests=false'
```

### 3. Build & Test Vue 3 UI (`sanctions-ui`)
```bash
docker compose run --rm -w /workspace/sanctions-ui devcontainer sh -c "npm install && npm test -- --run && npm run build"
```

### 4. Start Local Infrastructure Stack (PostgreSQL 17, OpenSearch 2.19 + ICU/Phonetic, Dex OIDC)
```bash
docker compose up -d postgres opensearch dex
```

### 5. Ingest an OpenSanctions FollowTheMoney Dataset
The standalone `sanctions-etl-job` CLI streams `entities.ftm.json` via embedded RocksDB (two-pass, memory-bounded), builds a versioned physical OpenSearch index (`sanctions_entities_<dataset_version_id>`), runs 8 canary smoke queries, atomically swaps the `sanctions_entities_live` alias, registers the snapshot in PostgreSQL (`sanction_dataset_versions`, `sanction_entity_hashes`, `sanction_ownership_edges`), and invalidates affected `merchant_customer_whitelist` rows via content-hash delta diffing.

1. **Download the OpenSanctions manifest and FtM NDJSON** *(commercial use requires an OpenSanctions license; for a quick local smoke test you can use `sanctions-etl-indexer/src/test/resources/fixtures/sample-index.json` and `sample-entities.ftm.json`)*:
```powershell
mkdir data\opensanctions -Force
Invoke-WebRequest -Uri "https://data.opensanctions.org/datasets/latest/sanctions/index.json" -OutFile "data\opensanctions\index.json"
Invoke-WebRequest -Uri "https://data.opensanctions.org/datasets/latest/sanctions/entities.ftm.json" -OutFile "data\opensanctions\entities.ftm.json"
```

2. **Package the `sanctions-etl-job` executable JAR inside the Java 25 devcontainer**:
```powershell
docker compose run --rm devcontainer mvn package -B -DskipTests -pl sanctions-etl-job -am
```

3. **Optional dry-run** *(validates manifest + two-pass RocksDB pipeline without connecting to OpenSearch or PostgreSQL)*:
```powershell
docker compose run --rm devcontainer java --enable-preview -jar sanctions-etl-job/target/sanctions-etl-job-0.1.0-SNAPSHOT.jar `
  --manifest-path=/workspace/data/opensanctions/index.json `
  --ftm-path=/workspace/data/opensanctions/entities.ftm.json `
  --dry-run
```

4. **Run full ingestion against local OpenSearch & PostgreSQL** *(uses Docker Compose service hostnames `opensearch` and `postgres`; pass `--skip-db` for OpenSearch-only ingestion)*:
```powershell
docker compose run --rm `
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/sanctions_db `
  -e SPRING_DATASOURCE_USERNAME=sanctions_admin `
  -e SPRING_DATASOURCE_PASSWORD=sanctions_dev_password `
  devcontainer java --enable-preview -jar sanctions-etl-job/target/sanctions-etl-job-0.1.0-SNAPSHOT.jar `
  --manifest-path=/workspace/data/opensanctions/index.json `
  --ftm-path=/workspace/data/opensanctions/entities.ftm.json `
  --opensearch-uri=http://opensearch:9200 `
  --shards=1 `
  --replicas=0
```

5. **Verify the live OpenSearch alias, document count & PostgreSQL dataset state**:
```powershell
Invoke-RestMethod http://localhost:9200/_alias/sanctions_entities_live
Invoke-RestMethod http://localhost:9200/sanctions_entities_live/_count
docker compose exec postgres psql -U sanctions_admin -d sanctions_db -c "SELECT dataset_version_id, index_name, doc_count, status, activated_at FROM sanction_dataset_versions ORDER BY created_at DESC LIMIT 5;"
docker compose exec postgres psql -U sanctions_admin -d sanctions_db -c "SELECT (SELECT count(*) FROM sanction_entity_hashes) AS entity_hashes, (SELECT count(*) FROM sanction_ownership_edges) AS ownership_edges;"
```

**Supported CLI flags & env vars:**
- `--manifest-path=<path>` *(required)* — path to `index.json`
- `--ftm-path=<path>` *(required)* — path to `entities.ftm.json`
- `--dry-run` *(optional)* — runs Pass 1 & Pass 2 only without touching OpenSearch or PostgreSQL
- `--skip-db` *(optional; env `SANCTIONS_ETL_PERSISTENCE_ENABLED=false`)* — disables Spring JDBC/Flyway auto-configuration (no PostgreSQL connection required) and skips `sanction_dataset_versions`, `sanction_entity_hashes`, `sanction_ownership_edges`, and delta whitelist invalidation; useful for OpenSearch-only ingestion or rebuilding an OpenSearch index without touching existing PostgreSQL records
- `--opensearch-uri=<uri>` *(optional; env `OPENSEARCH_URI`, default `http://localhost:9200`; optional `OPENSEARCH_USERNAME` / `OPENSEARCH_PASSWORD`)*
- `--shards=<n>` / `--replicas=<n>` *(optional; env `SANCTIONS_ETL_SHARDS` / `SANCTIONS_ETL_REPLICAS`, defaults `1` / `0`)*

> [!NOTE]
> Because physical OpenSearch index names (`sanctions_entities_<dataset_version_id>`) are derived deterministically from `index.json`, re-ingesting the exact same snapshot requires deleting that existing physical index first (e.g., `Invoke-RestMethod -Method Delete http://localhost:9200/sanctions_entities_<dataset_version_id>`), or downloading a newer OpenSanctions snapshot.

### 6. Live Demo Run (API + Vue 3 UI + OpenSearch + Gemini 4 Hydrogen)
After starting the local infra stack (Step 4) and ingesting an OpenSanctions dataset (Step 5), you can run the full end-to-end screening and Gemini 4 Hydrogen L1 triage flow locally. `docker-compose.yml` exposes ports `8080` (API) and `5173` (Vue 3 Vite dev server) on the shared `devcontainer` so Vite proxies `/api` and `/webhooks` to `http://localhost:8080` while exposing both ports to the host:

1. **Start the `devcontainer` with ports `8080` and `5173` published**:
```powershell
docker compose up -d devcontainer
```

2. **Package & start `sanctions-api-app` on `http://localhost:8080`** *(Terminal 1 — set `GEMINI_API_KEY` to enable live Gemini 4 Hydrogen L1 triage; if omitted, the API falls back fail-closed to `ESCALATED_L2` without calling Gemini)*:
```powershell
$env:GEMINI_API_KEY = "<your-gemini-api-key>"
$env:GEMINI_THINKING_LEVEL = "HIGH"   # optional: LOW | MEDIUM | HIGH (default) | XHIGH

docker compose exec devcontainer mvn package -B -DskipTests -pl sanctions-api-app -am
docker compose exec `
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/sanctions_db `
  -e SPRING_DATASOURCE_USERNAME=sanctions_admin `
  -e SPRING_DATASOURCE_PASSWORD=sanctions_dev_password `
  -e OPENSEARCH_URI=http://opensearch:9200 `
  -e DEX_ISSUER_URI=http://dex:5556/dex `
  -e GEMINI_API_KEY `
  -e GEMINI_THINKING_LEVEL `
  devcontainer java --enable-preview -jar sanctions-api-app/target/sanctions-api-app-0.1.0-SNAPSHOT.jar
```
Verify startup at `http://localhost:8080/actuator/health` (and confirm the logs do **not** show `"Gemini triage model disabled or API key unset"`).

3. **Start the Vue 3 SPA on `http://localhost:5173`** *(Terminal 2; `vite.config.ts` binds `0.0.0.0` and proxies `/api` & `/webhooks` to `VITE_API_PROXY_TARGET`, defaulting to `http://localhost:8080`)*:
```powershell
docker compose exec -w /workspace/sanctions-ui devcontainer npm run dev
```

4. **Create a test account & sign in to the live API**:
   - Open **`http://localhost:5173/signup`**, enter an **Organization Name** (e.g., `Test Trade Co`) and **Work Email** (e.g., `analyst@testtrade.io`), and click **Create Free Trial Workspace** -> **Enter Compliance Workspace**.
   - Confirm the top bar shows the green **`LIVE API CONNECTED`** pill (instead of `DEMO / OFFLINE FALLBACK`).
   - *Re-signing in after an API restart:* Because local dev sessions are stored in memory (`SessionTokenService`), restarting `sanctions-api-app` invalidates existing cookies. Go to **`http://localhost:5173/login`**, enter `analyst@testtrade.io` -> **Continue with Email** -> **Send Passwordless Magic Link** -> **Verify Magic Link & Sign In →** to re-establish your live session.

5. **Run a live sample screen for `Sergei Lavrov`**:
   - Navigate to **Manual & PDF Screen** (`http://localhost:5173/screen`) and submit:
     - **Party / Entity / Vessel Name:** `Sergei Lavrov`
     - **Entity Schema:** `Individual Person`
     - **ISO-2 Country Code:** `RU`
     - **City / Port / Region:** `Moscow`
     - Leave **Date of Birth**, **Vessel IMO**, and **Tax / Passport / LEI** blank *(supplying a mismatched DOB subtracts `-0.25` in Stage 2 and auto-clears below the `0.88` threshold before L1 triage is triggered)*.
   - Click **Run Two-Stage Screen**. You should get a live OpenSearch **`HELD`** match (`Q58217`, `TIER_2_STANDARD`, `RUSSIA-EO14024`), which records an immutable row in `screening_events`, creates a case in `alert_work_queue`, and launches async L1 triage via **Gemini 4 Hydrogen**.

6. **Inspect the live Gemini 4 Hydrogen triage dossier & record a disposition**:
   - Click **View in Held Orders Queue →** (`http://localhost:5173/cases`), wait ~5–10 seconds for async L1 triage to complete, click **Refresh Queue**, and click the `Sergei Lavrov` row to open `/cases/:id`.
   - Review the two AI triage cards:
     - **Bounded Parallel Enrichment Tool Ledger:** shows model `gemini-4-hydrogen`, the 4 read-only enrichment tool results, and the `Prompt SHA-256` of `/prompts/sanctions-triage-v1.txt`.
     - **L1 AI Triage Disposition Memo & Verified Citations:** shows Gemini's recommendation (`ESCALATE_L2`), confidence score, `CITATIONS VERIFIED` status from `CitationVerifier`, triggered `PolicyGate` rule pills, and verified citation pills (`toolCallId`, `sourceJsonPath`, verbatim `exactSourceExcerpt`).
   - Enter a rationale of at least 10 characters in **Compliance Officer Disposition** and submit a decision (persisted immutably to `case_dispositions`).

#### Live Demo Screenshots

**Held Orders & Compliance Alert Queue (`/cases`)** — showing live OpenSearch (`Q58217`, score `1.00`) and Stage 0 Crimea territory block alerts in Shadow Mode:

![Held Orders & Compliance Alert Queue](docs/screenshots/held-orders-compliance-queue.png)

**Case Detail Dossier (`/cases/:id`)** — showing side-by-side buyer vs. OpenSanctions `Q58217` dossier, Stage 2 deterministic score breakdown (`1.00`), Bounded Parallel Enrichment Tool Ledger (`gemini-4-hydrogen`), and verified L1 AI Triage Disposition Memo (`ESCALATE L2`, `Confidence: 88%`, `CITATIONS VERIFIED`, `RULE_03`):

![Case Detail Dossier with Gemini 4 Hydrogen L1 Triage](docs/screenshots/case-screen.png)

> [!TIP]
> To preview the Vue 3 UI **without** starting `sanctions-api-app` (using the built-in offline demo fallback in `sanctions-ui/src/api/client.ts`), run:
> `docker compose run --rm -p 5173:5173 -w /workspace/sanctions-ui devcontainer npm run dev`

### 7. Run Nightly Live Gemini Evaluation Harness (`@Tag("llm-eval")`)
Optional env vars: `GEMINI_EVAL_MODEL` (default `gemini-4-hydrogen`) and `GEMINI_THINKING_LEVEL` (`LOW`, `MEDIUM`, `HIGH` [default], or `XHIGH`).
```bash
docker compose run --rm -e GEMINI_API_KEY -e GEMINI_THINKING_LEVEL devcontainer \
  mvn test -B -pl sanctions-triage-agent -am '-Dgroups=llm-eval' '-Dtest=GeminiLlmEvalHarnessTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

---

## Security & Production Readiness Disclaimers

This repository is configured for **local development and evaluation**. Before deploying to staging or production, address every item below:

1. **Local Development KMS (`LocalDevKeyManagementAdapter`) — Do Not Use in Production**
   - Under `@Profile("!cloud-kms")`, `sanctions-persistence` uses an in-process AES-256-GCM key wrapper (`LocalDevKeyManagementAdapter`) that falls back to a deterministic dev seed (`sanctions-platform-local-dev-kek-v1-do-not-use-in-prod`) if `sanctions.crypto.local-master-key-base64` is unset, and `sanctions-api-app/src/main/resources/application.yml` includes a sample Base64 dev master key.
   - **Required for production:** Enable the `cloud-kms` Spring profile and implement `KeyManagementPort` backed by AWS KMS, Azure Key Vault, or GCP Cloud KMS with managed key rotation and IAM isolation before encrypting live Shopify OAuth tokens, Level 2 Protected Customer Data (PCD), or tenant OIDC `client_secret` values.

2. **PostgreSQL Roles, Superuser RLS Bypass & Default Passwords**
   - `docker-compose.yml`, `sanctions-api-app`, and `sanctions-etl-job` default to the PostgreSQL superuser `sanctions_admin` (`sanctions_dev_password`). **PostgreSQL superusers bypass Row-Level Security (RLS) and `REVOKE UPDATE, DELETE, TRUNCATE` protections.**
   - **Required for production:** Run Flyway migrations under a dedicated migration role, and run runtime workloads under least-privileged database roles created in `V001__roles_and_immutability_fn.sql` (`app_runtime_role` for `sanctions-api-app`, `etl_worker_role` for `sanctions-etl-job`, and `audit_readonly_role` for read-only compliance exports) with credentials injected from a secrets manager.

3. **Unauthenticated OpenSearch, Mock Dex OIDC & Placeholder Secrets**
   - `docker-compose.yml` launches OpenSearch with `DISABLE_SECURITY_PLUGIN=true` over plaintext HTTP. In production, enable TLS, authentication (`OPENSEARCH_USERNAME` / `OPENSEARCH_PASSWORD`), RBAC, and private VPC networking.
   - `docker/dex/config.yaml` embeds static dev OIDC client secrets (`dev-platform-admin-secret`, `dev-acme-corp-secret`) and static password hashes over plaintext HTTP (`http://localhost:5556/dex`). Replace with a production IdP over HTTPS.
   - Replace placeholder secrets (`SHOPIFY_API_SECRET=dev-shopify-api-secret`) and provide `GEMINI_API_KEY` exclusively via a secrets manager—never commit real secrets or `.env` files.

4. **Magic-Link Token Echo, In-Memory Sessions & Cookie/CORS Hardening**
   - `POST /api/v1/auth/magic-link/request` and `POST /api/v1/auth/signup` in `AuthController` return raw magic-link / verification tokens in the HTTP JSON response for convenient local testing. **Remove raw token fields from API responses in production** and deliver links strictly out-of-band via transactional email (SES/Postmark/SendGrid) with rate limiting and abuse protection.
   - `SessionTokenService` stores active sessions in an in-memory `ConcurrentHashMap`, and `AuthController.attachSessionCookie` omits `.secure(true)` to support `http://localhost`. In production, back sessions with Redis or PostgreSQL, set `Secure` cookies over HTTPS, and restrict `CorsConfigurationSource` allowed origins in `SecurityConfig`.

5. **Stubbed External Enrichment & Third-Party Data Licenses**
   - `StubCorporateRegistryAdapter` returns deterministic local fixtures rather than calling a live corporate registry (such as OpenCorporates). Replace it with a real `CorporateRegistryPort` adapter for B2B production workloads.
   - Commercial production use of **OpenSanctions** bulk datasets (`entities.ftm.json`) and **MaxMind GeoIP2/GeoLite2** databases (`GEOIP_MMDB_PATH`) requires appropriate commercial licenses from their respective providers.

6. **Compliance & Legal Notice**
   - This codebase is a **technical reference architecture and demonstration**, not legal advice or a certified trade-compliance product. Sanctions regimes (OFAC, EU, UK OFSI, UN) carry strict liability; AI triage defaults to **Suggest-Only** (`autoClearEnabled = false`), and compliance screening policies, blocking/reporting obligations, and disposition sign-offs remain the responsibility of qualified compliance personnel and legal counsel.
