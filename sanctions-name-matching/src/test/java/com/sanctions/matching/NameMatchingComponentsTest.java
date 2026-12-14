package com.sanctions.matching;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanctions.domain.screening.NameMatchChannel;
import com.sanctions.domain.screening.NameMatchEvidence;
import com.sanctions.matching.analysis.AnalyzedName;
import com.sanctions.matching.analysis.NameAnalyzer;
import com.sanctions.matching.analysis.NameToken;
import com.sanctions.matching.analysis.TokenRole;
import com.sanctions.matching.keys.NameSearchKeys;
import com.sanctions.matching.keys.NameSearchKeys.IndexKeys;
import com.sanctions.matching.phonetic.PhoneticKeyEncoder;
import com.sanctions.matching.score.AlignmentResult;
import com.sanctions.matching.score.NameMatchingSettings;
import com.sanctions.matching.text.ScriptAwareRomanizer;
import com.sanctions.matching.text.ScriptAwareRomanizer.Romanization;
import com.sanctions.matching.text.SpellingVariantFolder;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class NameMatchingComponentsTest {

    private final ScriptAwareRomanizer romanizer = new ScriptAwareRomanizer();
    private final SpellingVariantFolder folder = new SpellingVariantFolder();
    private final PhoneticKeyEncoder phonetic = new PhoneticKeyEncoder();
    private final NameAnalyzer analyzer = new NameAnalyzer();

    @Test
    void romanizerKeepsTheGenericFormFirstAndAddsListStyleSpellings() {
        List<String> cyrillic = romanizer.romanize("Юрий Чайка").stream().map(Romanization::text).toList();
        assertThat(cyrillic.getFirst()).isEqualTo("Urij Cajka");
        assertThat(cyrillic).contains("Yuriy Chayka");

        // Soft signs must not leave an apostrophe that would split or alter the word.
        assertThat(romanizer.romanize("Виктор Анатольевич Бут").stream().map(Romanization::text))
                .contains("Viktor Anatolyevich But");

        assertThat(romanizer.romanize("Müller").stream().map(Romanization::text))
                .containsExactly("Muller", "Mueller");

        assertThat(romanizer.romanize("Viktor Bout").stream().map(Romanization::text))
                .containsExactly("Viktor Bout");

        assertThat(romanizer.romanize("عبد الرشيد")).allMatch(Romanization::abjadOrigin);
        assertThat(romanizer.romanize("习近平").getFirst().text()).isEqualTo("xi jin ping");
    }

    @Test
    void spellingFolderUnifiesRomanizationVariantsButNotDifferentNames() {
        assertThat(folder.keys("rasheed")).contains("rashid");
        assertThat(folder.keys("rashid")).contains("rashid");
        assertThat(folder.keys("rachid")).contains("rashid");
        assertThat(folder.primaryKey("sergey")).isEqualTo(folder.primaryKey("sergei"));
        assertThat(folder.keys("sergej")).contains(folder.primaryKey("sergei"));
        assertThat(folder.primaryKey("viktor")).isEqualTo(folder.primaryKey("victor"));
        assertThat(folder.primaryKey("ivanoff")).isEqualTo(folder.primaryKey("iwanow")).isEqualTo("ivanov");
        assertThat(folder.primaryKey("yuriy")).isEqualTo(folder.primaryKey("yuri"));
        assertThat(folder.keys("alrashid")).contains("rashid");

        assertThat(folder.keys("rashid")).doesNotContainAnyElementsOf(folder.keys("rahman"));
        assertThat(folder.keys("tom")).doesNotContainAnyElementsOf(folder.keys("tim"));

        assertThat(folder.stem("eagles")).isEqualTo("eagle");
        assertThat(folder.stem("industries")).isEqualTo("industry");
        assertThat(folder.stem("business")).isEqualTo("business");

        assertThat(folder.consonantSkeleton("rasheed")).isEqualTo("rshd");
        assertThat(folder.consonantSkeleton("alrshyd")).isEqualTo("rshd");
    }

    @Test
    void phoneticEncoderLinksCrossLanguageSoundAlikesAndSkipsUninformativeCodes() {
        Set<String> jesus = phonetic.keys("jesus");
        assertThat(jesus).containsAnyElementsOf(phonetic.keys("heyzeus"));
        assertThat(jesus).containsAnyElementsOf(phonetic.keys("haezoos"));
        assertThat(phonetic.keys("heyzeus")).containsAnyElementsOf(phonetic.keys("haezoos"));
        assertThat(phonetic.keys("schwarz")).containsAnyElementsOf(phonetic.keys("shvarts"));

        // Two-symbol codes carry too little information to call two names alike.
        assertThat(phonetic.keys("tom")).isEmpty();
        assertThat(phonetic.keys("lee")).isEmpty();
        assertThat(phonetic.keys("al")).isEmpty();
        assertThat(phonetic.keys("eagle")).doesNotContainAnyElementsOf(phonetic.keys("falcon"));
    }

    @Test
    void analyzerAssignsRolesForTitlesParticlesLegalFormsAndDescriptors() {
        AnalyzedName person = analyzer.analyzeAll("Sheikh Abdul Rasheed bin Ali al-Thani Jr.", NameKind.PERSON).getFirst();
        assertThat(person.tokens()).extracting(NameToken::text)
                .containsExactly("sheikh", "abd", "rasheed", "bin", "ali", "thani", "jr");
        assertThat(person.tokens()).extracting(NameToken::role).containsExactly(
                TokenRole.HONORIFIC, TokenRole.CORE, TokenRole.MIDDLE, TokenRole.PARTICLE,
                TokenRole.MIDDLE, TokenRole.CORE, TokenRole.HONORIFIC);

        AnalyzedName org = analyzer.analyzeAll("OOO Eagle Pharma Trading Co., Ltd.", NameKind.ORGANIZATION).getFirst();
        assertThat(org.tokens()).extracting(NameToken::role).containsExactly(
                TokenRole.LEGAL_FORM, TokenRole.CORE, TokenRole.DESCRIPTOR, TokenRole.DESCRIPTOR,
                TokenRole.LEGAL_FORM, TokenRole.LEGAL_FORM);

        // A title is part of the name when nothing else is left.
        AnalyzedName onlyTitle = analyzer.analyzeAll("Sheikh", NameKind.PERSON).getFirst();
        assertThat(onlyTitle.tokens()).extracting(NameToken::role).containsExactly(TokenRole.CORE);

        // Titles are not stripped from organisation names, and legal forms are not stripped from people.
        assertThat(analyzer.analyzeAll("General Electric", NameKind.ORGANIZATION).getFirst().tokens())
                .extracting(NameToken::role).doesNotContain(TokenRole.HONORIFIC);
        assertThat(analyzer.analyzeAll("Li Co", NameKind.PERSON).getFirst().tokens())
                .extracting(NameToken::role).doesNotContain(TokenRole.LEGAL_FORM);
    }

    @Test
    void lowInformationWordsNeverProduceSearchKeys() {
        NameSearchKeys keys = new NameSearchKeys(analyzer);

        IndexKeys person = keys.forIndex(List.of("Dr. Sheikh John de la Cruz Jr."), NameKind.PERSON);
        assertThat(person.nameKeys()).contains("v:john", "n:john");
        assertThat(person.nameKeys()).noneMatch(k -> k.endsWith(":dr") || k.endsWith(":sheikh") || k.endsWith(":jr")
                || k.equals("v:de") || k.equals("v:la"));

        IndexKeys org = keys.forIndex(List.of("Eagle Drugs Co., Ltd."), NameKind.ORGANIZATION);
        assertThat(org.nameKeys()).contains("s:eagle", "c:PHARMA");
        assertThat(org.nameKeys()).noneMatch(k -> k.equals("v:ltd") || k.equals("v:ko") || k.equals("v:co"));
    }

    @Test
    void softOnlyMatchesAreCappedBelowTheDefaultAlertThreshold() {
        NameMatcher matcher = new NameMatcher();

        AlignmentResult soundAlikeOnly = matcher.score("Heyzeus", "Jesus", NameKind.PERSON);
        assertThat(soundAlikeOnly.anchored()).isFalse();
        assertThat(soundAlikeOnly.score()).isEqualTo(NameMatchingSettings.DEFAULT_SOFT_ONLY_CAP);

        AlignmentResult nicknameOnly = matcher.score("Bill", "William", NameKind.PERSON);
        assertThat(nicknameOnly.anchored()).isFalse();
        assertThat(nicknameOnly.score()).isEqualTo(NameMatchingSettings.DEFAULT_SOFT_ONLY_CAP);

        AlignmentResult anchoredBySurname = matcher.score("Bill Clinton", "William Clinton", NameKind.PERSON);
        assertThat(anchoredBySurname.anchored()).isTrue();
        assertThat(anchoredBySurname.score()).isGreaterThan(0.88);
    }

    @Test
    void everyChannelCanBeSwitchedOff() {
        NameMatcher exactOnly = new NameMatcher(NameMatchingSettings.allChannelsDisabled());

        assertThat(exactOnly.score("Heyzeus Garcia", "Jesus Garcia", NameKind.PERSON).score()).isLessThan(0.60);
        assertThat(exactOnly.score("Bill Clinton", "William Clinton", NameKind.PERSON).score()).isLessThan(0.60);
        assertThat(exactOnly.score("Abdul Rasheed", "Abd al-Rashid", NameKind.PERSON).score()).isLessThan(0.60);
        assertThat(exactOnly.score("Eagles Pharma Inc", "Eagle Drugs Co.", NameKind.ORGANIZATION).score())
                .isLessThan(0.60);
        assertThat(exactOnly.score("Viktor Bout", "Viktor Bout", NameKind.PERSON).score()).isEqualTo(1.0);
    }

    @Test
    void evidenceNamesTheChannelForEachRequestedExample() {
        NameMatcher matcher = new NameMatcher();

        assertThat(channels(matcher.score("Heyzeus Garcia", "Jesus Garcia", NameKind.PERSON)))
                .containsExactlyInAnyOrder(NameMatchChannel.PHONETIC, NameMatchChannel.EXACT);
        assertThat(channels(matcher.score("Abdul Rasheed", "Abd al-Rashid", NameKind.PERSON)))
                .containsExactlyInAnyOrder(NameMatchChannel.EXACT, NameMatchChannel.TRANSLITERATION);
        assertThat(channels(matcher.score("Billy Clinton", "William Clinton", NameKind.PERSON)))
                .containsExactlyInAnyOrder(NameMatchChannel.NICKNAME, NameMatchChannel.EXACT);
        assertThat(channels(matcher.score("Eagles Pharma Inc", "Eagle Drugs Co.", NameKind.ORGANIZATION)))
                .containsExactlyInAnyOrder(NameMatchChannel.TRANSLITERATION, NameMatchChannel.SEMANTIC);
    }

    private static List<NameMatchChannel> channels(AlignmentResult result) {
        return result.evidence().stream().map(NameMatchEvidence::channel).toList();
    }
}
