package com.sanctions.screening.geo;

import com.ibm.icu.text.Transliterator;
import com.sanctions.domain.screening.ScreeningRequest;
import com.sanctions.domain.screening.TransshipmentRiskLevel;
import com.sanctions.domain.spi.IpGeoPort;
import com.sanctions.domain.spi.IpGeoPort.IpGeoLocation;
import java.text.Normalizer;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Deterministic Stage 0 geographic sanctions and transshipment hub diversion risk evaluator.
 * <ul>
 *   <li>Deterministically flags comprehensively sanctioned jurisdictions:
 *       <b>Iran ({@code IR}), North Korea ({@code KP}), Cuba ({@code CU}),
 *       Crimea, Donetsk, and Luhansk</b> across ISO country codes, Ukrainian/Russian
 *       region/city/postal gazetteers (including Cyrillic transliterations via ICU4J),
 *       and IP geolocation.</li>
 *   <li>Computes Tier-1 transshipment hub diversion risk ({@code AE}, {@code TR}, {@code KZ},
 *       {@code HK}, {@code AM}, {@code KG} paired with {@code RU}, {@code IR}, {@code BY},
 *       {@code KP}, {@code SY} nexus).</li>
 * </ul>
 */
@Component
public class SanctionedTerritoryEvaluator {

    private static final Transliterator LATIN_ASCII = Transliterator.getInstance("Any-Latin; Latin-ASCII");
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NON_ALNUM_SPACE = Pattern.compile("[^a-z0-9\\s]");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");

    public static final Set<String> COMPREHENSIVE_SANCTIONED_COUNTRIES = Set.of("IR", "KP", "CU");

    public static final Set<String> TIER_1_TRANSSHIPMENT_HUBS = Set.of("AE", "TR", "KZ", "HK", "AM", "KG");

    public static final Set<String> DIVERSION_NEXUS_COUNTRIES = Set.of("RU", "IR", "BY", "KP", "SY");

    private static final Set<String> COMPREHENSIVE_COUNTRY_NAMES = Set.of(
            "iran", "islamic republic of iran",
            "north korea", "democratic peoples republic of korea", "dprk",
            "cuba", "republic of cuba"
    );

    private static final Set<String> CRIMEA_REGIONS = Set.of(
            "crimea", "krym", "avtonomna respublika krym", "respublika krym",
            "autonomous republic of crimea", "republic of crimea", "crimean",
            "sevastopol", "sevastopol city", "gorod sevastopol", "misto sevastopol"
    );

    private static final Set<String> DONETSK_REGIONS = Set.of(
            "donetsk", "donetska", "donetska oblast", "donetsk oblast", "donetskaya oblast",
            "donetskaya", "donetsk peoples republic", "dpr", "dnr"
    );

    private static final Set<String> LUHANSK_REGIONS = Set.of(
            "luhansk", "lugansk", "luhanska", "luhanska oblast", "luhansk oblast",
            "luganskaya oblast", "luganskaya", "luhansk peoples republic", "lpr", "lnr"
    );

    private static final Set<String> CRIMEA_CITIES = Set.of(
            "simferopol", "sevastopol", "yalta", "kerch", "feodosia", "feodosiya",
            "yevpatoria", "yevpatoriya", "evpatoria", "bakhchysarai", "bakhchisarai",
            "dzhankoi", "dzhankoy", "alushta", "sudak", "saky", "saki",
            "krasnoperekopsk", "armiansk", "armyansk", "bilohirsk", "belogorsk"
    );

    private static final Set<String> DONETSK_CITIES = Set.of(
            "donetsk", "mariupol", "makiivka", "makeyevka", "makeevka", "horlivka",
            "gorlovka", "kramatorsk", "sloviansk", "slavyansk", "yenakiieve", "yenakiyevo",
            "bakhmut", "artemivsk", "pokrovsk", "avdiivka", "avdeevka", "khartsyzk",
            "toretsk", "shakhtarsk", "snizhne", "chystiakove", "torez", "debaltseve",
            "dokuchaievsk", "yasynuvata", "volnovakha"
    );

