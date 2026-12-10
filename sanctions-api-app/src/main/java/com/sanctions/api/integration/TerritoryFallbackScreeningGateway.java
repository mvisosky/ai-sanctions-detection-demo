package com.sanctions.api.integration;

import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.domain.screening.ScreeningStatus;
import com.sanctions.persistence.version.DatasetVersionRepository;
import com.sanctions.screening.geo.SanctionedTerritoryEvaluator;
import com.sanctions.screening.geo.SanctionedTerritoryEvaluator.TerritoryEvaluation;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Service;

/**
 * Default {@link ScreeningEngineGateway} backed by Stage 0 {@link SanctionedTerritoryEvaluator}.
 * Replaced automatically when a full TwoStageScreeningService-backed gateway bean is active.
 */
@Service
@ConditionalOnMissingBean(ScreeningEngineGateway.class)
public class TerritoryFallbackScreeningGateway implements ScreeningEngineGateway {

    private final SanctionedTerritoryEvaluator territoryEvaluator;
    private final DatasetVersionRepository datasetVersionRepository;

    public TerritoryFallbackScreeningGateway(
            SanctionedTerritoryEvaluator territoryEvaluator,
            ObjectProvider<DatasetVersionRepository> datasetVersionRepositoryProvider) {
        this.territoryEvaluator = territoryEvaluator;
        this.datasetVersionRepository = datasetVersionRepositoryProvider.getIfAvailable();
    }

    @Override
    public ScreeningResult screen(ScreeningRequest request, MerchantPolicyConfig policyConfig) {
        long start = System.nanoTime();
        TerritoryEvaluation territory = territoryEvaluator.evaluate(request);
        String versionId = datasetVersionRepository != null
                ? datasetVersionRepository.findActive().map(v -> v.datasetVersionId()).orElse("local-dev")
                : "local-dev";
        long elapsedMs = Math.max(1L, (System.nanoTime() - start) / 1_000_000L);

        if (territory.sanctionedTerritoryHit()) {
            return new ScreeningResult(
                    UUID.randomUUID(),
                    versionId,
                    ScreeningStatus.HELD_SANCTIONED_TERRITORY,
                    1.0,
                    null,
                    List.of(),
                    true,
                    territory.reason(),
                    territory.transshipmentRiskLevel(),
                    0L,
                    elapsedMs,
                    Instant.now()
            );
        }

        return new ScreeningResult(
                UUID.randomUUID(),
                versionId,
                ScreeningStatus.CLEARED,
                0.0,
                null,
                List.of(),
                false,
                null,
                territory.transshipmentRiskLevel(),
                0L,
                elapsedMs,
                Instant.now()
        );
    }
}
