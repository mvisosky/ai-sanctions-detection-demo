package com.sanctions.matching.phonetic;

import java.util.LinkedHashSet;
import java.util.Set;
import org.apache.commons.codec.language.DaitchMokotoffSoundex;
import org.apache.commons.codec.language.DoubleMetaphone;

/**
 * Produces phonetic keys for one lower-case ASCII name token. Two tokens sound alike when they
 * share at least one key.
 *
 * <p>Keys come from two encoders, each prefixed so their codes cannot collide:
 * <ul>
 *   <li>{@code dm:} Double Metaphone, primary and alternate, with 8-character codes so long names
 *       are not truncated to the same prefix.</li>
 *   <li>{@code ds:} Daitch-Mokotoff Soundex, which handles Slavic, Germanic and Yiddish clusters
 *       ({@code schwarz}/{@code shvarts}, {@code zhang}/{@code chang}).</li>
 * </ul>
 *
 * <p>Both encoders assume English letter values, so each token is also encoded under a few
 * respellings for letters that sound different in other languages: Spanish {@code j} is {@code h}
 * (Jesus / Heyzeus), German and Slavic {@code j} is {@code y}, {@code w} is {@code v}, Spanish
 * {@code ll} is {@code y}, initial {@code h} may be silent, and pinyin {@code x}, {@code q},
 * {@code zh} are {@code sh}, {@code ch}, {@code j}.
 *
 * <p>Codes that carry too little information are not emitted (fewer than three Double Metaphone
 * symbols, or fewer than three significant Daitch-Mokotoff digits). Otherwise short names that
 * differ only in vowels, such as Tom and Tim, would count as sounding alike.
 *
 * <p>Beider-Morse was evaluated and left out: it cost 0.3 to 5 ms per token and produced up to 108
 * codes for a single name, which would bloat the index, while still missing Jesus / Haezoos.
 */
public final class PhoneticKeyEncoder {

    private static final int MIN_TOKEN_LENGTH = 3;
    private static final int MAX_TOKEN_LENGTH = 40;
    private static final int MIN_DM_CODE_LENGTH = 3;
    private static final int MIN_DS_SIGNIFICANT_DIGITS = 3;
    private static final int MAX_FORMS = 6;

    private final DoubleMetaphone doubleMetaphone;
    private final DaitchMokotoffSoundex daitchMokotoff = new DaitchMokotoffSoundex();

    public PhoneticKeyEncoder() {
        this.doubleMetaphone = new DoubleMetaphone();
        this.doubleMetaphone.setMaxCodeLen(8);
    }

    public Set<String> keys(String token) {
        Set<String> keys = new LinkedHashSet<>();
        if (token == null || token.length() < MIN_TOKEN_LENGTH || token.length() > MAX_TOKEN_LENGTH
                || !isAsciiLetters(token)) {
            return keys;
        }
        for (String form : crossLanguageForms(token)) {
            addDoubleMetaphone(keys, form);
            addDaitchMokotoff(keys, form);
        }
        return keys;
    }

    /** The token itself plus respellings under other languages' letter values. */
    static Set<String> crossLanguageForms(String token) {
        Set<String> forms = new LinkedHashSet<>();
        forms.add(token);
        if (token.indexOf('j') >= 0) {
            forms.add(token.replace('j', 'h'));
            forms.add(token.replace('j', 'y'));
        }
        if (token.length() > 3 && token.charAt(0) == 'h' && isVowel(token.charAt(1))) {
            forms.add(token.substring(1));
        }
        if (token.indexOf('w') >= 0) {
            forms.add(token.replace('w', 'v'));
        }
        if (token.contains("ll")) {
            forms.add(token.replace("ll", "y"));
        }
        if (token.startsWith("zh")) {
            forms.add("j" + token.substring(2));
        } else if (token.charAt(0) == 'x') {
            forms.add("sh" + token.substring(1));
        } else if (token.charAt(0) == 'q' && token.charAt(1) != 'u') {
            forms.add("ch" + token.substring(1));
        }
        if (forms.size() <= MAX_FORMS) {
            return forms;
        }
        Set<String> capped = new LinkedHashSet<>();
        for (String form : forms) {
            if (capped.size() == MAX_FORMS) {
                break;
            }
            capped.add(form);
        }
        return capped;
    }

    private void addDoubleMetaphone(Set<String> keys, String form) {
        addDoubleMetaphoneCode(keys, doubleMetaphone.doubleMetaphone(form, false));
        addDoubleMetaphoneCode(keys, doubleMetaphone.doubleMetaphone(form, true));
    }

    private static void addDoubleMetaphoneCode(Set<String> keys, String rawCode) {
        if (rawCode == null) {
            return;
        }
        // The alternate code can carry a padding space where a letter has no second reading.
        String code = rawCode.replace(" ", "");
        if (code.length() >= MIN_DM_CODE_LENGTH) {
            keys.add("dm:" + code);
        }
    }

    private void addDaitchMokotoff(Set<String> keys, String form) {
        String encoded;
        try {
            encoded = daitchMokotoff.soundex(form);
        } catch (IllegalArgumentException ex) {
            return;
        }
        if (encoded == null || encoded.isEmpty()) {
            return;
        }
        for (String code : encoded.split("\\|")) {
            if (significantDigits(code) >= MIN_DS_SIGNIFICANT_DIGITS) {
                keys.add("ds:" + code);
            }
        }
    }

    private static int significantDigits(String code) {
        int count = 0;
        for (int i = 0; i < code.length(); i++) {
            if (code.charAt(i) != '0') {
                count++;
            }
        }
        return count;
    }

    private static boolean isVowel(char c) {
        return "aeiou".indexOf(c) >= 0;
    }

    private static boolean isAsciiLetters(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return true;
    }
}
