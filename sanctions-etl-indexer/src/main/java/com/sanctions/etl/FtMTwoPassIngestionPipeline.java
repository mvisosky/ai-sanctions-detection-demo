package com.sanctions.etl;

import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sanctions.domain.screening.SanctionedEntityDocument;
import com.sanctions.etl.rocksdb.RocksDbSideTableStore;
import com.sanctions.etl.rocksdb.SideTableRecords.DirectorshipSideRecord;
import com.sanctions.etl.rocksdb.SideTableRecords.IdentificationSideRecord;
import com.sanctions.etl.rocksdb.SideTableRecords.OwnershipEdgeRecord;
import com.sanctions.etl.rocksdb.SideTableRecords.SanctionSideRecord;
import com.sanctions.etl.source.FtMEntityRecord;
import com.sanctions.etl.transform.EntityNormalizer;
import com.sanctions.etl.transform.IndexableEntity;
import com.sanctions.etl.transform.NameSearchFieldsBuilder;
import java.io.BufferedReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Memory-bounded two-pass streaming ETL pipeline for FollowTheMoney NDJSON ({@code entities.ftm.json}).
 * <ul>
 *   <li><b>Pass 1</b>: Streams NDJSON via Jackson {@link MappingIterator} and populates embedded RocksDB
 *       column families ({@code cf_sanctions}, {@code cf_identifications}, {@code cf_ownership},
 *       {@code cf_directorships}).</li>
 *   <li><b>Pass 2</b>: Re-streams NDJSON for primary target schemas ({@code Person}, {@code Company},
 *       {@code Organization}, {@code LegalEntity}, {@code Vessel}), performs prefix-keyed RocksDB joins,
 *       normalizes via {@link EntityNormalizer}, derives search fields via
 *       {@link NameSearchFieldsBuilder}, and emits {@link IndexableEntity} batches plus
 *       {@link OwnershipEdgeRecord} batches without loading the file into memory.</li>
 * </ul>
 */
public class FtMTwoPassIngestionPipeline {

    private static final Logger log = LoggerFactory.getLogger(FtMTwoPassIngestionPipeline.class);

    public static final int DEFAULT_BATCH_SIZE = 2_000;
    private static final long PASS1_PROGRESS_INTERVAL = 50_000L;
    private static final long PASS2_DOC_PROGRESS_INTERVAL = 10_000L;
    private static final long PASS2_OWNERSHIP_PROGRESS_INTERVAL = 50_000L;

    private static final Set<String> TARGET_SCHEMAS = Set.of(
            "Person",
            "Company",
            "Organization",
            "LegalEntity",
            "Vessel"
    );

    private final ObjectMapper objectMapper;
    private final EntityNormalizer normalizer;
    private final NameSearchFieldsBuilder searchFieldsBuilder;
    private final int batchSize;

    public FtMTwoPassIngestionPipeline(ObjectMapper objectMapper, EntityNormalizer normalizer) {
        this(objectMapper, normalizer, DEFAULT_BATCH_SIZE);
    }

    public FtMTwoPassIngestionPipeline(ObjectMapper objectMapper, EntityNormalizer normalizer, int batchSize) {
        this(objectMapper, normalizer, batchSize, new NameSearchFieldsBuilder());
    }