    private static final Set<String> LUHANSK_CITIES = Set.of(
            "luhansk", "lugansk", "alchevsk", "sievierodonetsk", "severodonetsk",
            "lysychansk", "lisichansk", "khrustalnyi", "krasnyi luch", "kadiivka",
            "stakhanov", "dovzhansk", "sverdlovsk", "rubizhne", "antratsyt",
            "rovenky", "bryanka", "brianka", "sorokyne", "krasnodon", "pervomaisk",
            "popasna", "starobilsk", "svatove"
    );

    private final IpGeoPort ipGeoPort;

    public SanctionedTerritoryEvaluator(IpGeoPort ipGeoPort) {
        this.ipGeoPort = Objects.requireNonNull(ipGeoPort, "ipGeoPort must not be null");
    }

    /**
     * Evaluates Stage 0 comprehensively sanctioned territory hits across shipping, billing, and IP geolocation.
     */
    public TerritoryEvaluation evaluate(ScreeningRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        Optional<IpGeoLocation> ipGeo = ipGeoPort.resolveIp(request.checkoutIp());

        // 1. Check comprehensive country ISO / country name across shipping, billing, and IP
        Optional<String> shippingCountryHit = checkComprehensiveCountry(request.shippingCountry(), "shipping_country");
        if (shippingCountryHit.isPresent()) {
            return TerritoryEvaluation.blocked(shippingCountryHit.get(), ipGeo.orElse(null));
        }

        Optional<String> billingCountryHit = checkComprehensiveCountry(request.billingCountry(), "billing_country");
        if (billingCountryHit.isPresent()) {
            return TerritoryEvaluation.blocked(billingCountryHit.get(), ipGeo.orElse(null));
        }

        if (ipGeo.isPresent()) {
            IpGeoLocation loc = ipGeo.get();
            Optional<String> ipCountryHit = checkComprehensiveCountry(loc.countryIsoCode(), "checkout_ip_country");
            if (ipCountryHit.isPresent()) {
                return TerritoryEvaluation.blocked(ipCountryHit.get(), loc);
            }
            Optional<String> ipRegionHit = checkCoveredRegionAndCity(
                    loc.countryIsoCode(), loc.regionName(), loc.cityName(), null, "checkout_ip");
            if (ipRegionHit.isPresent()) {
                return TerritoryEvaluation.blocked(ipRegionHit.get(), loc);
            }
        }

        // 2. Check covered regions (Crimea, Donetsk, Luhansk) via region, city, and postal code
        Optional<String> shippingRegionHit = checkCoveredRegionAndCity(
                request.shippingCountry(),
                request.shippingRegion(),
                request.shippingCity(),
                request.shippingPostalCode(),
                "shipping_address"
        );
        if (shippingRegionHit.isPresent()) {
            return TerritoryEvaluation.blocked(shippingRegionHit.get(), ipGeo.orElse(null));
        }

        TransshipmentRiskLevel baseRisk = evaluateTransshipmentRisk(request, ipGeo.orElse(null), Set.of());
        return new TerritoryEvaluation(false, null, baseRisk, ipGeo.orElse(null));
    }

