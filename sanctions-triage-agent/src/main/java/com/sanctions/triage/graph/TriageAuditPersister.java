package com.sanctions.triage.graph;

import com.sanctions.domain.triage.TriageRunRecord;

/**
 * Audit persistence hook invoked by the {@code PERSIST_AUDIT_LOG} graph node to append an immutable
 * {@link TriageRunRecord} (wired to {@code TriageAgentRunRepository} in {@code sanctions-api-app}).
 */
@FunctionalInterface
public interface TriageAuditPersister {
    void persist(TriageRunRecord record);
}
