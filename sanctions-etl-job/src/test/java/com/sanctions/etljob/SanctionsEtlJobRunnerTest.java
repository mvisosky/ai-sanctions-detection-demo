package com.sanctions.etljob;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.etljob.SanctionsEtlJobRunner.JobExecutionResult;
import com.sanctions.etljob.SanctionsEtlJobRunner.JobParameters;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SanctionsEtlJobRunnerTest {

    @Test
    void dryRunExecutesFullTwoPassPipelineWithoutOpenSearch(@TempDir Path tempDir) throws Exception {
        Path manifestFile = tempDir.resolve("index.json");
        Files.writeString(manifestFile, """
                {
                  "name": "sanctions",
                  "version": "20261210120000-test",
                  "last_export": "2026-12-10T12:00:00Z",
                  "entity_count": 1
                }
                """);

        Path ftmFile = tempDir.resolve("entities.ftm.json");
        Files.writeString(ftmFile, """
                {"id":"ent-1","caption":"Acme Sanctions LLC","schema":"Company","datasets":["us_ofac_sdn"],"properties":{"name":["Acme Sanctions LLC"],"country":["ru"],"topics":["sanction"]}}
                {"id":"sanc-1","schema":"Sanction","datasets":["us_ofac_sdn"],"properties":{"entity":["ent-1"],"program":["SDGT"]}}
                """);

        SanctionsEtlJobRunner runner = new SanctionsEtlJobRunner(
                new ObjectMapper(), "http://localhost:9200", "", "", 1, 0);

        JobExecutionResult result = runner.run(new JobParameters(
                manifestFile, ftmFile, true, null, 1, 0));

        assertThat(result.dryRun()).isTrue();
        assertThat(result.datasetVersionId()).startsWith("os-2026-12-10T1200Z-");
        assertThat(result.physicalIndexName()).isNull();
        assertThat(result.ingestionSummary().documentsEmitted()).isEqualTo(1L);
        assertThat(result.ingestionSummary().sanctionEdgesIndexed()).isEqualTo(1L);
        assertThat(result.ingestionSummary().contentHashesByCanonicalId()).containsKey("ent-1");
    }
}