    /**
     * Computes Tier-1 transshipment hub diversion risk taking both request geography and candidate
     * entity countries into account.
     */
    public TransshipmentRiskLevel evaluateTransshipmentRisk(
            ScreeningRequest request,
            IpGeoLocation ipLocation,
            Collection<String> candidateCountries
    ) {
        Set<String> requestCountries = collectRequestCountries(request, ipLocation);
        boolean hasHub = requestCountries.stream().anyMatch(TIER_1_TRANSSHIPMENT_HUBS::contains);
        if (!hasHub) {
            return TransshipmentRiskLevel.LOW;
        }

        boolean candidateHasNexus = candidateCountries != null && candidateCountries.stream()
                .map(SanctionedTerritoryEvaluator::normalizeIso)
                .anyMatch(DIVERSION_NEXUS_COUNTRIES::contains);
        boolean requestHasNexus = requestCountries.stream().anyMatch(DIVERSION_NEXUS_COUNTRIES::contains);

        if (candidateHasNexus || requestHasNexus) {
            return TransshipmentRiskLevel.HIGH;
        }
        return TransshipmentRiskLevel.MEDIUM;
    }

    public static boolean isTransshipmentHub(String countryIso) {
        return TIER_1_TRANSSHIPMENT_HUBS.contains(normalizeIso(countryIso));
    }

    public static boolean isNexusCountry(String countryIso) {
        return DIVERSION_NEXUS_COUNTRIES.contains(normalizeIso(countryIso));
    }

    public static Set<String> collectRequestCountries(ScreeningRequest request, IpGeoLocation ipLocation) {
        Set<String> countries = new LinkedHashSet<>();
        addIsoIfPresent(countries, request.shippingCountry());
        addIsoIfPresent(countries, request.billingCountry());
        if (ipLocation != null) {
            addIsoIfPresent(countries, ipLocation.countryIsoCode());
        }
        return countries;
    }

    private Optional<String> checkComprehensiveCountry(String rawCountry, String sourceField) {
        if (rawCountry == null || rawCountry.isBlank()) {
            return Optional.empty();
        }
        String iso = normalizeIso(rawCountry);
        if (COMPREHENSIVE_SANCTIONED_COUNTRIES.contains(iso)) {
            return Optional.of("COMPREHENSIVE_SANCTIONED_COUNTRY:" + iso + " (via " + sourceField + ")");
        }
        String normalizedText = normalizeGeoText(rawCountry);
        if (COMPREHENSIVE_COUNTRY_NAMES.contains(normalizedText)) {
            return Optional.of("COMPREHENSIVE_SANCTIONED_COUNTRY:" + normalizedText.toUpperCase(Locale.ROOT)
                    + " (via " + sourceField + ")");
        }
        return Optional.empty();
    }

    private Optional<String> checkCoveredRegionAndCity(
            String rawCountry,
            String rawRegion,
            String rawCity,
            String rawPostalCode,
            String sourceField
    ) {
        String normRegion = normalizeGeoText(rawRegion);
        if (!normRegion.isEmpty()) {
            if (matchesAny(normRegion, CRIMEA_REGIONS)) {
                return Optional.of("SANCTIONED_REGION:CRIMEA (region=" + rawRegion + " via " + sourceField + ")");
            }
            if (matchesAny(normRegion, DONETSK_REGIONS)) {
                return Optional.of("SANCTIONED_REGION:DONETSK (region=" + rawRegion + " via " + sourceField + ")");
            }
            if (matchesAny(normRegion, LUHANSK_REGIONS)) {
                return Optional.of("SANCTIONED_REGION:LUHANSK (region=" + rawRegion + " via " + sourceField + ")");
            }
        }

        String normCity = normalizeGeoText(rawCity);
        if (!normCity.isEmpty()) {
            if (matchesAny(normCity, CRIMEA_CITIES)) {
                return Optional.of("SANCTIONED_REGION:CRIMEA (city=" + rawCity + " via " + sourceField + ")");
            }
            if (matchesAny(normCity, DONETSK_CITIES)) {
                return Optional.of("SANCTIONED_REGION:DONETSK (city=" + rawCity + " via " + sourceField + ")");
            }
            if (matchesAny(normCity, LUHANSK_CITIES)) {
                return Optional.of("SANCTIONED_REGION:LUHANSK (city=" + rawCity + " via " + sourceField + ")");
            }
        }

        String iso = normalizeIso(rawCountry);
        if (rawPostalCode != null && !rawPostalCode.isBlank()
                && (iso.isEmpty() || "UA".equals(iso) || "RU".equals(iso))) {
            Optional<String> postalHit = checkCoveredPostalCode(rawPostalCode, iso, sourceField);
            if (postalHit.isPresent()) {
                return postalHit;
            }
        }

        return Optional.empty();
    }

