package com.sanctions.matching.text;

import com.ibm.icu.lang.UCharacter;
import com.ibm.icu.lang.UScript;
import com.ibm.icu.text.Transliterator;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Romanizes a name the way it is likely to appear on a list or be typed by a buyer.
 *
 * <p>ICU's generic {@code Any-Latin} transform is scholarly (ISO 9 for Cyrillic: {@code Юрий} becomes
 * {@code Urij}), while sanctions lists and passports use BGN/PCGN-style spellings ({@code Yuriy}).
 * This class emits the generic form first, for compatibility with names already indexed, then any
 * script-specific forms that differ from it.
 *
 * <p>Only transforms verified to produce usable output are used. ICU's BGN transforms for Arabic,
 * Persian, Hebrew and Korean do not, so those scripts stay on {@code Any-Latin}; Arabic and Hebrew
 * names are written without short vowels and are flagged {@code abjadOrigin} so callers can compare
 * them by consonant skeleton instead.
 */
public final class ScriptAwareRomanizer {

    private static final String GENERIC_ID = "Any-Latin; Latin-ASCII";
    private static final Transliterator GENERIC = Transliterator.getInstance(GENERIC_ID);

    private static final Set<String> AVAILABLE_IDS = Set.copyOf(Collections.list(Transliterator.getAvailableIDs()));
    private static final Map<String, Optional<Transliterator>> CACHE = new ConcurrentHashMap<>();

    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");
    /** Soft-sign and ayn/hamza marks that romanizations write as apostrophe-like characters. */
    private static final Pattern APOSTROPHES = Pattern.compile("['’‘`´ʹʺʻʼʽʾʿ]");
    private static final Pattern NON_ASCII = Pattern.compile("[^\\x00-\\x7F]");

    /** Latin letters with a common two-letter spelling that plain ASCII folding loses. */
    private static final Map<String, String> DIGRAPH_ALTERNATES = digraphAlternates();

    /** One romanized spelling of a name. */
    public record Romanization(String text, boolean abjadOrigin) {}

    /**
     * Returns distinct romanizations of {@code raw}. The first element is always the generic
     * {@code Any-Latin; Latin-ASCII} form; further elements are script-specific alternatives.
     */
    public List<Romanization> romanize(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        ScriptProfile profile = ScriptProfile.of(raw);
        Map<String, Romanization> out = new LinkedHashMap<>();

        add(out, clean(GENERIC.transliterate(raw), false), profile.abjad);

        if (profile.cyrillic) {
            transliterator(cyrillicTransliteratorId(raw) + "; " + GENERIC_ID)
                    .ifPresent(t -> add(out, clean(t.transliterate(raw), true), false));
        }
        if (profile.greek) {
            transliterator("Greek-Latin/UNGEGN; " + GENERIC_ID)
                    .ifPresent(t -> add(out, clean(t.transliterate(raw), true), false));
        }
        if (profile.hangul) {
            // ICU joins a whole Korean name into one word ("gimjeong-eun"). Romanizing syllable by
            // syllable gives separate tokens that can be aligned with "Kim Jong Un".
            add(out, clean(GENERIC.transliterate(spaceOutHangul(raw)), true), false);
        }
        if (profile.latinDigraphLetters) {
            add(out, clean(GENERIC.transliterate(expandDigraphLetters(raw)), false), false);
        }
        return List.copyOf(out.values());
    }

    /** The generic romanization only, identical to what the ETL stores in {@code strong_names}. */
    public String genericRomanization(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return clean(GENERIC.transliterate(raw), false);
    }

    /** True when the text contains Arabic or Hebrew script, which omits short vowels. */
    public static boolean isAbjad(String raw) {
        return raw != null && ScriptProfile.of(raw).abjad;
    }

    private static void add(Map<String, Romanization> out, String text, boolean abjadOrigin) {
        if (!text.isEmpty()) {
            out.putIfAbsent(text.toLowerCase(java.util.Locale.ROOT), new Romanization(text, abjadOrigin));
        }
    }

