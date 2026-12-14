package com.sanctions.etl.transform;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import java.util.Objects;

/**
 * What the ETL writes to OpenSearch for one entity: the domain document plus its derived search
 * fields, serialized as a single flat JSON object.
 */
public record IndexableEntity(
        @JsonUnwrapped SanctionedEntityDocument document,
        @JsonUnwrapped NameSearchFields searchFields
) {
    public IndexableEntity {
        Objects.requireNonNull(document, "document must not be null");
        Objects.requireNonNull(searchFields, "searchFields must not be null");
    }
}
