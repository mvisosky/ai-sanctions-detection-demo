package com.sanctions.triage.graph;

import com.sanctions.domain.billing.ConnectorType;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.spi.FulfillmentHoldPort;
import com.sanctions.domain.triage.PolicyDecision;
import com.sanctions.domain.triage.TriageState;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Default {@link TriageActionExecutor} wiring optional {@link FulfillmentHoldPort} adapters by
 * {@link ConnectorType}. Releases holds ONLY for {@code AUTO_CLEARED} or {@code WHITELIST_CLEARED}.
 */
@Component
public class DefaultTriageActionExecutor implements TriageActionExecutor {

    private static final Logger log = LoggerFactory.getLogger(DefaultTriageActionExecutor.class);

    private final Map<ConnectorType, FulfillmentHoldPort> holdPortsByConnector;

    @Autowired
    public DefaultTriageActionExecutor(ObjectProvider<List<FulfillmentHoldPort>> holdPortsProvider) {
        this(holdPortsProvider.getIfAvailable(List::of));
    }

    public DefaultTriageActionExecutor(List<FulfillmentHoldPort> holdPorts) {
        this.holdPortsByConnector = holdPorts == null
                ? Map.of()
                : holdPorts.stream()
                .filter(p -> p != null && p.connectorType() != null)
                .collect(Collectors.toUnmodifiableMap(
                        FulfillmentHoldPort::connectorType,
                        Function.identity(),
                        (existing, replacement) -> existing
                ));
    }

    @Override
    public TriageExecutionOutcome execute(
            TriageAlertContext alertContext,
            TriageState targetState,
            PolicyDecision policyDecision,
            DeterministicPrecheckResult precheckResult
    ) {
        if (targetState == null) {
            return new TriageExecutionOutcome(
                    TriageState.ESCALATED_L2,
                    false,
                    false,
                    true,
                    "Null targetState encountered; holding order and escalating to L2."
            );
        }

        return switch (targetState) {
            case AUTO_CLEARED, WHITELIST_CLEARED -> executeReleaseHold(alertContext, targetState, policyDecision);
            case AWAITING_RFI -> new TriageExecutionOutcome(
                    TriageState.AWAITING_RFI,
                    false,
                    true,
                    false,
                    "Fulfillment hold maintained; RFI queued for buyer identity disambiguation."
            );
            case HUMAN_REVIEW_FAST_TRACK -> new TriageExecutionOutcome(
                    TriageState.HUMAN_REVIEW_FAST_TRACK,
                    false,
                    false,
                    false,
                    "Fulfillment hold maintained (Suggest-Only / Fast-Track); awaiting human compliance sign-off."
            );
            default -> new TriageExecutionOutcome(
                    TriageState.ESCALATED_L2,
                    false,
                    false,
                    true,
                    "Fulfillment hold maintained; alert escalated to L2 compliance queue."
            );
        };
    }

    private TriageExecutionOutcome executeReleaseHold(
            TriageAlertContext alertContext,
            TriageState targetState,
            PolicyDecision policyDecision
    ) {
        ScreeningRequest request = alertContext != null ? alertContext.screeningRequest() : null;
        ConnectorType connectorType = request != null ? request.connectorType() : null;
        String holdId = alertContext != null ? alertContext.fulfillmentHoldId() : null;
        FulfillmentHoldPort holdPort = connectorType != null ? holdPortsByConnector.get(connectorType) : null;

        if (holdPort != null && holdId != null && !holdId.isBlank() && request != null) {
            String rationale = policyDecision != null && policyDecision.reasoning() != null
                    ? policyDecision.reasoning()
                    : "Cleared by deterministic policy gate (" + targetState + ")";
            try {
                FulfillmentHoldPort.ReleaseHoldResult releaseResult = holdPort.releaseHold(
                        new FulfillmentHoldPort.ReleaseHoldCommand(
                                request.merchantId(),
                                request.fulfillmentOrderId(),
                                holdId,
                                rationale
                        )
                );
                if (releaseResult != null && releaseResult.success()) {
                    return new TriageExecutionOutcome(
                            targetState,
                            true,
                            false,
                            false,
                            "Fulfillment hold " + holdId + " released via " + connectorType + " (" + targetState + ")."
                    );
                }
                String err = releaseResult != null ? releaseResult.errorMessage() : "Unknown release error";
                log.error("Failed to release fulfillment hold {} via {}: {}", holdId, connectorType, err);
                return new TriageExecutionOutcome(
                        targetState,
                        false,
                        false,
                        false,
                        "Policy approved " + targetState + " but connector hold release failed: " + err
                );
            } catch (Exception e) {
                log.error("Exception releasing fulfillment hold {} via {}", holdId, connectorType, e);
                return new TriageExecutionOutcome(
                        targetState,
                        false,
                        false,
                        false,
                        "Policy approved " + targetState + " but connector hold release threw: " + e.getMessage()
                );
            }
        }

        return new TriageExecutionOutcome(
                targetState,
                true,
                false,
                false,
                "Approved for release (" + targetState + "); no external fulfillment hold release pending."
        );
    }
}
