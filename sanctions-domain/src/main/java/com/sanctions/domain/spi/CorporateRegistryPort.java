package com.sanctions.domain.spi;

import java.util.Optional;

public interface CorporateRegistryPort {
    Optional<CorporateRegistryRecord> lookupCompany(String companyName, String countryCode);

    record CorporateRegistryRecord(
            String legalName,
            String registrationNumber,
            String jurisdictionCountry,
            String status,
            String incorporationDate,
            String registeredAddress,
            String registrySource
    ) {}
}
