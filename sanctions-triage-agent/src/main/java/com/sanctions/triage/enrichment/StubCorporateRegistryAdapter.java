package com.sanctions.triage.enrichment;

import com.sanctions.domain.spi.CorporateRegistryPort;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Deterministic local/dev {@link CorporateRegistryPort} adapter with realistic corporate registry
 * fixtures plus injectable latency, failure, and unavailability toggles for chaos and adversarial tests.
 */
@Component
public class StubCorporateRegistryAdapter implements CorporateRegistryPort {

    private final Map<String, CorporateRegistryRecord> fixtures = new ConcurrentHashMap<>();
    private volatile Duration simulatedDelay = Duration.ZERO;
    private volatile boolean simulateFailure = false;
    private volatile String failureMessage = "Simulated corporate registry failure";
    private volatile boolean forceUnavailable = false;

    public StubCorporateRegistryAdapter() {
        seedDefaultFixtures();
    }

    private void seedDefaultFixtures() {
        registerFixture(
                "Acme Industrial Supply LLC",
                "US",
                new CorporateRegistryRecord(
                        "Acme Industrial Supply LLC",
                        "DE-4928174",
                        "US",
                        "ACTIVE",
                        "2014-03-19",
                        "1209 Orange Street, Wilmington, DE 19801, US",
                        "DELAWARE_SECRETARY_OF_STATE"
                )
        );
        registerFixture(
                "Nordic Precision Components GmbH",
                "DE",
                new CorporateRegistryRecord(
                        "Nordic Precision Components GmbH",
                        "HRB-184920-B",
                        "DE",
                        "ACTIVE",
                        "2011-09-04",
                        "Friedrichstrasse 95, 10117 Berlin, DE",
                        "HANDELSREGISTER_DE"
                )
        );
        registerFixture(
                "Blue Harbor Logistics Ltd",
                "GB",
                new CorporateRegistryRecord(
                        "Blue Harbor Logistics Ltd",
                        "UK-09482711",
                        "GB",
                        "ACTIVE",
                        "2015-03-12",
                        "22 Bishopsgate, London EC2N 4BQ, GB",
                        "UK_COMPANIES_HOUSE"
                )
        );
        registerFixture(
                "Vortex Trading FZE",
                "AE",
                new CorporateRegistryRecord(
                        "Vortex Trading FZE",
                        "JAFZA-884102",
                        "AE",
                        "ACTIVE",
                        "2023-07-15",
                        "Jebel Ali Free Zone, Dubai, AE",
                        "UAE_JAFZA_REGISTRY"
                )
        );
        registerFixture(
                "Vanguard Medical Devices Inc",
                "US",
                new CorporateRegistryRecord(
                        "Vanguard Medical Devices Inc",
                        "CA-C3920184",
                        "US",
                        "ACTIVE",
                        "2016-11-02",
                        "400 Castro Street, Mountain View, CA 94041, US",
                        "CALIFORNIA_SECRETARY_OF_STATE"
                )
        );
    }

    public void registerFixture(String companyName, String countryCode, CorporateRegistryRecord record) {
        if (companyName == null || companyName.isBlank() || record == null) {
            return;
        }
        String normalizedCountry = countryCode == null ? "" : countryCode.trim().toUpperCase(Locale.ROOT);
        fixtures.put(key(companyName, normalizedCountry), record);
        fixtures.putIfAbsent(key(companyName, ""), record);
    }

    public void setSimulatedDelay(Duration simulatedDelay) {
        this.simulatedDelay = simulatedDelay == null ? Duration.ZERO : simulatedDelay;
    }

    public void setSimulateFailure(boolean simulateFailure, String failureMessage) {
        this.simulateFailure = simulateFailure;
        if (failureMessage != null && !failureMessage.isBlank()) {
            this.failureMessage = failureMessage;
        }
    }

    public void setForceUnavailable(boolean forceUnavailable) {
        this.forceUnavailable = forceUnavailable;
    }

    public void resetChaosControls() {
        this.simulatedDelay = Duration.ZERO;
        this.simulateFailure = false;
        this.failureMessage = "Simulated corporate registry failure";
        this.forceUnavailable = false;
    }

    @Override
    public Optional<CorporateRegistryRecord> lookupCompany(String companyName, String countryCode) {
        Duration delay = this.simulatedDelay;
        if (delay != null && !delay.isZero() && !delay.isNegative()) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Corporate registry lookup interrupted while waiting", e);
            }
        }
        if (this.simulateFailure) {
            throw new IllegalStateException(this.failureMessage);
        }
        if (this.forceUnavailable || companyName == null || companyName.isBlank()) {
            return Optional.empty();
        }
        String normalizedCountry = countryCode == null ? "" : countryCode.trim().toUpperCase(Locale.ROOT);
        CorporateRegistryRecord exact = fixtures.get(key(companyName, normalizedCountry));
        if (exact != null) {
            return Optional.of(exact);
        }
        return Optional.ofNullable(fixtures.get(key(companyName, "")));
    }

    private static String key(String companyName, String countryCode) {
        return companyName.trim().toLowerCase(Locale.ROOT) + "|" + countryCode;
    }
}
