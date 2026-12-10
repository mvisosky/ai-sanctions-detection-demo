package com.sanctions.api.integration;

import com.sanctions.domain.compliance.DatasetVersionRecord;
import com.sanctions.domain.compliance.MerchantPolicyConfig;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.ScreeningResult;
import com.sanctions.persistence.version.DatasetVersionRepository;
import com.sanctions.screening.TwoStageScreeningService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Primary {@link ScreeningEngineGateway} bridging {@code sanctions-api-app} directly to
 * {@link TwoStageScreeningService} and resolving the active OpenSanctions {@code dataset_version_id}.
 */
@Component
@Primary
@ConditionalOnBean(TwoStageScreeningService.class)
public class TwoStageScreeningEngineGateway implements ScreeningEngineGateway {

    private final TwoStageScreeningService screeningService;
    private final ObjectProvider<DatasetVersionRepository> datasetVersionRepoProvider;

    public TwoStageScreeningEngineGateway(TwoStageScreeningService screeningService,
                                          ObjectProvider<DatasetVersionRepository> datasetVersionRepoProvider) {
        this.screeningService = screeningService;
        this.datasetVersionRepoProvider = datasetVersionRepoProvider;
    }

    @Override
    public ScreeningResult screen(ScreeningRequest request, MerchantPolicyConfig policyConfig) {
        String datasetVersionId = TwoStageScreeningService.UNKNOWN_DATASET_VERSION;
        DatasetVersionRepository versionRepo = datasetVersionRepoProvider.getIfAvailable();
        if (versionRepo != null) {
            datasetVersionId = versionRepo.findActive()
                    .map(DatasetVersionRecord::datasetVersionId)
                    .orElse(TwoStageScreeningService.UNKNOWN_DATASET_VERSION);
        }
        return screeningService.screen(request, policyConfig, datasetVersionId);
    }
}
