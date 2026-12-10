package com.sanctions.domain.screening;

public enum EntitySchemaType {
    PERSON,
    COMPANY,
    ORGANIZATION,
    LEGAL_ENTITY,
    VESSEL;

    public boolean isCorporate() {
        return this == COMPANY || this == ORGANIZATION || this == LEGAL_ENTITY;
    }

    public static EntitySchemaType fromFtMSchema(String schema) {
        if (schema == null) {
            return LEGAL_ENTITY;
        }
        return switch (schema.trim()) {
            case "Person" -> PERSON;
            case "Company" -> COMPANY;
            case "Organization" -> ORGANIZATION;
            case "Vessel" -> VESSEL;
            default -> LEGAL_ENTITY;
        };
    }
}
