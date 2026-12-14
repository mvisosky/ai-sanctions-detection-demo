package com.sanctions.domain.screening;

import java.io.Serializable;

/**
 * One auditable reason behind a Stage 2 name score: which part of the screened name was aligned
 * with which part of the listed name, through which channel, and how strongly.
 *
 * <p>{@code queryToken} is buyer-controlled input. It is persisted in the audit breakdown and shown
 * to analysts, but must not be interpolated into an LLM prompt without
 * {@code UntrustedDataXmlSanitizer}.
 */
public record NameMatchEvidence(
        String queryToken,
        String candidateToken,
        NameMatchChannel channel,
        double similarity,
        String detail
) implements Serializable {}
