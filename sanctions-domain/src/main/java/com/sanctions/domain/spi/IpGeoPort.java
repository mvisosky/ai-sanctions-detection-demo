package com.sanctions.domain.spi;

import java.util.Optional;

public interface IpGeoPort {
    Optional<IpGeoLocation> resolveIp(String ipAddress);

    record IpGeoLocation(
            String ipAddress,
            String countryIsoCode,
            String regionName,
            String cityName,
            String source
    ) {}
}
