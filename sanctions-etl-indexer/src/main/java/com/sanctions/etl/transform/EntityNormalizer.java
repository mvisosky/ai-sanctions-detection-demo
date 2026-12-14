package com.sanctions.etl.transform;

import com.ibm.icu.text.Transliterator;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ProgramTier;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.etl.rocksdb.SideTableRecords.IdentificationSideRecord;
import com.sanctions.etl.rocksdb.SideTableRecords.SanctionSideRecord;
import com.sanctions.etl.source.FtMEntityRecord;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic entity normalizer for OpenSanctions FollowTheMoney records:
 * <ul>
 *   <li>ICU4J {@code Any-Latin; Latin-ASCII} transliteration and whitespace normalization</li>
 *   <li>Ordered corporate designator stripping into {@code legal_forms} with short-name guard</li>
 *   <li>Strict segregation of {@code strong_names} vs {@code weak_aliases}</li>
 *   <li>Sanctions program tier classification ({@code TIER_1_STRICT}, {@code TIER_2_STANDARD}, {@code PEP_WATCHLIST})</li>
 *   <li>Canonical SHA-256 {@code content_hash} over sorted screening-relevant fields only</li>
 * </ul>
 */
public class EntityNormalizer {

    private static final Transliterator LATIN_ASCII_TRANSLITERATOR =
            Transliterator.getInstance("Any-Latin; Latin-ASCII");

    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");
    private static final Pattern EDGE_PUNCTUATION = Pattern.compile("^[\\s,;:\\-()/]+|[\\s,;:\\-()/]+$");
    private static final Pattern YEAR_PATTERN = Pattern.compile("^(\\d{4})\\b");
    private static final Pattern NON_ALNUM = Pattern.compile("[^A-Z0-9]");

