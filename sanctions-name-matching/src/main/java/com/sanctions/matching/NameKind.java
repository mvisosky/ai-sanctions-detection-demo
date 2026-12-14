package com.sanctions.matching;

import com.sanctions.domain.screening.EntitySchemaType;

/**
 * How a name should be read. Nicknames and honorifics only make sense for people; legal forms,
 * stemming and business concepts only for organisations.
 */
public enum NameKind {
    PERSON,
    ORGANIZATION,
    /** Vessels and anything untyped: neither person nor organisation rules apply. */
    OTHER;

    public static NameKind of(EntitySchemaType schemaType) {
        if (schemaType == null) {
            return OTHER;
        }
        if (schemaType == EntitySchemaType.PERSON) {
            return PERSON;
        }
        return schemaType.isCorporate() ? ORGANIZATION : OTHER;
    }
}
