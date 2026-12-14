package com.sanctions.matching.text;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Shared low-level text helpers so names and lexicon entries are normalized identically. */
public final class NameText {

    private static final Pattern APOSTROPHES = Pattern.compile("['’‘`´ʹʺʻʼʽʾʿ]");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    private NameText() {
    }

    /** Lower-cases a romanized string and removes apostrophe-like marks without splitting the word. */
    public static String lowerAndStripApostrophes(String romanized) {
        if (romanized == null) {
            return "";
        }
        return APOSTROPHES.matcher(romanized.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    /** Splits a lower-cased string into ASCII alphanumeric tokens; everything else is a separator. */
    public static List<String> alnumTokens(String lower) {
        List<String> tokens = new ArrayList<>();
        if (lower == null || lower.isEmpty()) {
            return tokens;
        }
        for (String part : NON_ALNUM.split(lower)) {
            if (!part.isEmpty()) {
                tokens.add(part);
            }
        }
        return tokens;
    }

    /** Tokenizes a romanized string with no special handling of hyphens. */
    public static List<String> tokens(String romanized) {
        return alnumTokens(lowerAndStripApostrophes(romanized));
    }

    /** Merges runs of single-letter tokens: {@code [s, a, de, c, v]} becomes {@code [sa, de, cv]}. */
    public static List<String> mergeSingleLetters(List<String> tokens) {
        List<String> merged = new ArrayList<>(tokens.size());
        StringBuilder run = new StringBuilder();
        for (String token : tokens) {
            if (token.length() == 1 && Character.isLetter(token.charAt(0))) {
                run.append(token);
            } else {
                if (!run.isEmpty()) {
                    merged.add(run.toString());
                    run.setLength(0);
                }
                merged.add(token);
            }
        }
        if (!run.isEmpty()) {
            merged.add(run.toString());
        }
        return merged;
    }
}