    public FtMTwoPassIngestionPipeline(
            ObjectMapper objectMapper,
            EntityNormalizer normalizer,
            int batchSize,
            NameSearchFieldsBuilder searchFieldsBuilder
    ) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.normalizer = Objects.requireNonNull(normalizer, "normalizer must not be null");
        this.searchFieldsBuilder = Objects.requireNonNull(
                searchFieldsBuilder, "searchFieldsBuilder must not be null");
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        this.batchSize = batchSize;
    }

    public IngestionSummary execute(
            Path ftmNdjsonPath,
            Consumer<List<IndexableEntity>> documentBatchConsumer,
            Consumer<List<OwnershipEdgeRecord>> ownershipBatchConsumer
    ) throws IOException {
        Objects.requireNonNull(ftmNdjsonPath, "ftmNdjsonPath must not be null");
        Objects.requireNonNull(documentBatchConsumer, "documentBatchConsumer must not be null");

        Instant start = Instant.now();
        ObjectReader reader = objectMapper.readerFor(FtMEntityRecord.class);

        try (RocksDbSideTableStore sideStore = RocksDbSideTableStore.openTemporary(objectMapper)) {
            log.info("Starting Pass 1 (RocksDB side-table indexing) for {}", ftmNdjsonPath.toAbsolutePath());
            Pass1Stats pass1 = runPass1(ftmNdjsonPath, reader, sideStore);
            Instant pass1Done = Instant.now();
            log.info("Pass 1 completed in {} ms: totalLines={}, sanctions={}, identifications={}, ownership={}, directorships={}",
                    Duration.between(start, pass1Done).toMillis(),
                    pass1.totalLines(), pass1.sanctionEdges(), pass1.identificationEdges(),
                    pass1.ownershipEdges(), pass1.directorshipEdges());

            log.info("Starting Pass 2 (entity normalization & batch emission) for {}", ftmNdjsonPath.toAbsolutePath());
            Pass2Stats pass2 = runPass2(
                    ftmNdjsonPath, reader, sideStore, documentBatchConsumer, ownershipBatchConsumer);
            Instant pass2Done = Instant.now();
            log.info("Pass 2 completed in {} ms: emittedDocs={}, emittedOwnershipEdges={}",
                    Duration.between(pass1Done, pass2Done).toMillis(),
                    pass2.emittedDocuments(), pass2.emittedOwnershipEdges());

            return new IngestionSummary(
                    pass1.totalLines(),
                    pass1.sanctionEdges(),
                    pass1.identificationEdges(),
                    pass1.ownershipEdges(),
                    pass1.directorshipEdges(),
                    pass2.emittedDocuments(),
                    pass2.emittedOwnershipEdges(),
                    pass2.contentHashesByCanonicalId(),
                    Duration.between(start, pass1Done).toMillis(),
                    Duration.between(pass1Done, pass2Done).toMillis()
            );
        }
    }

    private Pass1Stats runPass1(Path ftmPath, ObjectReader reader, RocksDbSideTableStore store) throws IOException {
        Instant pass1Start = Instant.now();
        long totalLines = 0;
        long sanctions = 0;
        long identifications = 0;
        long ownerships = 0;
        long directorships = 0;

        try (BufferedReader br = Files.newBufferedReader(ftmPath, StandardCharsets.UTF_8);
             MappingIterator<FtMEntityRecord> it = reader.readValues(br)) {
            while (it.hasNext()) {
                FtMEntityRecord rec = it.next();
                totalLines++;
                if (totalLines % PASS1_PROGRESS_INTERVAL == 0) {
                    log.info("Pass 1 progress: lines={}, sanctions={}, identifications={}, ownership={}, directorships={} ({} ms)",
                            totalLines, sanctions, identifications, ownerships, directorships,
                            Duration.between(pass1Start, Instant.now()).toMillis());
                }
                if (rec == null || rec.schema() == null || rec.id() == null) {
                    continue;
                }
                switch (rec.schema()) {
                    case "Sanction" -> {
                        List<String> targetIds = rec.propertyValues("entity");
                        for (String targetId : targetIds) {
                            if (targetId != null && !targetId.isBlank()) {
                                store.putSanction(new SanctionSideRecord(
                                        rec.id(),
                                        targetId.trim(),
                                        rec.propertyValues("program"),
                                        rec.firstProperty("authority"),
                                        rec.firstProperty("status"),
                                        rec.firstProperty("startDate"),
                                        rec.firstProperty("endDate"),
                                        rec.datasets()
                                ));
                                sanctions++;
                            }
                        }
                    }
                    case "Identification", "Passport" -> {
                        List<String> holders = rec.propertyValues("holder");
                        String number = rec.firstProperty("number");
                        if (number == null) {
                            number = rec.firstProperty("passportNumber");
                        }
                        if (number != null) {
                            for (String holderId : holders) {
                                if (holderId != null && !holderId.isBlank()) {
                                    store.putIdentification(new IdentificationSideRecord(
                                            rec.id(),
                                            holderId.trim(),
                                            rec.firstProperty("type"),
                                            number,
                                            rec.firstProperty("country")
                                    ));
                                    identifications++;
                                }
                            }
                        }
                    }
                    case "Ownership" -> {
                        List<String> owners = rec.propertyValues("owner");
                        List<String> assets = rec.propertyValues("asset");
                        BigDecimal percentage = parsePercentage(rec.firstProperty("percentage"));
                        String role = rec.firstProperty("role");
                        String startDate = rec.firstProperty("startDate");
                        String endDate = rec.firstProperty("endDate");
                        for (String assetId : assets) {
                            for (String ownerId : owners) {
                                if (assetId != null && !assetId.isBlank() && ownerId != null && !ownerId.isBlank()) {
                                    String compositeEdgeId = rec.id() + ":" + ownerId.trim();
                                    store.putOwnership(new OwnershipEdgeRecord(
                                            compositeEdgeId,
                                            ownerId.trim(),
                                            assetId.trim(),
                                            percentage,
                                            role,
                                            startDate,
                                            endDate
                                    ));
                                    ownerships++;
                                }
                            }
                        }
                    }
                    case "Directorship" -> {
                        List<String> directors = rec.propertyValues("director");
                        List<String> orgs = rec.propertyValues("organization");
                        String role = rec.firstProperty("role");
                        String startDate = rec.firstProperty("startDate");
                        String endDate = rec.firstProperty("endDate");
                        for (String orgId : orgs) {
                            for (String directorId : directors) {
                                if (orgId != null && !orgId.isBlank() && directorId != null && !directorId.isBlank()) {
                                    String compositeEdgeId = rec.id() + ":" + directorId.trim();
                                    store.putDirectorship(new DirectorshipSideRecord(
                                            compositeEdgeId,
                                            directorId.trim(),
                                            orgId.trim(),
                                            role,
                                            startDate,
                                            endDate
                                    ));
                                    directorships++;
                                }
                            }
                        }
                    }
                    default -> {
                        // Primary entities and other schemas are handled in Pass 2
                    }
                }
            }
        }
        return new Pass1Stats(totalLines, sanctions, identifications, ownerships, directorships);
    }

    private Pass2Stats runPass2(
            Path ftmPath,
            ObjectReader reader,
            RocksDbSideTableStore store,
            Consumer<List<IndexableEntity>> documentBatchConsumer,
            Consumer<List<OwnershipEdgeRecord>> ownershipBatchConsumer
    ) throws IOException {
        Instant pass2Start = Instant.now();
        long scannedLines = 0;
        long emittedDocs = 0;
        long nextDocProgressLog = PASS2_DOC_PROGRESS_INTERVAL;
        long emittedOwnerships = 0;
        Map<String, String> contentHashes = new HashMap<>();
        List<IndexableEntity> docBatch = new ArrayList<>(batchSize);

        try (BufferedReader br = Files.newBufferedReader(ftmPath, StandardCharsets.UTF_8);
             MappingIterator<FtMEntityRecord> it = reader.readValues(br)) {
            while (it.hasNext()) {
                FtMEntityRecord rec = it.next();
                scannedLines++;
                if (rec == null || rec.id() == null || rec.schema() == null) {
                    continue;
                }
                if (!TARGET_SCHEMAS.contains(rec.schema())) {
                    continue;
                }

                List<SanctionSideRecord> sanctions = store.scanSanctions(rec.id());
                List<IdentificationSideRecord> identifications = store.scanIdentifications(rec.id());

                SanctionedEntityDocument doc = normalizer.normalize(rec, sanctions, identifications);
                if (doc.strongNames().isEmpty()) {
                    continue;
                }

                // Derived search fields come from the raw record's strong-name sources only and stay
                // outside content_hash, which the normalizer computed above.
                docBatch.add(new IndexableEntity(doc, searchFieldsBuilder.build(rec, doc)));
                contentHashes.put(doc.canonicalId(), doc.contentHash());
                emittedDocs++;

                if (docBatch.size() >= batchSize) {
                    documentBatchConsumer.accept(List.copyOf(docBatch));
                    docBatch.clear();
                    if (emittedDocs >= nextDocProgressLog) {
                        log.info("Pass 2 progress: scannedLines={}, emittedDocs={} ({} ms)",
                                scannedLines, emittedDocs,
                                Duration.between(pass2Start, Instant.now()).toMillis());
                        nextDocProgressLog = ((emittedDocs / PASS2_DOC_PROGRESS_INTERVAL) + 1)
                                * PASS2_DOC_PROGRESS_INTERVAL;
                    }
                }
            }
        }

        if (!docBatch.isEmpty()) {
            documentBatchConsumer.accept(List.copyOf(docBatch));
            docBatch.clear();
        }

        if (ownershipBatchConsumer != null) {
            List<OwnershipEdgeRecord> edgeBatch = new ArrayList<>(batchSize);
            long[] edgeCounter = new long[] {0L};
            long[] nextEdgeProgressLog = new long[] {PASS2_OWNERSHIP_PROGRESS_INTERVAL};
            store.forEachOwnership(edge -> {
                edgeBatch.add(edge);
                edgeCounter[0]++;
                if (edgeBatch.size() >= batchSize) {
                    ownershipBatchConsumer.accept(List.copyOf(edgeBatch));
                    edgeBatch.clear();
                    if (edgeCounter[0] >= nextEdgeProgressLog[0]) {
                        log.info("Pass 2 ownership progress: emittedOwnershipEdges={} ({} ms)",
                                edgeCounter[0],
                                Duration.between(pass2Start, Instant.now()).toMillis());
                        nextEdgeProgressLog[0] = ((edgeCounter[0] / PASS2_OWNERSHIP_PROGRESS_INTERVAL) + 1)
                                * PASS2_OWNERSHIP_PROGRESS_INTERVAL;
                    }
                }
            });
            if (!edgeBatch.isEmpty()) {
                ownershipBatchConsumer.accept(List.copyOf(edgeBatch));
                edgeBatch.clear();
            }
            emittedOwnerships = edgeCounter[0];
        }

        return new Pass2Stats(emittedDocs, emittedOwnerships, Map.copyOf(contentHashes));
    }

    static BigDecimal parsePercentage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.trim().replace("%", "").replace(",", ".").trim();
        try {
            return new BigDecimal(cleaned);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private record Pass1Stats(
            long totalLines,
            long sanctionEdges,
            long identificationEdges,
            long ownershipEdges,
            long directorshipEdges
    ) {}

    private record Pass2Stats(
            long emittedDocuments,
            long emittedOwnershipEdges,
            Map<String, String> contentHashesByCanonicalId
    ) {}

    public record IngestionSummary(
            long totalLinesRead,
            long sanctionEdgesIndexed,
            long identificationEdgesIndexed,
            long ownershipEdgesIndexed,
            long directorshipEdgesIndexed,
            long documentsEmitted,
            long ownershipEdgesEmitted,
            Map<String, String> contentHashesByCanonicalId,
            long pass1ElapsedMs,
            long pass2ElapsedMs
    ) {}
}
