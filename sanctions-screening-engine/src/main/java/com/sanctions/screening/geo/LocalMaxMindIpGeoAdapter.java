package com.sanctions.screening.geo;

import com.maxmind.geoip2.DatabaseReader;
import com.maxmind.geoip2.exception.GeoIp2Exception;
import com.maxmind.geoip2.model.CityResponse;
import com.maxmind.geoip2.model.CountryResponse;
import com.sanctions.domain.spi.IpGeoPort;
import jakarta.annotation.PreDestroy;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Local MaxMind GeoIP2 (.mmdb) adapter implementing {@link IpGeoPort}.
 * Loads the configured {@code .mmdb} file via {@link DatabaseReader} if present on disk,
 * and falls back cleanly to an in-memory override map for offline local development and unit tests.
 */
@Component
public class LocalMaxMindIpGeoAdapter implements IpGeoPort, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LocalMaxMindIpGeoAdapter.class);

    public static final String SOURCE_MMDB = "MAXMIND_LOCAL_MMDB";
    public static final String SOURCE_OVERRIDE = "IN_MEMORY_OVERRIDE";

    private final DatabaseReader databaseReader;
    private final Map<String, IpGeoLocation> overrides = new ConcurrentHashMap<>();

    @Autowired
    public LocalMaxMindIpGeoAdapter(
            @Value("${sanctions.geoip.mmdb-path:}") String mmdbPath
    ) {
        this(mmdbPath == null || mmdbPath.isBlank() ? null : Path.of(mmdbPath.trim()), Map.of());
    }

    public LocalMaxMindIpGeoAdapter(Path mmdbPath, Map<String, IpGeoLocation> initialOverrides) {
        if (initialOverrides != null) {
            initialOverrides.forEach((ip, loc) -> {
                if (ip != null && !ip.isBlank() && loc != null) {
                    overrides.put(ip.trim(), loc);
                }
            });
        }
        this.databaseReader = tryOpenReader(mmdbPath);
    }

    public static LocalMaxMindIpGeoAdapter offlineWithOverrides(Map<String, IpGeoLocation> overrides) {
        return new LocalMaxMindIpGeoAdapter(null, overrides);
    }

    public void registerOverride(String ipAddress, String countryIso, String regionName, String cityName) {
        Objects.requireNonNull(ipAddress, "ipAddress must not be null");
        String trimmed = ipAddress.trim();
        overrides.put(trimmed, new IpGeoLocation(trimmed, countryIso, regionName, cityName, SOURCE_OVERRIDE));
    }

    public boolean isMmdbLoaded() {
        return databaseReader != null;
    }

    @Override
    public Optional<IpGeoLocation> resolveIp(String ipAddress) {
        if (ipAddress == null || ipAddress.isBlank()) {
            return Optional.empty();
        }
        String trimmed = ipAddress.trim();
        IpGeoLocation override = overrides.get(trimmed);
        if (override != null) {
            return Optional.of(override);
        }
        if (databaseReader == null) {
            return Optional.empty();
        }
        try {
            InetAddress inetAddress = InetAddress.getByName(trimmed);
            return lookupInReader(trimmed, inetAddress);
        } catch (IOException | GeoIp2Exception ex) {
            log.debug("Could not resolve IP {} via MaxMind MMDB: {}", trimmed, ex.getMessage());
            return Optional.empty();
        }
    }

    private Optional<IpGeoLocation> lookupInReader(String rawIp, InetAddress inetAddress)
            throws IOException, GeoIp2Exception {
        try {
            Optional<CityResponse> cityOpt = databaseReader.tryCity(inetAddress);
            if (cityOpt.isPresent()) {
                CityResponse cityResp = cityOpt.get();
                String countryIso = cityResp.getCountry() != null ? cityResp.getCountry().getIsoCode() : null;
                String regionName = cityResp.getMostSpecificSubdivision() != null
                        ? cityResp.getMostSpecificSubdivision().getName()
                        : null;
                String cityName = cityResp.getCity() != null ? cityResp.getCity().getName() : null;
                if (countryIso != null || regionName != null || cityName != null) {
                    return Optional.of(new IpGeoLocation(rawIp, countryIso, regionName, cityName, SOURCE_MMDB));
                }
            }
            return Optional.empty();
        } catch (UnsupportedOperationException countryDbFallback) {
            Optional<CountryResponse> countryOpt = databaseReader.tryCountry(inetAddress);
            if (countryOpt.isPresent() && countryOpt.get().getCountry() != null) {
                String countryIso = countryOpt.get().getCountry().getIsoCode();
                if (countryIso != null) {
                    return Optional.of(new IpGeoLocation(rawIp, countryIso, null, null, SOURCE_MMDB));
                }
            }
            return Optional.empty();
        }
    }

    private static DatabaseReader tryOpenReader(Path mmdbPath) {
        if (mmdbPath == null) {
            log.info("No MaxMind MMDB path configured; LocalMaxMindIpGeoAdapter running in offline/override mode");
            return null;
        }
        if (!Files.isRegularFile(mmdbPath)) {
            log.info("MaxMind MMDB file not found at {}; LocalMaxMindIpGeoAdapter running in offline/override mode",
                    mmdbPath.toAbsolutePath());
            return null;
        }
        try {
            File file = mmdbPath.toFile();
            DatabaseReader reader = new DatabaseReader.Builder(file).build();
            log.info("Loaded MaxMind GeoIP2 MMDB from {}", mmdbPath.toAbsolutePath());
            return reader;
        } catch (IOException ex) {
            log.warn("Failed to open MaxMind MMDB at {} ({}); falling back to offline/override mode",
                    mmdbPath.toAbsolutePath(), ex.getMessage());
            return null;
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (databaseReader != null) {
            try {
                databaseReader.close();
            } catch (IOException ex) {
                log.debug("Ignoring DatabaseReader close error", ex);
            }
        }
    }
}
