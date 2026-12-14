package com.sanctions.matching.analysis;

import com.sanctions.matching.NameKind;
import com.sanctions.matching.lexicon.NameLexicon;
import com.sanctions.matching.lexicon.NameLexicon.ConceptMatch;
import com.sanctions.matching.phonetic.PhoneticKeyEncoder;
import com.sanctions.matching.text.NameText;
import com.sanctions.matching.text.ScriptAwareRomanizer;
import com.sanctions.matching.text.ScriptAwareRomanizer.Romanization;
import com.sanctions.matching.text.SpellingVariantFolder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a raw name into {@link AnalyzedName}s: one per plausible romanization, each split into
 * tokens with a role and the keys they can be matched by.
 *
 * <p>The same analyzer runs in the ETL (to build index keys) and in the screening engine (to build
 * query keys and to score), which is what keeps the two sides consistent. It is thread-safe.
 */
public final class NameAnalyzer {

    private static final int CACHE_SIZE = 20_000;

    /** Arabic definite article written as its own word. Carries no identity and is dropped. */
    private static final Set<String> STANDALONE_ARTICLES = Set.of("al", "el", "ul");

    /** Forms the article takes when hyphenated to the next word, including assimilated ones. */
    private static final Set<String> HYPHENATED_ARTICLES = Set.of(
            "al", "el", "ul", "il", "ar", "as", "ad", "an", "at", "az", "ash", "adh", "ath",
            "ur", "us", "ud", "un", "ol", "e");

    /** Article forms that may follow "abd" as a separate word: Abd ar Rahman, Abd ul Aziz. */
    private static final Set<String> ARTICLES_AFTER_ABD = Set.of(
            "al", "el", "ul", "ar", "as", "ad", "an", "at", "az", "ash", "adh", "ath",
            "ur", "us", "ud", "un", "ol", "u", "e");

    /** Abdullah and its spellings stay one word; they are unified through the lexicon instead. */
    private static final Pattern ABDULLAH_FAMILY = Pattern.compile("^abd(?:ou|[aeou])?l{1,2}ah?i?$");
    /** "Abd" plus an optional attached article: abd, abdu, abdul, abdel, abdur, abdus. */
    private static final Pattern ABD_STANDALONE = Pattern.compile("^abd(?:(?:ou|[aeou])(?:sh|[lrsndtz])?)?$");
    /** "Abd", attached article, and the following name in one word: abdulrasheed, abdurrahman. */
    private static final Pattern ABD_JOINED = Pattern.compile("^abd(?:ou|[aeou])(?:sh|[lrsndtz])([a-z]{4,})$");

    /**
     * Arabic function words as ICU romanizes them from Arabic script, which has no short vowels,
     * mapped to their usual Latin spelling so they align with a Latin-script name.
     */
    private static final Map<String, String> UNVOWELLED_FUNCTION_WORDS = Map.of(
            "bd", "abd",
            "bn", "bin",
            "abn", "ibn",
            "bnt", "bint",
            "abw", "abu");

