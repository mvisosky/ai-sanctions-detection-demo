---
name: opensanctions-etl-screening
description: >-
  Modify and verify the OpenSanctions FollowTheMoney two-pass RocksDB streaming ETL, OpenSearch
  strict index schema/canaries/atomic alias swap, delta whitelist invalidation, Stage 0 MaxMind
  MMDB & sanctioned-territory evaluator, Stage 1 recall, Stage 2 DeterministicScoringEngine, and the
  shared multilingual name-matching library (phonetic, transliteration, nickname, semantic). Use
  whenever editing sanctions-etl-indexer/, sanctions-etl-job/, sanctions-screening-engine/, or
  sanctions-name-matching/.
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
   - **Do not change what goes into `strong_names`, `legal_forms` or `content_hash` to improve matching.** That would change every hash and invalidate whitelists. Matching improvements belong in the derived fields below.
4. **Derived name-search fields (`NameSearchFieldsBuilder` → `IndexableEntity`):**
   - Built from `EntityNormalizer.rawStrongNames` only (caption, `name`, `alias`, `previousName`). **Never from `weakAlias`.**
   - `name_variants` (extra romanizations such as BGN for Cyrillic), `name_keys` (`v:` spelling variant, `s:` stem, `n:` lexicon class, `c:` business concept, `k:` consonant skeleton, `q:` whole name), `name_phonetic_keys` (`dm:` Double Metaphone, `ds:` Daitch-Mokotoff), `name_ruleset`, and `name_vectors` (nested, organisations only, only when an embedding model is configured).
   - They are **not** part of `SanctionedEntityDocument`, are excluded from `content_hash`, and must never be returned by `get_sanction_entity`.
5. **OpenSearch Index Lifecycle (`OpenSearchIndexLifecycleService`):**
   - Physical index name: `sanctions_entities_<dataset_version_id>` with `dynamic: "strict"`, `index.knn: true`, and `weak_aliases` set to `index: false`.
   - Bulk index in 2,000-doc batches with `refresh_interval: "-1"` → restore `"1s"` + `_forcemerge?max_num_segments=1`.
   - **Never swap `sanctions_entities_live` unless all 8 deterministic canary smoke queries pass** (the original 5 plus `name_keys` populated, `name_phonetic_keys` populated, and no document with a stale `name_ruleset`). Canaries fetch no `_source`.
   - After alias swap, run `DeltaWhitelistInvalidator` to diff `content_hash` per `canonical_id` and invalidate modified `merchant_customer_whitelist` rows.

## 2. Shared Name Matching (`sanctions-name-matching`)

- One `NameAnalyzer` produces tokens with roles and keys for **both** the ETL (index keys) and the engine (query keys, scoring). Never normalize names for matching anywhere else; index-side and query-side keys must come from the same code.
- **Any change to folding rules, phonetic encoders or the lexicon files under `src/main/resources/name-matching/` must bump `NameMatchingRuleset.VERSION`** and be followed by an ETL run. While the live index carries a different ruleset the recall client uses only the original clause.
- Lexicon files are data, one reviewable entry per line (`given-names.txt`: `class | TRANSLIT|NICKNAME|COGNATE | variants`; `business-concepts.txt`: `CONCEPT | terms`; `honorifics.txt`, `particles.txt`, `legal-forms.txt`: one entry per line). Entries may be in any script.
- Add a pair to `src/test/resources/golden-pairs.csv` for every new equivalence and to `negative-pairs.csv` for every over-match you fix.
- Embedding model: local ONNX only (`OnnxNameEmbeddingAdapter`, `scripts/fetch-embedding-model.sh`). Never send screened names to an external embedding API. Re-run `OnnxNameEmbeddingModelTest` when changing the model or the cosine thresholds.

## 3. Two-Stage Deterministic Screening Invariants (`sanctions-screening-engine`)

