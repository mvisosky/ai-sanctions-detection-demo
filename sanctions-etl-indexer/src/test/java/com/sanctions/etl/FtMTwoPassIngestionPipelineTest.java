package com.sanctions.etl;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.domain.screening.EntitySchemaType;
import com.sanctions.domain.screening.ProgramTier;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.etl.FtMTwoPassIngestionPipeline.IngestionSummary;
import com.sanctions.etl.rocksdb.SideTableRecords.OwnershipEdgeRecord;
import com.sanctions.etl.source.FtMEntityRecord;
import com.sanctions.etl.source.OpenSanctionsManifestParser;
import com.sanctions.etl.source.OpenSanctionsManifestParser.OpenSanctionsManifest;
import com.sanctions.etl.transform.EntityNormalizer;
import com.sanctions.etl.transform.EntityNormalizer.StrippedName;
import com.sanctions.etl.transform.IndexableEntity;
import com.sanctions.etl.transform.NameSearchFields;
import com.sanctions.etl.transform.NameSearchFieldsBuilder;
import com.sanctions.matching.NameMatchingRuleset;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class FtMTwoPassIngestionPipelineTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final EntityNormalizer normalizer = new EntityNormalizer();

    @Test
    void manifestParserProducesDeterministicDatasetVersionId() throws Exception {
        OpenSanctionsManifestParser parser = new OpenSanctionsManifestParser(objectMapper);
        Path manifestPath = Path.of(getClass().getResource("/fixtures/sample-index.json").toURI());

        OpenSanctionsManifest first = parser.parse(manifestPath);
        OpenSanctionsManifest second = parser.parse(manifestPath);

        assertThat(first.datasetVersionId()).startsWith("os-2026-12-10T1200Z-");
        assertThat(first.datasetVersionId()).hasSize("os-2026-12-10T1200Z-".length() + 6);
        assertThat(first.datasetVersionId()).isEqualTo(second.datasetVersionId());
        assertThat(first.entityCount()).isEqualTo(5L);
    }

    @Test
    void twoPassRocksDbPipelineJoinsSideTablesTransliteratesAndSegregatesWeakAliases() throws Exception {
        Path ftmPath = Path.of(getClass().getResource("/fixtures/sample-entities.ftm.json").toURI());
        FtMTwoPassIngestionPipeline pipeline = new FtMTwoPassIngestionPipeline(objectMapper, normalizer, 2);

        List<IndexableEntity> emittedEntities = new ArrayList<>();
        List<OwnershipEdgeRecord> emittedEdges = new ArrayList<>();

        IngestionSummary summary = pipeline.execute(
                ftmPath,
                emittedEntities::addAll,
                emittedEdges::addAll
        );
        List<SanctionedEntityDocument> emittedDocs = emittedEntities.stream()
                .map(IndexableEntity::document)
                .toList();

        assertThat(summary.documentsEmitted()).isEqualTo(5L);
        assertThat(summary.sanctionEdgesIndexed()).isEqualTo(4L);
        assertThat(summary.identificationEdgesIndexed()).isEqualTo(1L);
        assertThat(summary.ownershipEdgesIndexed()).isEqualTo(1L);
        assertThat(summary.directorshipEdgesIndexed()).isEqualTo(1L);
        assertThat(summary.ownershipEdgesEmitted()).isEqualTo(1L);

        Map<String, SanctionedEntityDocument> byId = emittedDocs.stream()
                .collect(Collectors.toMap(SanctionedEntityDocument::entityId, Function.identity()));

        // 1. Person: Cyrillic transliteration, passport join, TIER_1_STRICT, weak_aliases isolated
        SanctionedEntityDocument person = byId.get("os-person-001");
        assertThat(person).isNotNull();
        assertThat(person.schemaType()).isEqualTo(EntitySchemaType.PERSON);
        assertThat(person.programTier()).isEqualTo(ProgramTier.TIER_1_STRICT);
        assertThat(person.activeSanction()).isTrue();
        assertThat(person.strongNames()).contains("Viktor Bout", "Victor Bout", "Viktor Butt");
        assertThat(person.strongNames().stream().anyMatch(n -> n.toLowerCase().contains("viktor") && n.toLowerCase().contains("but")))
                .isTrue();
        assertThat(person.strongNames()).doesNotContain("Merchant of Death", "Boris");
        assertThat(person.weakAliases()).containsExactlyInAnyOrder("Merchant of Death", "Boris");
        assertThat(person.idNumbers()).contains("RU99112233");
        assertThat(person.birthDates()).contains("1967-01-13");
        assertThat(person.birthYears()).contains(1967);
        assertThat(person.countries()).contains("RU");
        assertThat(person.sanctionPrograms()).containsExactlyInAnyOrder("SDGT", "NPWMD");

        // 2. Company: ordered legal form stripping, TIER_2_STANDARD, weak alias isolated
        SanctionedEntityDocument company = byId.get("os-company-001");
        assertThat(company).isNotNull();
        assertThat(company.schemaType()).isEqualTo(EntitySchemaType.COMPANY);
        assertThat(company.programTier()).isEqualTo(ProgramTier.TIER_2_STANDARD);
        assertThat(company.activeSanction()).isTrue();
        assertThat(company.strongNames()).contains("Volga Energy Trading", "Volga Energy Holdings", "Volga Energy", "Volga Trading");
        assertThat(company.legalForms()).contains("LLC", "GmbH", "OAO", "S.A.");
        assertThat(company.weakAliases()).containsExactly("Volga");
        assertThat(company.strongNames()).doesNotContain("Volga");
        assertThat(company.idNumbers()).contains("7701234567");

        // 3. Vessel: IMO normalized both with and without prefix, TIER_1_STRICT (IRAN)
        SanctionedEntityDocument vessel = byId.get("os-vessel-001");
        assertThat(vessel).isNotNull();
        assertThat(vessel.schemaType()).isEqualTo(EntitySchemaType.VESSEL);
        assertThat(vessel.programTier()).isEqualTo(ProgramTier.TIER_1_STRICT);
        assertThat(vessel.idNumbers()).contains("IMO9123456", "9123456");
        assertThat(vessel.countries()).contains("IR");

        // 4. PEP entity: PEP_WATCHLIST, activeSanction=false
        SanctionedEntityDocument pep = byId.get("os-pep-001");
        assertThat(pep).isNotNull();
        assertThat(pep.programTier()).isEqualTo(ProgramTier.PEP_WATCHLIST);
        assertThat(pep.activeSanction()).isFalse();

        // 5. Delisted company: activeSanction=false
        SanctionedEntityDocument delisted = byId.get("os-delisted-001");
        assertThat(delisted).isNotNull();
        assertThat(delisted.activeSanction()).isFalse();
        assertThat(delisted.legalForms()).contains("Ltd");

        // 6. Ownership edge emitted cleanly
        assertThat(emittedEdges).hasSize(1);
        OwnershipEdgeRecord edge = emittedEdges.getFirst();
        assertThat(edge.ownerEntityId()).isEqualTo("os-person-001");
        assertThat(edge.assetEntityId()).isEqualTo("os-company-001");
        assertThat(edge.percentage()).isEqualByComparingTo(new BigDecimal("60"));
    }

    @Test
    void pipelineDerivesNameSearchFieldsFromStrongNamesOnly() throws Exception {
        Path ftmPath = Path.of(getClass().getResource("/fixtures/sample-entities.ftm.json").toURI());
        FtMTwoPassIngestionPipeline pipeline = new FtMTwoPassIngestionPipeline(objectMapper, normalizer, 2);

        List<IndexableEntity> emittedEntities = new ArrayList<>();
        pipeline.execute(ftmPath, emittedEntities::addAll, null);

        Map<String, NameSearchFields> searchById = emittedEntities.stream()
                .collect(Collectors.toMap(e -> e.document().entityId(), IndexableEntity::searchFields));

        NameSearchFields person = searchById.get("os-person-001");
        assertThat(person.nameRuleset()).isEqualTo(NameMatchingRuleset.VERSION);
        // BGN romanization of the Cyrillic original; the generic ICU form stored in strong_names differs.
        assertThat(person.nameVariants()).contains("Viktor Anatolyevich But");
        assertThat(person.nameKeys()).contains("v:viktor", "n:victor", "v:but");
        assertThat(person.namePhoneticKeys()).isNotEmpty();
        // No model is configured, so no vectors are written.
        assertThat(person.nameVectors()).isEmpty();

        // Weak aliases "Merchant of Death" and "Boris" must not reach any derived field.
        assertThat(String.join(" ", person.nameVariants()).toLowerCase())
                .doesNotContain("merchant").doesNotContain("death").doesNotContain("boris");
        assertThat(person.nameKeys())
                .noneMatch(k -> k.contains("merchant") || k.contains("death") || k.contains("boris"));

        NameSearchFields company = searchById.get("os-company-001");
        assertThat(company.nameKeys()).contains("s:volga", "c:ENERGY", "c:TRADING");
        // Legal forms never become search keys, and the weak alias "Volga" alone adds nothing new.
        assertThat(company.nameKeys())
                .noneMatch(k -> k.equals("v:llc") || k.equals("v:gmbh") || k.equals("v:oao"));
    }

    @Test
    void derivedSearchFieldsDoNotChangeTheContentHash() {
        FtMEntityRecord cyrillic = new FtMEntityRecord(
                "os-hash-2",
                "Юрий Чайка",
                "Person",
                List.of(),
                List.of("us_ofac_sdn"),
                Map.of("name", List.of("Юрий Чайка"), "topics", List.of("sanction")),
                true,
                null,
                null,
                null
        );
        SanctionedEntityDocument doc = normalizer.normalize(cyrillic, List.of(), List.of());
        NameSearchFields search = new NameSearchFieldsBuilder().build(cyrillic, doc);

        // strong_names keeps the generic romanization that existing hashes were computed from;
        // the list-style romanization lives only in the derived field.
        assertThat(doc.strongNames()).containsExactly("Urij Cajka");
        assertThat(search.nameVariants()).containsExactly("Yuriy Chayka");
        assertThat(doc.contentHash()).isEqualTo(normalizer.computeContentHash(
                doc.canonicalId(), doc.schemaType(), doc.programTier(), doc.activeSanction(),
                List.of("Urij Cajka"), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));
    }

    @Test
    void corporateDesignatorStripperGuardsAgainstEmptyingShortNames() {
        StrippedName onlyDesignator = normalizer.stripCorporateDesignators("LLC");
        assertThat(onlyDesignator.cleanedName()).isEqualTo("LLC");
        assertThat(onlyDesignator.extractedLegalForms()).isEmpty();

        StrippedName singleCharPlusDesignator = normalizer.stripCorporateDesignators("X Ltd");
        assertThat(singleCharPlusDesignator.cleanedName()).isEqualTo("X Ltd");
        assertThat(singleCharPlusDesignator.extractedLegalForms()).isEmpty();

        StrippedName normalCompany = normalizer.stripCorporateDesignators("Sberbank PJSC");
        assertThat(normalCompany.cleanedName()).isEqualTo("Sberbank");
        assertThat(normalCompany.extractedLegalForms()).containsExactly("PJSC");
    }

    @Test
    void contentHashIgnoresVolatileTimestampsAndOrderButDetectsScreeningFieldChanges() {
        FtMEntityRecord v1 = new FtMEntityRecord(
                "os-hash-1",
                "Alpha Trading LLC",
                "Company",
                List.of(),
                List.of("us_ofac_sdn"),
                Map.of(
                        "name", List.of("Alpha Trading LLC", "Beta Holding Inc"),
                        "country", List.of("ru", "ae"),
                        "topics", List.of("sanction")
                ),
                true,
                "2025-01-01T00:00:00Z",
                "2026-01-01T00:00:00Z",
                "2026-01-01T00:00:00Z"
        );

        FtMEntityRecord v1DifferentTimestampsAndOrder = new FtMEntityRecord(
                "os-hash-1",
                "Alpha Trading LLC",
                "Company",
                List.of(),
                List.of("us_ofac_sdn"),
                Map.of(
                        "name", List.of("Beta Holding Inc", "Alpha Trading LLC"),
                        "country", List.of("AE", "RU"),
                        "topics", List.of("sanction")
                ),
                true,
                "2025-05-05T00:00:00Z",
                "2026-12-10T12:00:00Z",
                "2026-12-10T12:00:00Z"
        );

        FtMEntityRecord v2AddedAlias = new FtMEntityRecord(
                "os-hash-1",
                "Alpha Trading LLC",
                "Company",
                List.of(),
                List.of("us_ofac_sdn"),
                Map.of(
                        "name", List.of("Alpha Trading LLC", "Beta Holding Inc", "Gamma Corp"),
                        "country", List.of("ru", "ae"),
                        "topics", List.of("sanction")
                ),
                true,
                "2025-01-01T00:00:00Z",
                "2026-12-10T12:00:00Z",
                "2026-12-10T12:00:00Z"
        );

        SanctionedEntityDocument doc1 = normalizer.normalize(v1, List.of(), List.of());
        SanctionedEntityDocument doc1Reordered = normalizer.normalize(v1DifferentTimestampsAndOrder, List.of(), List.of());
        SanctionedEntityDocument doc2 = normalizer.normalize(v2AddedAlias, List.of(), List.of());

        assertThat(doc1.contentHash()).hasSize(64);
        assertThat(doc1.contentHash()).isEqualTo(doc1Reordered.contentHash());
        assertThat(doc1.contentHash()).isNotEqualTo(doc2.contentHash());
    }
}
