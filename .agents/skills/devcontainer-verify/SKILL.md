---
name: devcontainer-verify
description: >-
  Run Java 25 Maven builds, JUnit 5 unit and adversarial tests, PostgreSQL 17 Testcontainers
  integration tests, and Vue 3 Vitest/Vite builds inside this repository's devcontainer.
  Use whenever compiling, testing, or verifying backend or frontend changes in this repo.
---

# Devcontainer Verification Runbook

This repository standardizes on the **Java 25 + Maven 3.9.9 + Node 22 devcontainer** defined in `.devcontainer/Dockerfile` and `docker-compose.yml` (`devcontainer` service). Never invoke host `mvn`.

## 1. Rebuild Devcontainer Image (Only When `.devcontainer/Dockerfile` Changes)

```powershell
docker compose build devcontainer
```

## 2. Run Full 12-Module Java 25 Maven Suite

Compiles all modules with `--release 25 --enable-preview` and runs all unit, RocksDB ETL, WireMock, `StructuredTaskScope`, and adversarial guardrail (`ADV-01`–`ADV-10`) tests (automatically excluding `@Tag("llm-eval")`):

```powershell
docker compose run --rm devcontainer mvn test -B
```

## 3. Run Targeted Module or Test Class (PowerShell Quoting)

On Windows PowerShell, quote any `-D` option containing dots (`.`) so PowerShell does not split the argument:

```powershell
# Example: Run only triage agent tests
docker compose run --rm devcontainer mvn test -B -pl sanctions-triage-agent -am '-Dsurefire.failIfNoSpecifiedTests=false'

# Example: Run a single test class
docker compose run --rm devcontainer mvn test -B -pl sanctions-screening-engine -am '-Dtest=DeterministicScoringEngineTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

## 4. Run PostgreSQL 17 Testcontainers Integration Tests

`docker-compose.yml` mounts `/var/run/docker.sock:/var/run/docker.sock` on `devcontainer` so Testcontainers can launch `postgres:17-alpine` directly:

```powershell
docker compose run --rm devcontainer mvn test -B -pl sanctions-persistence -am '-Dtest=AuditImmutabilityAndPartitionIT' '-Dsurefire.failIfNoSpecifiedTests=false'
```

Verify output confirms:
- All 11 Flyway migrations (`V001`–`V011`) succeeded.
- `AuditImmutabilityAndPartitionIT` ran **5 tests, 0 failures, 0 errors**.

## 5. Build & Test Vue 3 Frontend (`sanctions-ui`)

```powershell
# Install dependencies (first run or after package.json changes)
docker compose run --rm -w /workspace/sanctions-ui devcontainer npm install --no-audit --no-fund

# Run Vitest unit/component tests + TypeScript typecheck + production Vite bundle
docker compose run --rm -w /workspace/sanctions-ui devcontainer sh -c "npm test -- --run && npm run build"
```

## 6. Common Troubleshooting

- **WireMock `Received RST_STREAM: Stream cancelled`:** Ensure test `RestClient` uses `JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build())`.
- **Mockito inline agent errors on Java 25:** Prefer lightweight in-memory fakes/stubs implementing domain SPI interfaces (`AuthStore`, `WhitelistPort`, `CorporateRegistryPort`, `CandidateRecallPort`) over Mockito inline interface mocking.
- **LangGraph4j `NotSerializableException`:** Ensure every record placed in `TriageAgentState` implements `java.io.Serializable`.