- **Stage 0 (`SanctionedTerritoryEvaluator` + `LocalMaxMindIpGeoAdapter`):** Deterministically flag comprehensively sanctioned jurisdictions (`Crimea`, `Donetsk`, `Luhansk`, `IR`, `KP`, `CU`) across shipping/billing/gazetteer and local `.mmdb` IP lookup, and compute Tier-1 diversion hub risk (`AE`, `TR`, `KZ`, `HK`, `AM`, `KG` + `RU`/`IR`/`BY`/`KP`/`SY` candidate nexus).
- **Stage 1 (`OpenSearchRecallClient`):** Query `sanctions_entities_live` with `size: 75`, `filter: active_sanction = true`, soft `should` boosters (`countries^1.5`, `birth_years^2.0`, `id_numbers^10.0`), and `must`: at least one of
  1. `multi_match` (`best_fields`, `minimum_should_match: "75%"`) over `strong_names^4.0`, `strong_names.phonetic^2.0`, `strong_names.ngram^1.0` (always first, unchanged);
  2. the same match per alternative romanization, also over `name_variants^4.0`;
  3. per-word `terms` groups on `name_keys` (`75%` of words), plus the `q:` whole-name key;
  4. per-word groups on `name_phonetic_keys` or `name_keys` (every word for names of one or two words);
  5. `match` on `strong_names.ngram` with `minimum_should_match: "40%"`.
  
  Never turn soft boosters into hard filters. Search-only derived fields are excluded from `_source`; `name_variants` is returned because Stage 2 scores it. With an embedding model, organisation names are also searched by nested k-NN (`k: 25`) and merged into the candidates.
- **Stage 2 (`DeterministicScoringEngine`):**
  1. Hard Unique ID override (normalized passport/tax ID/LEI/IMO) → `1.00`.
  2. Name score $S_{\text{name}} = \max(S_{\text{ortho}}, S_{\text{aligned}}, S_{\text{embedding}})$ where $S_{\text{ortho}} = \max(0.45 \cdot \text{JW} + 0.35 \cdot \text{TSR} + 0.20 \cdot \text{Phon})$ is unchanged and $S_{\text{aligned}}$ is the token alignment from `sanctions-name-matching` (word similarity: exact `1.00`, transliteration `0.96`, nickname `0.92`, semantic `0.90`, phonetic `0.88`, cognate `0.86`, fuzzy = Jaro-Winkler ≤ `0.95`).
  3. **Soft-only cap:** with no distinctive word matched exactly, as a spelling variant, or by fuzzy ≥ `0.92`, the aligned score (and an unanchored embedding score) is capped at `0.84`. With `ENTITY_TYPE_ALIGNED +0.04` that is exactly the default `0.88` threshold; do not move one number without the other.
  4. Contextual deltas (`+0.04` / `-0.12` type, `+0.06` / `+0.05` / `-0.05` geo, `+0.15` / `+0.05` / `-0.25` DOB) clamped to `[0.0, 1.0]`.
  5. Corroborated `weakAlias` rule: only if $S_{\text{name}} < 0.75$, `weakAlias` $\text{JW} \ge 0.92$, AND country/birthYear matches → floor at `0.86`. Uncorroborated weak aliases are ignored. **No nickname, phonetic, semantic or fuzzy channel applies to weak aliases.**
  6. Every match records `nameEvidence` (which words aligned, through which channel). It contains buyer-controlled text: never put it in an LLM prompt without `UntrustedDataXmlSanitizer`.
- `DeterministicScoringEngine.computeNameSimilarity` (the documented formula) and `normalizeNameForScoring` (feeds persisted whitelist fingerprints) must not change.

## 4. Mandatory Verification

```powershell
docker compose run --rm devcontainer mvn test -B -pl sanctions-name-matching,sanctions-etl-indexer,sanctions-screening-engine,sanctions-etl-job -am '-Dsurefire.failIfNoSpecifiedTests=false'

# Real OpenSearch 2.19 (Testcontainers): ETL schema, bulk index, 8 canaries, recall and scoring end to end
docker compose run --rm devcontainer mvn test -B -pl sanctions-screening-engine -am '-Dtest=NameMatchingRecallIT' '-Dsurefire.failIfNoSpecifiedTests=false'
```

Verify `GoldenNamePairsTest`, `NegativeControlPairsTest`, `NameMatchingComponentsTest`, `FtMTwoPassIngestionPipelineTest`, `OpenSearchSchemaAndLifecycleTest`, `DeterministicScoringEngineTest`, `SanctionedTerritoryEvaluatorTest`, `TwoStageScreeningAndRecallTest`, `SanctionsEtlJobRunnerTest`, and `NameMatchingRecallIT` all pass with 0 failures.
