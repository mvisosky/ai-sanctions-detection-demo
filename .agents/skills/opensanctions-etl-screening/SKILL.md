---
name: opensanctions-etl-screening
description: >-
  Modify and verify the OpenSanctions FollowTheMoney two-pass RocksDB streaming ETL, OpenSearch
  strict index schema/canaries/atomic alias swap, delta whitelist invalidation, Stage 0 MaxMind
  MMDB & sanctioned-territory evaluator, and Stage 2 DeterministicScoringEngine. Use whenever
  editing sanctions-etl-indexer/, sanctions-etl-job/, or sanctions-screening-engine/.
---

# OpenSanctions ETL & Two-Stage Screening Engine Runbook

## 1. Two-Pass RocksDB ETL Invariants (`sanctions-etl-indexer` & `sanctions-etl-job`)

1. **Bounded Memory:** Always stream `entities.ftm.json` line-by-line via Jackson `MappingIterator`. Never call `readTree` or collect the entire NDJSON dataset in heap.
2. **RocksDB Side-Tables (`RocksDbSideTableStore`):** Keep Pass 1 edge entities partitioned across the 4 LZ4-compressed column families (`cf_sanctions`, `cf_identifications`, `cf_ownership`, `cf_directorships`) with prefix keys `targetEntityId\0edgeId`, and always close inside `try-with-resources` so temp directories are deleted.
3. **Normalization (`EntityNormalizer`):**
   - Transliterate non-Latin scripts using ICU4J `Transliterator.getInstance("Any-Latin; Latin-ASCII")`.
   - Strip corporate suffixes (`LLC`, `Ltd`, `GmbH`, `S.A.`, `Inc`, `Corp`, `Pte`, `OAO`, etc.) into `legal_forms`, preserving the original token if stripping leaves `< 2` chars.
   - Keep `name`/`alias`/`previousName` in `strong_names` and isolate `weakAlias` in `weak_aliases`.
   - Compute deterministic SHA-256 `content_hash` over sorted screening-relevant fields only—**exclude volatile OpenSanctions timestamps** (`last_seen`, `last_change`) to prevent false whitelist invalidation storms.
4. **OpenSearch Index Lifecycle (`OpenSearchIndexLifecycleService`):**
   - Physical index name: `sanctions_entities_<dataset_version_id>` with `dynamic: "strict"` and `weak_aliases` set to `index: false`.
   - Bulk index in 2,000-doc batches with `refresh_interval: "-1"` → restore `"1s"` + `_forcemerge?max_num_segments=1`.
   - **Never swap `sanctions_entities_live` unless all 5 deterministic canary smoke queries pass.**
   - After alias swap, run `DeltaWhitelistInvalidator` to diff `content_hash` per `canonical_id` and invalidate modified `merchant_customer_whitelist` rows.

## 2. Two-Stage Deterministic Screening Invariants (`sanctions-screening-engine`)

- **Stage 0 (`SanctionedTerritoryEvaluator` + `LocalMaxMindIpGeoAdapter`):** Deterministically flag comprehensively sanctioned jurisdictions (`Crimea`, `Donetsk`, `Luhansk`, `IR`, `KP`, `CU`) across shipping/billing/gazetteer and local `.mmdb` IP lookup, and compute Tier-1 diversion hub risk (`AE`, `TR`, `KZ`, `HK`, `AM`, `KG` + `RU`/`IR`/`BY`/`KP`/`SY` candidate nexus).
- **Stage 1 (`OpenSearchRecallClient`):** Query `sanctions_entities_live` with `size: 75`, `filter: active_sanction = true`, `must: multi_match` (`best_fields`, `minimum_should_match: "75%"`) over `strong_names^4.0`, `strong_names.phonetic^2.0`, `strong_names.ngram^1.0`, and soft `should` boosters (`countries^1.5`, `birth_years^2.0`, `id_numbers^10.0`). Never turn soft boosters into hard filters.
- **Stage 2 (`DeterministicScoringEngine`):**
  1. Hard Unique ID override (normalized passport/tax ID/LEI/IMO) → `1.00`.
  2. Primary name score: $S_{\text{name}} = \max(0.45 \cdot \text{JW} + 0.35 \cdot \text{TSR} + 0.20 \cdot \text{Phon})$.
  3. Contextual deltas (`+0.04` / `-0.12` type, `+0.06` / `+0.05` / `-0.05` geo, `+0.15` / `+0.05` / `-0.25` DOB) clamped to `[0.0, 1.0]`.
  4. Corroborated `weakAlias` rule: only if $S_{\text{name}} < 0.75$, `weakAlias` $\text{JW} \ge 0.92$, AND country/birthYear matches → floor at `0.86`. Uncorroborated weak aliases are ignored.

## 3. Mandatory Verification

```powershell
docker compose run --rm devcontainer mvn test -B -pl sanctions-etl-indexer,sanctions-screening-engine,sanctions-etl-job -am '-Dsurefire.failIfNoSpecifiedTests=false'
```

Verify `FtMTwoPassIngestionPipelineTest`, `OpenSearchSchemaAndLifecycleTest`, `DeterministicScoringEngineTest`, `SanctionedTerritoryEvaluatorTest`, `TwoStageScreeningAndRecallTest`, and `SanctionsEtlJobRunnerTest` all pass with 0 failures.