    private static final Pattern DASHES = Pattern.compile("[‐‑‒–—―]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private static final Set<String> VESSEL_PREFIXES = Set.of("mv", "mt", "ms", "ss", "msv", "mts");

    private final ScriptAwareRomanizer romanizer;
    private final SpellingVariantFolder folder;
    private final PhoneticKeyEncoder phonetic;
    private final NameLexicon lexicon;
    private final Map<CacheKey, List<AnalyzedName>> cache;

    public NameAnalyzer() {
        this(NameLexicon.bundled());
    }

    public NameAnalyzer(NameLexicon lexicon) {
        this.romanizer = new ScriptAwareRomanizer();
        this.folder = new SpellingVariantFolder();
        this.phonetic = new PhoneticKeyEncoder();
        this.lexicon = lexicon;
        this.cache = Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<CacheKey, List<AnalyzedName>> eldest) {
                return size() > CACHE_SIZE;
            }
        });
    }

    public ScriptAwareRomanizer romanizer() {
        return romanizer;
    }

    public SpellingVariantFolder folder() {
        return folder;
    }

    /**
     * Analyses every romanization of {@code raw}. The first element corresponds to the generic
     * romanization. Returns an empty list for a blank name.
     */
    public List<AnalyzedName> analyzeAll(String raw, NameKind kind) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        NameKind effectiveKind = kind == null ? NameKind.OTHER : kind;
        CacheKey key = new CacheKey(effectiveKind, raw);
        List<AnalyzedName> cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        List<AnalyzedName> analyses = new ArrayList<>();
        List<List<String>> seen = new ArrayList<>();
        for (Romanization romanization : romanizer.romanize(raw)) {
            AnalyzedName analyzed = analyze(romanization.text(), romanization.abjadOrigin(), effectiveKind);
            if (analyzed.tokens().isEmpty()) {
                continue;
            }
            List<String> texts = analyzed.tokens().stream().map(NameToken::text).toList();
            if (!seen.contains(texts)) {
                seen.add(texts);
                analyses.add(analyzed);
            }
        }
        List<AnalyzedName> result = List.copyOf(analyses);
        cache.put(key, result);
        return result;
    }

    /** Analyses one already-romanized spelling. */
    public AnalyzedName analyze(String romanized, boolean abjadOrigin, NameKind kind) {
        List<String> words = tokenize(romanized, abjadOrigin);
        if (words.isEmpty()) {
            return new AnalyzedName(romanized, kind, List.of());
        }
        RoleDraft draft = new RoleDraft(words);
        if (kind == NameKind.ORGANIZATION) {
            markLegalForms(words, draft.roles);
        } else {
            markTitles(words, draft.roles, kind);
        }
        int index = 0;
        while (index < words.size()) {
            index += draft.roles[index] != null ? 1 : assignRoleAt(draft, index, kind);
        }
        if (kind == NameKind.PERSON) {
            markMiddleNames(draft.roles);
        }
        ensureSomethingSearchable(draft.roles);
        return new AnalyzedName(romanized, kind, buildTokens(draft, abjadOrigin, kind));
    }

    /**
     * Gives the word at {@code index} its role. A multi-word business term takes the following words
     * with it. Returns how many words were consumed.
     */
    private int assignRoleAt(RoleDraft draft, int index, NameKind kind) {
        String word = draft.words.get(index);
        if (lexicon.isParticle(word)) {
            draft.roles[index] = TokenRole.PARTICLE;
            return 1;
        }
        if (kind == NameKind.ORGANIZATION) {
            ConceptMatch match = conceptAt(draft.words, draft.roles, index);
            if (match.tokenCount() > 0) {
                draft.markConcept(index, match);
                return match.tokenCount();
            }
        }
        boolean initial = kind == NameKind.PERSON && word.length() == 1 && Character.isLetter(word.charAt(0));
        draft.roles[index] = initial ? TokenRole.INITIAL : TokenRole.CORE;
        return 1;
    }

    private List<NameToken> buildTokens(RoleDraft draft, boolean abjadOrigin, NameKind kind) {
        int n = draft.words.size();
        List<NameToken> tokens = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (draft.mergedInto[i] < 0) {
                StringBuilder text = new StringBuilder(draft.words.get(i));
                for (int j = i + 1; j < n && draft.mergedInto[j] == i; j++) {
                    text.append(draft.words.get(j));
                }
                tokens.add(buildToken(text.toString(), draft.roles[i], draft.concepts.get(i), abjadOrigin, kind));
            }
        }
        return tokens;
    }

    /** Working state while roles are assigned to the words of one name. */
    private static final class RoleDraft {
        private final List<String> words;
        private final TokenRole[] roles;
        private final Map<Integer, Set<String>> concepts = new HashMap<>();
        /** Index of the word a multi-word concept was merged into, or -1 for words that stand alone. */
        private final int[] mergedInto;

        RoleDraft(List<String> words) {
            this.words = words;
            this.roles = new TokenRole[words.size()];
            this.mergedInto = new int[words.size()];
            Arrays.fill(mergedInto, -1);
        }

        void markConcept(int index, ConceptMatch match) {
            roles[index] = TokenRole.DESCRIPTOR;
            concepts.put(index, match.concepts());
            for (int j = index + 1; j < index + match.tokenCount(); j++) {
                roles[j] = TokenRole.DESCRIPTOR;
                mergedInto[j] = index;
            }
        }
    }

    // ------------------------------------------------------------------------------- tokenization

    private List<String> tokenize(String romanized, boolean abjadOrigin) {
        List<String> raw = splitWords(romanized);
        if (abjadOrigin) {
            raw.replaceAll(word -> UNVOWELLED_FUNCTION_WORDS.getOrDefault(word, word));
        }
        List<String> words = normalizeArabicCompounds(raw);
        // A name made only of articles ("El Al") keeps its words rather than becoming empty.
        return words.isEmpty() ? raw : words;
    }

    /** Splits on whitespace and punctuation, dropping an article hyphenated to the next word. */
    private static List<String> splitWords(String romanized) {
        String lower = DASHES.matcher(NameText.lowerAndStripApostrophes(romanized)).replaceAll("-");
        List<String> raw = new ArrayList<>();
        for (String chunk : WHITESPACE.split(lower)) {
            String[] parts = chunk.split("-");
            for (int i = 0; i < parts.length; i++) {
                List<String> sub = NameText.alnumTokens(parts[i]);
                boolean joinedToNextWord = i < parts.length - 1;
                boolean hyphenatedArticle = joinedToNextWord && sub.size() == 1
                        && HYPHENATED_ARTICLES.contains(sub.getFirst());
                if (!hyphenatedArticle) {
                    raw.addAll(sub);
                }
            }
        }
        return raw;
    }

    /** Drops free-standing articles and splits "abd" compounds: abdulrasheed becomes abd + rasheed. */
    private static List<String> normalizeArabicCompounds(List<String> raw) {
        List<String> words = new ArrayList<>(raw.size() + 2);
        for (String word : raw) {
            boolean afterAbd = !words.isEmpty() && words.getLast().equals("abd");
            if (afterAbd && ARTICLES_AFTER_ABD.contains(word)) {
                continue;
            }
            if (STANDALONE_ARTICLES.contains(word)) {
                continue;
            }
            if (ABDULLAH_FAMILY.matcher(word).matches()) {
                words.add(word);
                continue;
            }
            if (ABD_STANDALONE.matcher(word).matches()) {
                words.add("abd");
                continue;
            }
            Matcher joined = ABD_JOINED.matcher(word);
            if (joined.matches()) {
                words.add("abd");
                words.add(joined.group(1));
                continue;
            }
            words.add(word);
        }
        return words;
    }

    // ---------------------------------------------------------------------------- role assignment

    /** Legal forms are recognised only at the edges of a name, and never consume the whole name. */
    private void markLegalForms(List<String> words, TokenRole[] roles) {
        int n = words.size();
        int end = n;
        while (end > 1) {
            int len = lexicon.legalFormLengthEndingAt(words, end);
            if (len == 0 || end - len < 1) {
                break;
            }
            for (int i = end - len; i < end; i++) {
                roles[i] = TokenRole.LEGAL_FORM;
            }
            end -= len;
        }
        int start = 0;
        while (start < end - 1) {
            int len = lexicon.legalFormLengthAt(words.subList(0, end), start);
            if (len == 0 || start + len > end - 1) {
                break;
            }
            for (int i = start; i < start + len; i++) {
                roles[i] = TokenRole.LEGAL_FORM;
            }
            start += len;
        }
    }

    /** Leading titles and trailing suffixes, always leaving at least one word of the name. */
    private void markTitles(List<String> words, TokenRole[] roles, NameKind kind) {
        int n = words.size();
        if (kind == NameKind.OTHER) {
            // Vessel type prefixes: "M/V Northern Star", "MT Ocean Pride".
            if (n > 2 && words.get(0).length() == 1 && words.get(1).length() == 1
                    && VESSEL_PREFIXES.contains(words.get(0) + words.get(1))) {
                roles[0] = TokenRole.HONORIFIC;
                roles[1] = TokenRole.HONORIFIC;
            } else if (n > 1 && VESSEL_PREFIXES.contains(words.get(0))) {
                roles[0] = TokenRole.HONORIFIC;
            }
            return;
        }
        int lead = 0;
        while (lead < n - 1 && lexicon.isLeadingHonorific(words.get(lead))) {
            roles[lead] = TokenRole.HONORIFIC;
            lead++;
        }
        int tail = n - 1;
        while (tail > lead && lexicon.isSuffixTitle(words.get(tail))) {
            roles[tail] = TokenRole.HONORIFIC;
            tail--;
        }
    }

    private ConceptMatch conceptAt(List<String> words, TokenRole[] roles, int start) {
        // A concept term must not run into words that already have a role.
        int limit = start;
        while (limit < words.size() && roles[limit] == null) {
            limit++;
        }
        ConceptMatch match = lexicon.conceptAt(words.subList(0, limit), start, folder);
        if (match.tokenCount() <= 1) {
            return match;
        }
        // A multi-word term must not swallow a particle that belongs to the name.
        for (int i = start; i < start + match.tokenCount(); i++) {
            if (lexicon.isParticle(words.get(i))) {
                return lexicon.conceptAt(words.subList(0, start + 1), start, folder);
            }
        }
        return match;
    }

    /** With three or more distinctive words in a person's name, the inner ones are middle names. */
    private static void markMiddleNames(TokenRole[] roles) {
        int first = -1;
        int last = -1;
        int count = 0;
        for (int i = 0; i < roles.length; i++) {
            if (roles[i] == TokenRole.CORE) {
                if (first < 0) {
                    first = i;
                }
                last = i;
                count++;
            }
        }
        if (count < 3) {
            return;
        }
        for (int i = first + 1; i < last; i++) {
            if (roles[i] == TokenRole.CORE) {
                roles[i] = TokenRole.MIDDLE;
            }
        }
    }

    /** A name made only of titles, particles or initials is still a name: treat its words as distinctive. */
    private static void ensureSomethingSearchable(TokenRole[] roles) {
        for (TokenRole role : roles) {
            if (role != null && role.isSearchable()) {
                return;
            }
        }
        Arrays.fill(roles, TokenRole.CORE);
    }

    // ------------------------------------------------------------------------------ token building

    private NameToken buildToken(String text, TokenRole role, Set<String> concepts, boolean abjadOrigin, NameKind kind) {
        if (role.weight() == 0.0) {
            return new NameToken(text, role, Set.of(), text, Map.of(), Set.of(), Set.of(), "", false);
        }
        Set<String> variantKeys = folder.keys(text);
        String stem = kind == NameKind.PERSON ? text : folder.stem(text);
        Set<String> phoneticKeys = role.isSearchable() ? phonetic.keys(text) : Set.of();
        String skeleton = folder.consonantSkeleton(text);
        boolean skeletonEligible = skeleton.length() >= 3 && (abjadOrigin || hasSparseVowels(text));
        return new NameToken(
                text,
                role,
                variantKeys,
                stem,
                lexicon.variantClasses(text, variantKeys),
                concepts == null ? Set.of() : concepts,
                phoneticKeys,
                skeleton,
                skeletonEligible
        );
    }

    /**
     * Names romanized from Arabic or Hebrew script arrive almost without vowels ({@code mhmd},
     * {@code slman}). A word with at most one vowel in four letters is treated as possibly unvowelled.
     */
    private static boolean hasSparseVowels(String text) {
        if (text.length() < 3) {
            return false;
        }
        int vowels = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 'a' || c > 'z') {
                return false;
            }
            if ("aeiou".indexOf(c) >= 0) {
                vowels++;
            }
        }
        return vowels * 4 <= text.length();
    }

    private record CacheKey(NameKind kind, String raw) {}
}