    private Optional<String> checkCoveredPostalCode(String rawPostal, String countryIso, String sourceField) {
        String digits = rawPostal.replaceAll("[^0-9]", "");
        if (digits.length() == 5) {
            // Ukrainian 5-digit postal ranges apply only when country is UA or unspecified
            if (!countryIso.isEmpty() && !"UA".equals(countryIso)) {
                return Optional.empty();
            }
            int code = Integer.parseInt(digits);
            if ((code >= 95000 && code <= 98699) || (code >= 99000 && code <= 99999)) {
                return Optional.of("SANCTIONED_REGION:CRIMEA (postal=" + digits + " via " + sourceField + ")");
            }
            if (code >= 83000 && code <= 87999) {
                return Optional.of("SANCTIONED_REGION:DONETSK (postal=" + digits + " via " + sourceField + ")");
            }
            if (code >= 91000 && code <= 94999) {
                return Optional.of("SANCTIONED_REGION:LUHANSK (postal=" + digits + " via " + sourceField + ")");
            }
        } else if (digits.length() == 6) {
            // Russian-assigned 6-digit postal prefixes for occupied Crimea, Donetsk, Luhansk
            int code = Integer.parseInt(digits);
            if (code >= 295000 && code <= 299999) {
                return Optional.of("SANCTIONED_REGION:CRIMEA (postal=" + digits + " via " + sourceField + ")");
            }
            if (code >= 283000 && code <= 287999) {
                return Optional.of("SANCTIONED_REGION:DONETSK (postal=" + digits + " via " + sourceField + ")");
            }
            if (code >= 291000 && code <= 294999) {
                return Optional.of("SANCTIONED_REGION:LUHANSK (postal=" + digits + " via " + sourceField + ")");
            }
        }
        return Optional.empty();
    }

    private static boolean matchesAny(String normalizedValue, Set<String> gazetteer) {
        if (gazetteer.contains(normalizedValue)) {
            return true;
        }
        // Match whole-word containment for multi-word descriptions like "Simferopol District" or "Donetsk Region"
        for (String term : gazetteer) {
            if (term.length() >= 4) {
                if (normalizedValue.equals(term)
                        || normalizedValue.startsWith(term + " ")
                        || normalizedValue.endsWith(" " + term)
                        || normalizedValue.contains(" " + term + " ")) {
                    return true;
                }
            }
        }
        return false;
    }

    static String normalizeGeoText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String latin = LATIN_ASCII.transliterate(raw);
        String nfkd = Normalizer.normalize(latin, Normalizer.Form.NFKD);
        String stripped = COMBINING_MARKS.matcher(nfkd).replaceAll("").toLowerCase(Locale.ROOT);
        String cleaned = NON_ALNUM_SPACE.matcher(stripped).replaceAll(" ");
        return MULTI_SPACE.matcher(cleaned).replaceAll(" ").trim();
    }

    private static String normalizeIso(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    }

    private static void addIsoIfPresent(Set<String> target, String raw) {
        String iso = normalizeIso(raw);
        if (iso.length() == 2) {
            target.add(iso);
        }
    }

    public record TerritoryEvaluation(
            boolean sanctionedTerritoryHit,
            String reason,
            TransshipmentRiskLevel transshipmentRiskLevel,
            IpGeoLocation resolvedIpLocation
    ) {
        public static TerritoryEvaluation blocked(String reason, IpGeoLocation ipLocation) {
            return new TerritoryEvaluation(true, reason, TransshipmentRiskLevel.HIGH, ipLocation);
        }
    }
}
