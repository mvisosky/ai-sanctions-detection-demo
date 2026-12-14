package com.sanctions.matching.lexicon;

import com.sanctions.matching.text.NameText;
import com.sanctions.matching.text.ScriptAwareRomanizer;
import com.sanctions.matching.text.ScriptAwareRomanizer.Romanization;
import com.sanctions.matching.text.SpellingVariantFolder;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Curated multilingual dictionaries behind the nickname, honorific, legal-form and business-concept
 * rules. Loaded once from {@code /name-matching/*.txt} on the classpath; see the header of each file
 * for its format.
 *
 * <p>Every entry is romanized and normalized exactly as a name is, so an entry written in Cyrillic,
 * Arabic or Chinese matches names from list entries in that script.
 */
public final class NameLexicon {

    /** How a token relates to the canonical name of a variant class. Ordered closest first. */
    public enum VariantType {
        CANONICAL,
        TRANSLIT,
        NICKNAME,
        COGNATE
    }

    private static final String BASE = "/name-matching/";
    private static final int MAX_PHRASE_TOKENS = 6;
    private static final String SUFFIX_MARKER = "suffix:";

    private static final class Holder {
        static final NameLexicon INSTANCE = new Loader().load();
    }

    private final Set<String> leadingHonorifics;
    private final Set<String> suffixTitles;
    private final Set<String> particles;
    private final Set<String> legalFormPhrases;
    private final Map<String, Map<String, VariantType>> classesByToken;
    private final Map<String, Map<String, VariantType>> classesByFoldKey;
    private final Map<String, Set<String>> conceptsByPhrase;
    private final int maxConceptPhraseTokens;

    private NameLexicon(Loader loaded) {
        this.leadingHonorifics = Set.copyOf(loaded.leadingHonorifics);
        this.suffixTitles = Set.copyOf(loaded.suffixTitles);
        this.particles = Set.copyOf(loaded.particles);
        this.legalFormPhrases = Set.copyOf(loaded.legalFormPhrases);
        this.classesByToken = freeze(loaded.classesByToken);
        this.classesByFoldKey = freeze(loaded.classesByFoldKey);
        this.conceptsByPhrase = freezeSets(loaded.conceptsByPhrase);
        this.maxConceptPhraseTokens = loaded.maxConceptPhraseTokens;
    }

    /** The shared lexicon loaded from the bundled resource files. */
    public static NameLexicon bundled() {
        return Holder.INSTANCE;
    }

    public boolean isLeadingHonorific(String token) {
        return leadingHonorifics.contains(token);
    }

    public boolean isSuffixTitle(String token) {
        return suffixTitles.contains(token);
    }

    public boolean isParticle(String token) {
        return particles.contains(token);
    }

    /**
     * Variant classes a token belongs to, with how closely it relates to each class name. Looks up
     * the exact token first and then each of its spelling-fold keys, keeping the closer relation.
     */
    public Map<String, VariantType> variantClasses(String token, Collection<String> foldKeys) {
        Map<String, VariantType> merged = null;
        Map<String, VariantType> exact = classesByToken.get(token);
        if (exact != null) {
            merged = new LinkedHashMap<>(exact);
        }
        if (foldKeys != null) {
            for (String foldKey : foldKeys) {
                Map<String, VariantType> folded = classesByFoldKey.get(foldKey);
                if (folded == null) {
                    continue;
                }
                if (merged == null) {
                    merged = new LinkedHashMap<>();
                }
                for (Map.Entry<String, VariantType> entry : folded.entrySet()) {
                    merged.merge(entry.getKey(), entry.getValue(), NameLexicon::closer);
                }
            }
        }
        return merged == null ? Map.of() : merged;
    }

    /** Longest legal-form designator starting at {@code start}; returns its length in tokens, or 0. */
    public int legalFormLengthAt(List<String> tokens, int start) {
        int max = Math.min(MAX_PHRASE_TOKENS, tokens.size() - start);
        for (int len = max; len >= 1; len--) {
            if (legalFormPhrases.contains(String.join(" ", tokens.subList(start, start + len)))) {
                return len;
            }
        }
        return 0;
    }

    /** Longest legal-form designator ending just before {@code endExclusive}; returns its length, or 0. */
    public int legalFormLengthEndingAt(List<String> tokens, int endExclusive) {
        int max = Math.min(MAX_PHRASE_TOKENS, endExclusive);
        for (int len = max; len >= 1; len--) {
            if (legalFormPhrases.contains(String.join(" ", tokens.subList(endExclusive - len, endExclusive)))) {
                return len;
            }
        }
        return 0;
    }

    /** Result of a business-concept lookup: how many tokens the term spans and which concepts it names. */
    public record ConceptMatch(int tokenCount, Set<String> concepts) {
        public static final ConceptMatch NONE = new ConceptMatch(0, Set.of());
    }

    /**
     * Longest business-concept term starting at {@code start}. Single words are also tried by their
     * plural stem, so {@code drugs} finds the entry {@code drug}.
     */
    public ConceptMatch conceptAt(List<String> tokens, int start, SpellingVariantFolder folder) {
        int max = Math.min(maxConceptPhraseTokens, tokens.size() - start);
        for (int len = max; len >= 2; len--) {
            Set<String> concepts = conceptsByPhrase.get(String.join(" ", tokens.subList(start, start + len)));
            if (concepts != null) {
                return new ConceptMatch(len, concepts);
            }
        }
        String token = tokens.get(start);
        Set<String> concepts = conceptsByPhrase.get(token);
        if (concepts == null) {
            concepts = conceptsByPhrase.get(folder.stem(token));
        }
        return concepts == null ? ConceptMatch.NONE : new ConceptMatch(1, concepts);
    }

    private static VariantType closer(VariantType a, VariantType b) {
        return a.ordinal() <= b.ordinal() ? a : b;
    }

    private static Map<String, Map<String, VariantType>> freeze(Map<String, Map<String, VariantType>> source) {
        Map<String, Map<String, VariantType>> out = new HashMap<>(source.size() * 2);
        source.forEach((k, v) -> out.put(k, Map.copyOf(v)));
        return Map.copyOf(out);
    }

    private static Map<String, Set<String>> freezeSets(Map<String, Set<String>> source) {
        Map<String, Set<String>> out = new HashMap<>(source.size() * 2);
        source.forEach((k, v) -> out.put(k, Set.copyOf(v)));
        return Map.copyOf(out);
    }

    /** Reads the resource files; one method per file. */
    private static final class Loader {

        private final ScriptAwareRomanizer romanizer = new ScriptAwareRomanizer();
        private final SpellingVariantFolder folder = new SpellingVariantFolder();

        private final Set<String> leadingHonorifics = new HashSet<>();
        private final Set<String> suffixTitles = new HashSet<>();
        private final Set<String> particles = new HashSet<>();
        private final Set<String> legalFormPhrases = new HashSet<>();
        private final Map<String, Map<String, VariantType>> classesByToken = new HashMap<>();
        private final Map<String, Map<String, VariantType>> classesByFoldKey = new HashMap<>();
        private final Map<String, Set<String>> conceptsByPhrase = new HashMap<>();
        private int maxConceptPhraseTokens = 1;

        NameLexicon load() {
            loadHonorifics();
            loadParticles();
            loadLegalForms();
            loadVariantClasses();
            loadBusinessConcepts();
            return new NameLexicon(this);
        }

        private void loadHonorifics() {
            for (String line : readLines("honorifics.txt")) {
                boolean isSuffix = line.startsWith(SUFFIX_MARKER);
                String entry = isSuffix ? line.substring(SUFFIX_MARKER.length()) : line;
                Set<String> target = isSuffix ? suffixTitles : leadingHonorifics;
                target.addAll(singleTokenForms(entry));
            }
        }

        private void loadParticles() {
            for (String line : readLines("particles.txt")) {
                particles.addAll(singleTokenForms(line));
            }
        }

        private void loadLegalForms() {
            for (String line : readLines("legal-forms.txt")) {
                for (List<String> tokens : phraseForms(line)) {
                    legalFormPhrases.add(String.join(" ", tokens));
                    // "S.A. de C.V." is also written "SA de CV".
                    legalFormPhrases.add(String.join(" ", NameText.mergeSingleLetters(tokens)));
                }
            }
        }

        private void loadVariantClasses() {
            for (String line : readLines("given-names.txt")) {
                String[] cols = columns(line, 3, "given-names.txt");
                List<String> classNames = singleTokenForms(cols[0]);
                if (classNames.isEmpty()) {
                    continue;
                }
                String className = classNames.getFirst();
                VariantType type = VariantType.valueOf(cols[1].trim());
                registerVariant(className, className, VariantType.CANONICAL);
                for (String variant : cols[2].split(",")) {
                    for (String token : singleTokenForms(variant)) {
                        registerVariant(token, className, type);
                    }
                }
            }
        }

        private void loadBusinessConcepts() {
            for (String line : readLines("business-concepts.txt")) {
                String[] cols = columns(line, 2, "business-concepts.txt");
                String concept = cols[0].trim();
                for (String term : cols[1].split(",")) {
                    for (List<String> tokens : phraseForms(term)) {
                        registerConcept(String.join(" ", tokens), concept);
                        maxConceptPhraseTokens = Math.max(maxConceptPhraseTokens, tokens.size());
                        if (tokens.size() == 1) {
                            registerConcept(folder.stem(tokens.getFirst()), concept);
                        }
                    }
                }
            }
        }

        private void registerVariant(String token, String className, VariantType type) {
            classesByToken.computeIfAbsent(token, k -> new LinkedHashMap<>())
                    .merge(className, type, NameLexicon::closer);
            String foldKey = folder.primaryKey(token);
            if (!foldKey.isEmpty()) {
                classesByFoldKey.computeIfAbsent(foldKey, k -> new LinkedHashMap<>())
                        .merge(className, type, NameLexicon::closer);
            }
        }

        private void registerConcept(String phrase, String concept) {
            conceptsByPhrase.computeIfAbsent(phrase, k -> new LinkedHashSet<>()).add(concept);
        }

        private static String[] columns(String line, int expected, String fileName) {
            String[] cols = line.split("\\|");
            if (cols.length != expected) {
                throw new IllegalStateException("Malformed " + fileName + " line: " + line);
            }
            return cols;
        }

        /** Romanizations of an entry that are a single word. */
        private List<String> singleTokenForms(String rawEntry) {
            List<String> forms = new ArrayList<>();
            for (List<String> tokens : normalizedForms(rawEntry)) {
                if (tokens.size() == 1 && !forms.contains(tokens.getFirst())) {
                    forms.add(tokens.getFirst());
                }
            }
            return forms;
        }

        /** Romanizations of an entry short enough to be matched as a phrase. */
        private List<List<String>> phraseForms(String rawEntry) {
            List<List<String>> forms = new ArrayList<>();
            for (List<String> tokens : normalizedForms(rawEntry)) {
                if (tokens.size() <= MAX_PHRASE_TOKENS) {
                    forms.add(tokens);
                }
            }
            return forms;
        }

        /** Every romanization of an entry, tokenized the way names are. */
        private List<List<String>> normalizedForms(String rawEntry) {
            List<List<String>> forms = new ArrayList<>();
            String entry = rawEntry == null ? "" : rawEntry.trim();
            if (entry.isEmpty()) {
                return forms;
            }
            for (Romanization romanization : romanizer.romanize(entry)) {
                List<String> tokens = NameText.tokens(romanization.text());
                if (!tokens.isEmpty() && !forms.contains(tokens)) {
                    forms.add(tokens);
                }
            }
            return forms;
        }

        private static List<String> readLines(String fileName) {
            List<String> lines = new ArrayList<>();
            try (InputStream in = NameLexicon.class.getResourceAsStream(BASE + fileName)) {
                if (in == null) {
                    throw new IllegalStateException("Missing name-matching lexicon resource: " + BASE + fileName);
                }
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                            lines.add(trimmed);
                        }
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Failed reading name-matching lexicon " + fileName, e);
            }
            return lines;
        }
    }
}
