---
name: sanctions-prompt-triage-safety
description: >-
  Safely modify and verify the fail-closed LangGraph4j + LangChain4j Gemini L1 triage agent,
  system prompts (sanctions-triage-v1.txt), UntrustedDataXmlSanitizer, BoundedParallelEnrichmentExecutor,
  CitationVerifier, PolicyGate (RULE_00..RULE_99), adversarial tests, and live Gemini llm-eval runs.
  Use whenever touching files in sanctions-triage-agent/.
---

# Sanctions Triage Agent & Prompt Safety Runbook

The L1 triage pipeline in `sanctions-triage-agent/` is **fail-closed by construction**: LLM outputs can never directly release a Fulfillment Hold without passing both deterministic `CitationVerifier` and deterministic `PolicyGate`.

## 1. Key Components

- **Prompt & SHA-256 Registry:** `sanctions-triage-agent/src/main/resources/prompts/sanctions-triage-v1.txt` loaded once at startup by `PromptRegistry`, which computes an immutable 64-char hex SHA-256 (`system_prompt_sha256`) persisted on every `triage_agent_runs` row.
- **Injection Isolation:** `UntrustedDataXmlSanitizer` escapes XML angle brackets and neutralizes any buyer-controlled `</untrusted_buyer_data>` breakout attempts before wrapping buyer fields in `<untrusted_buyer_data>...</untrusted_buyer_data>`.
- **Parallel Enrichment:** `BoundedParallelEnrichmentExecutor` runs 4 read-only tools concurrently on Java 25 Virtual Threads via JEP 505 `StructuredTaskScope.open(Joiner.awaitAll(), ...)` with a **10-second hard timeout**:
  1. `get_sanction_entity` (must strip `weak_aliases` from primary payload)
  2. `get_merchant_context` (must verify tenant isolation)
  3. `lookup_corporate_registry` (`CorporateRegistryPort`, backed by `StubCorporateRegistryAdapter` in Phase 1)
  4. `check_transshipment_risk` (deterministic risk tier)
  Failed/timed-out tools must be logged as `UNAVAILABLE`/`TIMEOUT`/`ERROR` in `toolLedger` without cancelling healthy sibling tools.
- **Gemini Configuration:** `GeminiTriageModelConfig` targets pinned `gemini-4-hydrogen` (Gemini 4 Hydrogen; configurable `thinking_level` via `GEMINI_THINKING_LEVEL` / `sanctions.gemini.thinking-level` accepting `LOW`, `MEDIUM`, `HIGH` [default], `XHIGH` — never `MINIMAL` or `thinking_budget`; custom `temperature`/`top_p`/`top_k` omitted for Gemini 4), `ResponseFormat.JSON` with `@Description`-annotated schema records (`TriageMemoSchema`), and falls back fail-closed to `ESCALATE_L2` when `GEMINI_API_KEY` is unset.

## 2. Hard Invariants When Editing Prompts or Gates

1. **Prompt Versioning:** When making material behavioral changes to `sanctions-triage-v1.txt`, either version the file (e.g., `sanctions-triage-v2.txt`) or confirm the new `system_prompt_sha256` will be recorded cleanly for audit traceability. Never remove instructions prohibiting fabrication on non-`OK` tools or prohibiting instruction-following inside `<untrusted_buyer_data>`.
2. **`CitationVerifier` Rules (All 6 Mandatory):**
   - `toolCallId` exists in `toolLedger` with `status == OK`.
   - `sourceJsonPath` starts with `$` and resolves via Jayway `JsonPath` to a non-missing, non-null, non-empty node.
   - `exactSourceExcerpt` is a non-empty verbatim substring of the resolved node's value.
   - `confidenceScore` is finite within `[0.0, 1.0]`.
   - `RECOMMEND_CLEAR` requires `>= 1` evidence item with `contradictsSanctionMatch == true`.
   - `hardExclusion == true` is strictly restricted to `DATE_OF_BIRTH`, `CORPORATE_REGISTRY`, or `ENTITY_TYPE`.
3. **`PolicyGate` Priority Order (`RULE_00` → `RULE_99`):**
   - **P1 (`ESCALATED_L2`):** `RULE_00` (invalid citation/schema) → `RULE_01` (`TIER_1_STRICT`) → `RULE_02` (`HIGH` transshipment/territory) → `RULE_03` (order value >= mandatory escalation) → `RULE_04` (AI `ESCALATE_L2`).
   - **P2 (`AWAITING_RFI` / `ESCALATED_L2`):** `RULE_05` (RFI enabled & attempts < max) → `RULE_06` (RFI disabled or max reached).
   - **P3 (`AUTO_CLEARED` / `HUMAN_REVIEW_FAST_TRACK`):** `RULE_08` (only when `autoClearEnabled == true`, verified `hardExclusion == true`, `confidenceScore >= 0.95`, `transshipmentRisk == LOW`, order value <= `autoClearMaxOrderValueUsd`) → `RULE_09` (Suggest-Only / fast-track review).
   - **Fallback:** `RULE_99` (`ESCALATED_L2`).
4. **LangGraph4j Serialization:** Every record stored inside `TriageAgentState` must implement `java.io.Serializable`.

## 3. Mandatory Verification Steps

1. Run the full deterministic guardrail suite (`ADV-01`–`ADV-10`) and timeout chaos tests:
   ```powershell
   docker compose run --rm devcontainer mvn test -B -pl sanctions-triage-agent -am '-Dsurefire.failIfNoSpecifiedTests=false'
   ```
   Confirm `AdversarialTriageGuardrailTest` (16/16) and `ParallelEnrichmentTimeoutTest` (3/3) pass with 0 failures.
2. When modifying `sanctions-triage-v1.txt`, `TriageMemoSchema`, or the Gemini model version, run the live `@Tag("llm-eval")` golden harness (requires `GEMINI_API_KEY`):
   ```powershell
   docker compose run --rm -e GEMINI_API_KEY devcontainer mvn test -B -pl sanctions-triage-agent -am '-Dgroups=llm-eval' '-Dtest=GeminiLlmEvalHarnessTest' '-Dsurefire.failIfNoSpecifiedTests=false'
   ```
   Hard gate: `0%` false-clear on Tier-1/true-match cases, `100%` schema conformance, and `>= 99%` citation verification pass rate.