    private static String clean(String transliterated, boolean stripApostrophes) {
        String nfkd = Normalizer.normalize(transliterated, Normalizer.Form.NFKD);
        String noMarks = COMBINING_MARKS.matcher(nfkd).replaceAll("");
        String text = stripApostrophes ? APOSTROPHES.matcher(noMarks).replaceAll("") : noMarks;
        if (stripApostrophes) {
            text = NON_ASCII.matcher(text).replaceAll("");
        }
        return MULTI_SPACE.matcher(text).replaceAll(" ").trim();
    }

    private static Optional<Transliterator> transliterator(String compoundId) {
        return CACHE.computeIfAbsent(compoundId, id -> {
            String first = id.substring(0, id.indexOf(';')).trim();
            if (!AVAILABLE_IDS.contains(first)) {
                return Optional.empty();
            }
            try {
                return Optional.of(Transliterator.getInstance(id));
            } catch (IllegalArgumentException ex) {
                return Optional.empty();
            }
        });
    }

    private static String cyrillicTransliteratorId(String raw) {
        if (containsAny(raw, "әғқңөұүһӘҒҚҢӨҰҮҺ")) {
            return "Kazakh-Latin/BGN";
        }
        if (containsAny(raw, "ўЎ")) {
            return "Belarusian-Latin/BGN";
        }
        if (containsAny(raw, "іїєґІЇЄҐ")) {
            return "Ukrainian-Latin/BGN";
        }
        if (containsAny(raw, "ђјљњћџЂЈЉЊЋЏ")) {
            return "Serbian-Latin/BGN";
        }
        if (containsAny(raw, "ѓќѕЃЌЅ")) {
            return "Macedonian-Latin/BGN";
        }
        return "Russian-Latin/BGN";
    }

    private static boolean containsAny(String text, String chars) {
        for (int i = 0; i < text.length(); i++) {
            if (chars.indexOf(text.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static String spaceOutHangul(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() * 2);
        raw.codePoints().forEach(cp -> {
            if (UScript.getScript(cp) == UScript.HANGUL) {
                sb.append(' ').appendCodePoint(cp).append(' ');
            } else {
                sb.appendCodePoint(cp);
            }
        });
        return sb.toString();
    }

    private static String expandDigraphLetters(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 4);
        raw.codePoints().forEach(cp -> {
            String replacement = DIGRAPH_ALTERNATES.get(new String(Character.toChars(cp)));
            if (replacement != null) {
                sb.append(replacement);
            } else {
                sb.appendCodePoint(cp);
            }
        });
        return sb.toString();
    }

    private static Map<String, String> digraphAlternates() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("ä", "ae");
        m.put("Ä", "Ae");
        m.put("ö", "oe");
        m.put("Ö", "Oe");
        m.put("ü", "ue");
        m.put("Ü", "Ue");
        m.put("ø", "oe");
        m.put("Ø", "Oe");
        m.put("å", "aa");
        m.put("Å", "Aa");
        return Map.copyOf(m);
    }

    private record ScriptProfile(
            boolean cyrillic,
            boolean greek,
            boolean hangul,
            boolean abjad,
            boolean latinDigraphLetters
    ) {
        static ScriptProfile of(String raw) {
            boolean cyrillic = false;
            boolean greek = false;
            boolean hangul = false;
            boolean abjad = false;
            boolean digraph = false;
            List<Integer> codePoints = new ArrayList<>();
            raw.codePoints().forEach(codePoints::add);
            for (int cp : codePoints) {
                if (!UCharacter.isLetter(cp)) {
                    continue;
                }
                switch (UScript.getScript(cp)) {
                    case UScript.CYRILLIC -> cyrillic = true;
                    case UScript.GREEK -> greek = true;
                    case UScript.HANGUL -> hangul = true;
                    case UScript.ARABIC, UScript.HEBREW, UScript.SYRIAC, UScript.THAANA -> abjad = true;
                    case UScript.LATIN -> {
                        if (DIGRAPH_ALTERNATES.containsKey(new String(Character.toChars(cp)))) {
                            digraph = true;
                        }
                    }
                    default -> {
                        // other scripts are covered by the generic transform
                    }
                }
            }
            return new ScriptProfile(cyrillic, greek, hangul, abjad, digraph);
        }
    }
}
