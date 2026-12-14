package com.sanctions.matching.analysis;

import com.sanctions.matching.lexicon.NameLexicon.VariantType;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * One analysed word of a name together with every key it can be matched by.
 *
 * @param text             lower-case ASCII form of the word
 * @param role             part the word plays in the name
 * @param variantKeys      spelling-fold keys; two tokens sharing one are spelling variants
 * @param stem             plural-stripped form for organisation names, otherwise equal to {@code text}
 * @param variantClasses   lexicon classes the word belongs to (nicknames, cognates, romanizations)
 * @param concepts         business concepts the word names (organisations only)
 * @param phoneticKeys     phonetic codes; two tokens sharing one sound alike
 * @param skeleton         consonant skeleton, for comparison with names from unvowelled scripts
 * @param skeletonEligible whether this word looks like it came from an unvowelled script
 */
public record NameToken(
        String text,
        TokenRole role,
        Set<String> variantKeys,
        String stem,
        Map<String, VariantType> variantClasses,
        Set<String> concepts,
        Set<String> phoneticKeys,
        String skeleton,
        boolean skeletonEligible
) {
    public NameToken {
        // Insertion order is kept: the first key is the primary one.
        variantKeys = variantKeys == null
                ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(variantKeys));
        variantClasses = variantClasses == null ? Map.of() : Map.copyOf(variantClasses);
        concepts = concepts == null ? Set.of() : Set.copyOf(concepts);
        phoneticKeys = phoneticKeys == null ? Set.of() : Set.copyOf(phoneticKeys);
        skeleton = skeleton == null ? "" : skeleton;
    }

    public double weight() {
        return role.weight();
    }

    /** First spelling-fold key, or the text itself when the token has none. */
    public String primaryVariantKey() {
        return variantKeys.isEmpty() ? text : variantKeys.iterator().next();
    }
}
