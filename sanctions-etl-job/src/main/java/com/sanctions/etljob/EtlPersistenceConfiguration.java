package com.sanctions.etljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.persistence.security.RlsSessionBinder;
import com.sanctions.persistence.version.DatasetVersionRepository;
import com.sanctions.persistence.version.EntityHashDiffRepository;
import com.sanctions.persistence.version.WhitelistRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Wires PostgreSQL dataset version tracking, entity content-hash storage, ownership edges,
 * and RLS-bound delta whitelist invalidation whenever {@code sanctions.etl.persistence.enabled=true}
 * (the default for non-{@code --dry-run} / non-{@code --skip-db} runs).
 */
@Configuration
@ConditionalOnProperty(name = "sanctions.etl.persistence.enabled", havingValue = "true", matchIfMissing = true)
public class EtlPersistenceConfiguration {

    @Bean
    DatasetVersionRepository datasetVersionRepository(JdbcClient jdbcClient) {
        return new DatasetVersionRepository(jdbcClient);
    }

    @Bean
    EntityHashDiffRepository entityHashDiffRepository(JdbcClient jdbcClient, JdbcTemplate jdbcTemplate) {
        return new EntityHashDiffRepository(jdbcClient, jdbcTemplate);
    }

    @Bean
    WhitelistRepository whitelistRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        return new WhitelistRepository(jdbcClient, objectMapper);
    }

    @Bean
    RlsSessionBinder rlsSessionBinder(JdbcClient jdbcClient) {
        return new RlsSessionBinder(jdbcClient);
    }

    @Bean
    DatasetPersistencePort postgresDatasetPersistenceAdapter(
            DatasetVersionRepository datasetVersionRepository,
            EntityHashDiffRepository entityHashDiffRepository,
            WhitelistRepository whitelistRepository,
            RlsSessionBinder rlsSessionBinder,
            PlatformTransactionManager transactionManager
    ) {
        return new PostgresDatasetPersistenceAdapter(
                datasetVersionRepository,
                entityHashDiffRepository,
                whitelistRepository,
                rlsSessionBinder,
                new TransactionTemplate(transactionManager)
        );
    }
}