    /**
     * Ordered longest-first corporate designators mapped to canonical legal form tokens.
     */
    private static final List<LegalFormRule> LEGAL_FORM_RULES = List.of(
            LegalFormRule.of("Corporation", "(?i)(?:^|[\\s,(])Corporation\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("Limited", "(?i)(?:^|[\\s,(])Limited\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("SARL", "(?i)(?:^|[\\s,(])S\\.A\\.R\\.L\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("SARL", "(?i)(?:^|[\\s,(])SARL\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("GmbH", "(?i)(?:^|[\\s,(])GmbH\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("PJSC", "(?i)(?:^|[\\s,(])PJSC\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("FZCO", "(?i)(?:^|[\\s,(])FZCO\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("Corp", "(?i)(?:^|[\\s,(])Corp\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("S.A.", "(?i)(?:^|[\\s,(])S\\.A\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("LLC", "(?i)(?:^|[\\s,(])L\\.L\\.C\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("LLC", "(?i)(?:^|[\\s,(])LLC\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("Ltd", "(?i)(?:^|[\\s,(])Ltd\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("Inc", "(?i)(?:^|[\\s,(])Inc\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("Pte", "(?i)(?:^|[\\s,(])Pte\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("OAO", "(?i)(?:^|[\\s,(])OAO\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("ZAO", "(?i)(?:^|[\\s,(])ZAO\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("PAO", "(?i)(?:^|[\\s,(])PAO\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("FZE", "(?i)(?:^|[\\s,(])FZE\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("BV", "(?i)(?:^|[\\s,(])B\\.V\\.?(?:$|[\\s,)])"),
            LegalFormRule.of("BV", "(?i)(?:^|[\\s,(])BV\\.?(?:$|[\\s,)])")
    );

    private static final Set<String> TIER_1_KEYWORDS = Set.of(
            "SDGT", "NPWMD", "FTO", "SDT", "WMD", "IRAN", "DPRK", "UNSC"
    );

    public SanctionedEntityDocument normalize(
            FtMEntityRecord entity,
            List<SanctionSideRecord> sanctions,
            List<IdentificationSideRecord> identifications
    ) {
        EntitySchemaType schemaType = EntitySchemaType.fromFtMSchema(entity.schema());
        List<SanctionSideRecord> safeSanctions = sanctions == null ? List.of() : sanctions;
        List<IdentificationSideRecord> safeIds = identifications == null ? List.of() : identifications;

        LinkedHashSet<String> legalForms = new LinkedHashSet<>();
        LinkedHashSet<String> strongNames = new LinkedHashSet<>();
        LinkedHashSet<String> weakAliases = new LinkedHashSet<>();

        for (String raw : rawStrongNames(entity)) {
            String transliterated = transliterateAndClean(raw);
            if (transliterated.isEmpty()) {
                continue;
            }
            if (schemaType.isCorporate()) {
                StrippedName stripped = stripCorporateDesignators(transliterated);
                strongNames.add(stripped.cleanedName());
                legalForms.addAll(stripped.extractedLegalForms());
            } else {
                strongNames.add(transliterated);
            }
        }

        // Collect weak aliases strictly from weakAlias (NEVER added to strong_names)
        for (String rawWeak : entity.propertyValues("weakAlias")) {
            String transliterated = transliterateAndClean(rawWeak);
            if (!transliterated.isEmpty()) {
                weakAliases.add(transliterated);
            }
        }

        // Also capture explicit FtM legalForm property if present
        for (String lf : entity.propertyValues("legalForm")) {
            String cleaned = transliterateAndClean(lf);
            if (!cleaned.isEmpty()) {
                legalForms.add(cleaned);
            }
        }

        // Countries (country, nationality, citizenship, jurisdiction, flag)
        LinkedHashSet<String> countries = new LinkedHashSet<>();
        addNormalizedCountries(countries, entity.propertyValues("country"));
        addNormalizedCountries(countries, entity.propertyValues("nationality"));
        addNormalizedCountries(countries, entity.propertyValues("citizenship"));
        addNormalizedCountries(countries, entity.propertyValues("jurisdiction"));
        addNormalizedCountries(countries, entity.propertyValues("flag"));

        // Birth dates & birth years
        LinkedHashSet<String> birthDates = new LinkedHashSet<>();
        LinkedHashSet<Integer> birthYears = new LinkedHashSet<>();
        for (String bd : entity.propertyValues("birthDate")) {
            String trimmed = bd == null ? "" : bd.trim();
            if (!trimmed.isEmpty()) {
                birthDates.add(trimmed);
                Matcher yearMatcher = YEAR_PATTERN.matcher(trimmed);
                if (yearMatcher.find()) {
                    try {
                        int year = Integer.parseInt(yearMatcher.group(1));
                        if (year >= 1850 && year <= 2100) {
                            birthYears.add(year);
                        }
                    } catch (NumberFormatException ignored) {
                        // ignore non-numeric year
                    }
                }
            }
        }

        // Unique ID numbers (passport, tax, LEI, IMO, registration, plus joined cf_identifications)
        LinkedHashSet<String> idNumbers = new LinkedHashSet<>();
        addNormalizedIds(idNumbers, entity.propertyValues("passportNumber"));
        addNormalizedIds(idNumbers, entity.propertyValues("idNumber"));
        addNormalizedIds(idNumbers, entity.propertyValues("taxNumber"));
        addNormalizedIds(idNumbers, entity.propertyValues("registrationNumber"));
        addNormalizedIds(idNumbers, entity.propertyValues("leiCode"));
        addNormalizedIds(idNumbers, entity.propertyValues("imoNumber"));
        addNormalizedIds(idNumbers, entity.propertyValues("innCode"));
        addNormalizedIds(idNumbers, entity.propertyValues("ogrnCode"));
        addNormalizedIds(idNumbers, entity.propertyValues("vatCode"));
        for (IdentificationSideRecord idRec : safeIds) {
            if (idRec.number() != null) {
                String normalizedId = normalizeIdentifier(idRec.number());
                if (!normalizedId.isEmpty()) {
                    idNumbers.add(normalizedId);
                }
            }
            if (idRec.country() != null) {
                addNormalizedCountries(countries, List.of(idRec.country()));
            }
        }

        // Sanction programs & active flag
        LinkedHashSet<String> sanctionPrograms = new LinkedHashSet<>();
        boolean activeSanction;
        if (!safeSanctions.isEmpty()) {
            boolean anyActive = false;
            for (SanctionSideRecord s : safeSanctions) {
                if (s.isActive()) {
                    anyActive = true;
                }
                for (String prog : s.programs()) {
                    String cleaned = transliterateAndClean(prog);
                    if (!cleaned.isEmpty()) {
                        sanctionPrograms.add(cleaned);
                    }
                }
                if (s.authority() != null && !s.authority().isBlank() && s.programs().isEmpty()) {
                    sanctionPrograms.add(transliterateAndClean(s.authority()));
                }
            }
            activeSanction = anyActive;
        } else {
            List<String> topics = entity.propertyValues("topics");
            boolean hasSanctionTopic = topics.stream()
                    .anyMatch(t -> t != null && t.equalsIgnoreCase("sanction"));
            boolean hasSanctionDataset = entity.datasets().stream()
                    .anyMatch(EntityNormalizer::isSanctionDatasetName);
            activeSanction = hasSanctionTopic || hasSanctionDataset;
            for (String prog : entity.propertyValues("program")) {
                String cleaned = transliterateAndClean(prog);
                if (!cleaned.isEmpty()) {
                    sanctionPrograms.add(cleaned);
                }
            }
        }

        ProgramTier programTier = classifyProgramTier(
                sanctionPrograms, entity.datasets(), entity.propertyValues("topics"), activeSanction);

        String canonicalId = entity.canonicalId();
        List<String> strongNamesList = List.copyOf(strongNames);
        List<String> weakAliasesList = List.copyOf(weakAliases);
        List<String> legalFormsList = List.copyOf(legalForms);
        List<String> countriesList = List.copyOf(countries);
        List<String> birthDatesList = List.copyOf(birthDates);
        List<Integer> birthYearsList = List.copyOf(birthYears);
        List<String> idNumbersList = List.copyOf(idNumbers);
        List<String> sanctionProgramsList = List.copyOf(sanctionPrograms);

        String contentHash = computeContentHash(
                canonicalId,
                schemaType,
                programTier,
                activeSanction,
                strongNamesList,
                weakAliasesList,
                legalFormsList,
                countriesList,
                birthDatesList,
                birthYearsList,
                idNumbersList,
                sanctionProgramsList
        );

        return new SanctionedEntityDocument(
                entity.id(),
                canonicalId,
                contentHash,
                schemaType,
                programTier,
                activeSanction,
                strongNamesList,
                weakAliasesList,
                legalFormsList,
                countriesList,
                birthDatesList,
                birthYearsList,
                idNumbersList,
                sanctionProgramsList
        );
    }

    /**
     * The raw strong names of an entity, in source order: caption, {@code name}, {@code alias},
     * {@code previousName}. {@code weakAlias} is never included. This is the single definition of
     * "strong name source" shared by normalization and by derived search-field generation.
     */
    public static List<String> rawStrongNames(FtMEntityRecord entity) {
        List<String> rawStrongNames = new ArrayList<>();
        if (entity.caption() != null && !entity.caption().isBlank()) {
            rawStrongNames.add(entity.caption());
        }
        rawStrongNames.addAll(entity.propertyValues("name"));
        rawStrongNames.addAll(entity.propertyValues("alias"));
        rawStrongNames.addAll(entity.propertyValues("previousName"));
        return rawStrongNames;
    }

    /**
     * Transliterates any script to Latin-ASCII via ICU4J and normalizes whitespace.
     */
    public String transliterateAndClean(String input) {
        if (input == null || input.isBlank()) {
            return "";
        }
        String transliterated = LATIN_ASCII_TRANSLITERATOR.transliterate(input);
        String nfkc = Normalizer.normalize(transliterated, Normalizer.Form.NFKD);
        String noMarks = COMBINING_MARKS.matcher(nfkc).replaceAll("");
        String collapsed = MULTI_SPACE.matcher(noMarks).replaceAll(" ").trim();
        return collapsed;
    }

    /**
     * Strips ordered corporate designators into {@code extractedLegalForms}, guarding
     * against emptying short names (requires at least 2 remaining alphanumeric characters).
     */
    public StrippedName stripCorporateDesignators(String normalizedName) {
        if (normalizedName == null || normalizedName.isBlank()) {
            return new StrippedName("", List.of());
        }
        String working = normalizedName;
        LinkedHashSet<String> extracted = new LinkedHashSet<>();

        for (LegalFormRule rule : LEGAL_FORM_RULES) {
            Matcher matcher = rule.pattern().matcher(working);
            if (matcher.find()) {
                String candidate = matcher.replaceAll(" ");
                candidate = MULTI_SPACE.matcher(candidate).replaceAll(" ");
                candidate = EDGE_PUNCTUATION.matcher(candidate).replaceAll("").trim();

                if (countAlphanumeric(candidate) >= 2) {
                    working = candidate;
                    extracted.add(rule.canonicalForm());
                }
            }
        }
        return new StrippedName(working, List.copyOf(extracted));
    }

    /**
     * Classifies an entity into {@code TIER_1_STRICT}, {@code TIER_2_STANDARD}, or {@code PEP_WATCHLIST}.
     */
    public ProgramTier classifyProgramTier(
            Collection<String> sanctionPrograms,
            Collection<String> datasets,
            Collection<String> topics,
            boolean activeSanction
    ) {
        if (sanctionPrograms != null) {
            for (String program : sanctionPrograms) {
                if (isTier1ProgramString(program)) {
                    return ProgramTier.TIER_1_STRICT;
                }
            }
        }
        if (datasets != null) {
            for (String dataset : datasets) {
                if (isTier1DatasetString(dataset)) {
                    return ProgramTier.TIER_1_STRICT;
                }
            }
        }
        if (activeSanction) {
            return ProgramTier.TIER_2_STANDARD;
        }
        if (topics != null && topics.stream().anyMatch(t -> t != null && t.toLowerCase(Locale.ROOT).contains("pep"))) {
            return ProgramTier.PEP_WATCHLIST;
        }
        return ProgramTier.PEP_WATCHLIST;
    }

    /**
     * Computes deterministic SHA-256 hex digest over sorted screening-relevant fields only
     * (explicitly excluding volatile timestamps such as {@code first_seen} or {@code last_seen}).
     */
    public String computeContentHash(
            String canonicalId,
            EntitySchemaType schemaType,
            ProgramTier programTier,
            boolean activeSanction,
            List<String> strongNames,
            List<String> weakAliases,
            List<String> legalForms,
            List<String> countries,
            List<String> birthDates,
            List<Integer> birthYears,
            List<String> idNumbers,
            List<String> sanctionPrograms
    ) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("canonical_id=").append(nullSafe(canonicalId)).append('\n');
        sb.append("schema_type=").append(schemaType == null ? "" : schemaType.name()).append('\n');
        sb.append("program_tier=").append(programTier == null ? "" : programTier.name()).append('\n');
        sb.append("active_sanction=").append(activeSanction).append('\n');
        appendSortedStrings(sb, "strong_names", strongNames);
        appendSortedStrings(sb, "weak_aliases", weakAliases);
        appendSortedStrings(sb, "legal_forms", legalForms);
        appendSortedStrings(sb, "countries", countries);
        appendSortedStrings(sb, "birth_dates", birthDates);
        appendSortedInts(sb, "birth_years", birthYears);
        appendSortedStrings(sb, "id_numbers", idNumbers);
        appendSortedStrings(sb, "sanction_programs", sanctionPrograms);

        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String normalizeIdentifier(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return "";
        }
        String transliterated = LATIN_ASCII_TRANSLITERATOR.transliterate(rawId).toUpperCase(Locale.ROOT);
        // Strip leading "IMO" label prefix if vessel IMO is written as "IMO 9123456" -> keep both?
        // Standardize to compact alphanumeric token (e.g. "IMO9123456" -> wait: keep alphanumeric without spaces/hyphens)
        return NON_ALNUM.matcher(transliterated).replaceAll("");
    }

    private static boolean isTier1ProgramString(String rawProgram) {
        if (rawProgram == null || rawProgram.isBlank()) {
            return false;
        }
        String upper = rawProgram.toUpperCase(Locale.ROOT);
        if (upper.contains("UN SECURITY COUNCIL") || upper.contains("UN_SC") || upper.contains("UNSC")) {
            return true;
        }
        String[] tokens = upper.split("[^A-Z0-9]+");
        for (String token : tokens) {
            if (token.isEmpty()) {
                continue;
            }
            if (TIER_1_KEYWORDS.contains(token)) {
                return true;
            }
            // Match versioned OFAC program tags such as DPRK2, DPRK3, DPRK4, IRAN-EO13876
            if (token.startsWith("DPRK") || token.startsWith("NPWMD") || token.startsWith("SDGT")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTier1DatasetString(String rawDataset) {
        if (rawDataset == null || rawDataset.isBlank()) {
            return false;
        }
        String lower = rawDataset.toLowerCase(Locale.ROOT);
        return lower.equals("un_sc_sanctions")
                || lower.contains("un_sc_")
                || lower.contains("unsc");
    }

    private static boolean isSanctionDatasetName(String dataset) {
        if (dataset == null || dataset.isBlank()) {
            return false;
        }
        String lower = dataset.toLowerCase(Locale.ROOT);
        return lower.contains("sanction")
                || lower.contains("ofac")
                || lower.contains("sdn")
                || lower.contains("fsf")
                || lower.contains("hmt")
                || lower.contains("bis_denied")
                || lower.contains("seco");
    }

    private static void addNormalizedCountries(Set<String> target, List<String> rawCountries) {
        for (String c : rawCountries) {
            if (c != null && !c.isBlank()) {
                String upper = c.trim().toUpperCase(Locale.ROOT);
                if (upper.length() == 2 && Character.isLetter(upper.charAt(0)) && Character.isLetter(upper.charAt(1))) {
                    target.add(upper);
                }
            }
        }
    }

    private static void addNormalizedIds(Set<String> target, List<String> rawIds) {
        for (String id : rawIds) {
            String normalized = normalizeIdentifier(id);
            if (!normalized.isEmpty()) {
                target.add(normalized);
                if (normalized.startsWith("IMO") && normalized.length() == 10
                        && normalized.substring(3).chars().allMatch(Character::isDigit)) {
                    target.add(normalized.substring(3));
                }
            }
        }
    }

    private static void appendSortedStrings(StringBuilder sb, String key, List<String> values) {
        List<String> sorted = new ArrayList<>(values == null ? List.of() : values);
        Collections.sort(sorted);
        sb.append(key).append('=').append(String.join("|", sorted)).append('\n');
    }

    private static void appendSortedInts(StringBuilder sb, String key, List<Integer> values) {
        List<Integer> sorted = new ArrayList<>(values == null ? List.of() : values);
        Collections.sort(sorted);
        sb.append(key).append('=');
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            sb.append(sorted.get(i));
        }
        sb.append('\n');
    }

    private static int countAlphanumeric(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i))) {
                count++;
            }
        }
        return count;
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }

    private record LegalFormRule(String canonicalForm, Pattern pattern) {
        static LegalFormRule of(String canonicalForm, String regex) {
            return new LegalFormRule(canonicalForm, Pattern.compile(regex));
        }
    }

    public record StrippedName(String cleanedName, List<String> extractedLegalForms) {}
}
