package com.sanctions.etljob;

import com.sanctions.etljob.SanctionsEtlJobRunner.JobExecutionResult;
import com.sanctions.etljob.SanctionsEtlJobRunner.JobParameters;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/**
 * Standalone Spring Boot CLI application for executing the two-pass OpenSanctions RocksDB ETL,
 * atomic OpenSearch index swap, PostgreSQL dataset version registration, and delta whitelist invalidation.
 *
 * <p>CLI flags:
 * <ul>
 *   <li>{@code --manifest-path=/path/to/index.json}</li>
 *   <li>{@code --ftm-path=/path/to/entities.ftm.json}</li>
 *   <li>{@code --dry-run} (optional; runs full two-pass RocksDB pipeline without mutating OpenSearch or PostgreSQL)</li>
 *   <li>{@code --skip-db} (optional; runs OpenSearch indexing/swap without connecting to PostgreSQL)</li>
 *   <li>{@code --opensearch-uri=http://localhost:9200} (optional override)</li>
 *   <li>{@code --shards=1} / {@code --replicas=0} (optional overrides)</li>
 * </ul>
 */
@SpringBootApplication
public class SanctionsEtlJobApplication {

    private static final Logger log = LoggerFactory.getLogger(SanctionsEtlJobApplication.class);

    private static final String JDBC_AUTOCONFIG_EXCLUSIONS = String.join(",",
            "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
            "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration",
            "org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration",
            "org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration",
            "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration"
    );

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(SanctionsEtlJobApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        int exitCode = SpringApplication.exit(app.run(effectiveArgs(args)));
        System.exit(exitCode);
    }

    static String[] effectiveArgs(String[] args) {
        List<String> effective = args == null ? new ArrayList<>() : new ArrayList<>(Arrays.asList(args));
        if (shouldDisablePersistence(args)) {
            effective.add("--spring.autoconfigure.exclude=" + JDBC_AUTOCONFIG_EXCLUSIONS);
            effective.add("--sanctions.etl.persistence.enabled=false");
        }
        return effective.toArray(String[]::new);
    }

    static boolean shouldDisablePersistence(String[] args) {
        if ("false".equalsIgnoreCase(System.getenv("SANCTIONS_ETL_PERSISTENCE_ENABLED"))) {
            return true;
        }
        if (args == null) {
            return false;
        }
        for (String arg : args) {
            if (arg == null) {
                continue;
            }
            String trimmed = arg.trim();
            if ("--dry-run".equals(trimmed)
                    || "--dry-run=true".equalsIgnoreCase(trimmed)
                    || "--skip-db".equals(trimmed)
                    || "--skip-db=true".equalsIgnoreCase(trimmed)
                    || "--sanctions.etl.persistence.enabled=false".equalsIgnoreCase(trimmed)) {
                return true;
            }
        }
        return false;
    }

    @Bean
    CommandLineRunner etlCommandLineRunner(ApplicationArguments appArgs, SanctionsEtlJobRunner runner) {
        return args -> {
            String manifestArg = firstOptionValue(appArgs, "manifest-path");
            String ftmArg = firstOptionValue(appArgs, "ftm-path");
            if (manifestArg == null || ftmArg == null) {
                log.warn("No --manifest-path or --ftm-path provided; skipping ETL run. "
                        + "Usage: --manifest-path=<index.json> --ftm-path=<entities.ftm.json> [--dry-run] [--skip-db]");
                return;
            }

            boolean dryRun = isBooleanFlag(appArgs, "dry-run");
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
            log.info("Finished Sanctions ETL Job: datasetVersionId={}, physicalIndex={}, dryRun={}, emittedDocs={}, "
                            + "invalidatedWhitelists={}",
                    result.datasetVersionId(),
                    result.physicalIndexName(),
                    result.dryRun(),
                    result.ingestionSummary().documentsEmitted(),
                    result.deltaInvalidationSummary() != null
                            ? result.deltaInvalidationSummary().invalidatedWhitelistEntries()
                            : 0);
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

    private static boolean isBooleanFlag(ApplicationArguments args, String optionName) {
        if (!args.containsOption(optionName)) {
            return false;
        }
        var values = args.getOptionValues(optionName);
        if (values == null || values.isEmpty()) {
            return true; // bare flag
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
