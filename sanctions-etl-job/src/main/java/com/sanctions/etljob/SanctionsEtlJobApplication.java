package com.sanctions.etljob;

import com.sanctions.etljob.SanctionsEtlJobRunner.JobExecutionResult;
import com.sanctions.etljob.SanctionsEtlJobRunner.JobParameters;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Standalone Spring Boot CLI application for executing the two-pass OpenSanctions RocksDB ETL
 * and atomic OpenSearch index swap.
 *
 * <p>CLI flags:
 * <ul>
 *   <li>{@code --manifest-path=/path/to/index.json}</li>
 *   <li>{@code --ftm-path=/path/to/entities.ftm.json}</li>
 *   <li>{@code --dry-run} (optional; runs full two-pass RocksDB pipeline without mutating OpenSearch)</li>
 *   <li>{@code --opensearch-uri=http://localhost:9200} (optional override)</li>
 *   <li>{@code --shards=1} / {@code --replicas=0} (optional overrides)</li>
 * </ul>
 */
@SpringBootApplication(exclude = {
        DataSourceAutoConfiguration.class,
        FlywayAutoConfiguration.class
})
public class SanctionsEtlJobApplication {

    private static final Logger log = LoggerFactory.getLogger(SanctionsEtlJobApplication.class);

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(SanctionsEtlJobApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        int exitCode = SpringApplication.exit(app.run(args));
        System.exit(exitCode);
    }

    @Bean
    CommandLineRunner etlCommandLineRunner(ApplicationArguments appArgs, SanctionsEtlJobRunner runner) {
        return args -> {
            String manifestArg = firstOptionValue(appArgs, "manifest-path");
            String ftmArg = firstOptionValue(appArgs, "ftm-path");
            if (manifestArg == null || ftmArg == null) {
                log.warn("No --manifest-path or --ftm-path provided; skipping ETL run. "
                        + "Usage: --manifest-path=<index.json> --ftm-path=<entities.ftm.json> [--dry-run]");
                return;
            }

            boolean dryRun = isDryRun(appArgs);
            String opensearchUri = firstOptionValue(appArgs, "opensearch-uri");
            int shards = parseIntOption(appArgs, "shards", -1);
            int replicas = parseIntOption(appArgs, "replicas", -1);

            JobParameters params = new JobParameters(
                    Path.of(manifestArg),
                    Path.of(ftmArg),
                    dryRun,
                    opensearchUri,
                    shards,
                    replicas
            );
            JobExecutionResult result = runner.run(params);
            log.info("Finished Sanctions ETL Job: datasetVersionId={}, physicalIndex={}, dryRun={}, emittedDocs={}",
                    result.datasetVersionId(),
                    result.physicalIndexName(),
                    result.dryRun(),
                    result.ingestionSummary().documentsEmitted());
        };
    }

    private static String firstOptionValue(ApplicationArguments args, String optionName) {
        if (!args.containsOption(optionName)) {
            return null;
        }
        var values = args.getOptionValues(optionName);
        if (values == null || values.isEmpty()) {
            return null;
        }
        String first = values.getFirst();
        return (first == null || first.isBlank()) ? null : first.trim();
    }

    private static boolean isDryRun(ApplicationArguments args) {
        if (!args.containsOption("dry-run")) {
            return false;
        }
        var values = args.getOptionValues("dry-run");
        if (values == null || values.isEmpty()) {
            return true; // bare --dry-run flag
        }
        String val = values.getFirst();
        return val == null || val.isBlank() || Boolean.parseBoolean(val.trim());
    }

    private static int parseIntOption(ApplicationArguments args, String optionName, int defaultValue) {
        String val = firstOptionValue(args, optionName);
        if (val == null) {
            return defaultValue;
        }
        return Integer.parseInt(val);
    }
}
