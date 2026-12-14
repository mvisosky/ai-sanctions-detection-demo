package com.sanctions.matching.text;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Folds one lower-case ASCII name token to keys that are equal for different romanizations and
 * spellings of the same name: {@code rasheed}/{@code rashid}, {@code sergey}/{@code sergei}/
 * {@code sergej}, {@code viktor}/{@code victor}, {@code ivanoff}/{@code iwanow}/{@code ivanov}.
 *
 * <p>The rules are deliberately conservative. They merge letter sequences that romanization schemes
 * use interchangeably, but they do not merge different vowels ({@code o}/{@code u}, {@code a}/
 * {@code e}); those variants (Mohammed/Muhammad, Omar/Umar) are listed explicitly in the lexicon,
 * where each equivalence can be reviewed.
 *
 * <p>A token may have a few alternative keys, because some letters are ambiguous across languages
 * ({@code ch} is {@code sh} in French romanizations, {@code j} is {@code y} in German and Slavic
 * ones). Two tokens are spelling variants when their key sets intersect.
 */
public final class SpellingVariantFolder {

    private static final int MAX_KEYS = 4;
    private static final Pattern DOUBLED = Pattern.compile("(.)\\1+");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]");

    /** Returns the primary key followed by any alternates. Never empty for a non-empty token. */
    public Set<String> keys(String token) {
        Set<String> keys = new LinkedHashSet<>();
        String clean = token == null ? "" : NON_ALNUM.matcher(token).replaceAll("");
        if (clean.isEmpty()) {
            return keys;
        }
        if (isNumeric(clean)) {
            keys.add(clean);
            return keys;
        }
        keys.add(fold(clean, false, false));
        if (clean.contains("ch")) {
            keys.add(fold(clean, true, false));
        }
        if (clean.indexOf('j') >= 0) {
            keys.add(fold(clean, false, true));
        }
        // Arabic definite article written attached to the name: Alrashid / Elrashid / Rashid.
        if (clean.length() >= 6 && (clean.startsWith("al") || clean.startsWith("el"))) {
            keys.add(fold(clean.substring(2), false, false));
        }
        if (keys.size() > MAX_KEYS) {
            Set<String> capped = new LinkedHashSet<>();
            for (String key : keys) {
                if (capped.size() == MAX_KEYS) {
                    break;
                }
                capped.add(key);
            }
            return capped;
        }
        return keys;
    }

    /** The primary key only. */
    public String primaryKey(String token) {
        Set<String> keys = keys(token);
        return keys.isEmpty() ? "" : keys.iterator().next();
    }

    /**
     * Light plural stemming for organisation names: {@code eagles} to {@code eagle},
     * {@code industries} to {@code industry}. Returns the token unchanged when no rule applies.
     */
    public String stem(String token) {
        if (token == null || token.length() < 4 || isNumeric(token)) {
            return token;
        }
        if (token.length() >= 5 && token.endsWith("ies")) {
            return token.substring(0, token.length() - 3) + "y";
        }
        if (token.endsWith("sses") || token.endsWith("shes") || token.endsWith("ches")
                || token.endsWith("xes") || token.endsWith("zes")) {
            return token.substring(0, token.length() - 2);
        }
        if (token.endsWith("s") && !token.endsWith("ss") && !token.endsWith("us") && !token.endsWith("is")) {
            return token.substring(0, token.length() - 1);
        }
        return token;
    }

    /**
     * Consonant skeleton used to compare a vowelled Latin spelling with a name romanized from Arabic
     * or Hebrew script, which carries no short vowels: {@code rashid} and {@code rshyd} both give
     * {@code rshd}. Long-vowel letters {@code y} and {@code w} are dropped with the vowels.
     */
    public String consonantSkeleton(String token) {
        if (token == null) {
            return "";
        }
        String clean = NON_ALNUM.matcher(token).replaceAll("");
        if (clean.length() >= 5 && (clean.startsWith("al") || clean.startsWith("el"))) {
            clean = clean.substring(2);
        }
        StringBuilder sb = new StringBuilder(clean.length());
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if ("aeiouyw".indexOf(c) < 0) {
                sb.append(c == 'q' ? 'k' : c);
            }
        }
        return DOUBLED.matcher(sb).replaceAll("$1");
    }

    private static String fold(String token, boolean frenchCh, boolean jAsVowel) {
        String s = token;

        // Sibilant and affricate clusters.
        s = s.replace("shch", "sh").replace("tsch", "ch").replace("tch", "ch").replace("sch", "sh");
        if (frenchCh) {
            s = s.replace("ch", "sh");
        }
        s = s.replace("dzh", "j").replace("dj", "j").replace("zh", "j");
        if (jAsVowel) {
            s = s.replace('j', 'i');
        }

        // Aspirated and doubled-consonant digraphs.
        s = s.replace("ph", "f").replace("kh", "h").replace("gh", "g").replace("dh", "d")
                .replace("th", "t").replace("ck", "k").replace("cq", "k").replace("qu", "k")
                .replace('q', 'k').replace("x", "ks");

        s = foldC(s);
        s = s.replace('w', 'v');

        // Endings.
        if (s.endsWith("off")) {
            s = s.substring(0, s.length() - 3) + "ov";
        } else if (s.endsWith("eff")) {
            s = s.substring(0, s.length() - 3) + "ev";
        }
        if (s.length() > 3 && s.endsWith("ie")) {
            s = s.substring(0, s.length() - 1);
        }

        // Vowel spellings.
        s = s.replace("gue", "ge").replace("gui", "gi");
        s = s.replace("ee", "i").replace("oo", "u").replace("ou", "u").replace('y', 'i');

        s = DOUBLED.matcher(s).replaceAll("$1");

        if (s.length() > 3 && s.endsWith("h") && isVowel(s.charAt(s.length() - 2))) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** {@code c} is {@code s} before a front vowel and {@code k} elsewhere; {@code ch} is left alone. */
    private static String foldC(String s) {
        if (s.indexOf('c') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != 'c') {
                sb.append(c);
                continue;
            }
            char next = i + 1 < s.length() ? s.charAt(i + 1) : '\0';
            if (next == 'h') {
                sb.append('c');
            } else if (next == 'e' || next == 'i' || next == 'y') {
                sb.append('s');
            } else {
                sb.append('k');
            }
        }
        return sb.toString();
    }

    private static boolean isVowel(char c) {
        return "aeiou".indexOf(c) >= 0;
    }

    private static boolean isNumeric(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
