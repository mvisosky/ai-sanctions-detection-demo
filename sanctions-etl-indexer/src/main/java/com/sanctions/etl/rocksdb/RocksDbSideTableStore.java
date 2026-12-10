package com.sanctions.etl.rocksdb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanctions.etl.rocksdb.SideTableRecords.DirectorshipSideRecord;
import com.sanctions.etl.rocksdb.SideTableRecords.IdentificationSideRecord;
import com.sanctions.etl.rocksdb.SideTableRecords.OwnershipEdgeRecord;
import com.sanctions.etl.rocksdb.SideTableRecords.SanctionSideRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.CompressionType;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Embedded RocksDB side-table store backing the two-pass FtM streaming join.
 * Uses 4 dedicated column families ({@code cf_sanctions}, {@code cf_identifications},
 * {@code cf_ownership}, {@code cf_directorships}) with LZ4 compression and
 * prefix keys formatted as {@code targetEntityId\0edgeId}.
 */
public class RocksDbSideTableStore implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RocksDbSideTableStore.class);

    public static final String CF_SANCTIONS = "cf_sanctions";
    public static final String CF_IDENTIFICATIONS = "cf_identifications";
    public static final String CF_OWNERSHIP = "cf_ownership";
    public static final String CF_DIRECTORSHIPS = "cf_directorships";

    private static final byte KEY_SEPARATOR = 0x00;

    static {
        RocksDB.loadLibrary();
    }

    private final Path dbDirectory;
    private final boolean deleteOnClose;
    private final ObjectMapper objectMapper;
    private final DBOptions dbOptions;
    private final List<ColumnFamilyOptions> cfOptionsList;
    private final RocksDB rocksDb;
    private final ColumnFamilyHandle defaultHandle;
    private final ColumnFamilyHandle sanctionsHandle;
    private final ColumnFamilyHandle identificationsHandle;
    private final ColumnFamilyHandle ownershipHandle;
    private final ColumnFamilyHandle directorshipsHandle;
    private volatile boolean closed;

    public static RocksDbSideTableStore openTemporary(ObjectMapper objectMapper) throws IOException {
        Path tempDir = Files.createTempDirectory("sanctions-ftm-rocksdb-");
        return new RocksDbSideTableStore(tempDir, true, objectMapper);
    }

    public static RocksDbSideTableStore openAt(Path directory, boolean deleteOnClose, ObjectMapper objectMapper)
            throws IOException {
        Files.createDirectories(directory);
        return new RocksDbSideTableStore(directory, deleteOnClose, objectMapper);
    }

    private RocksDbSideTableStore(Path dbDirectory, boolean deleteOnClose, ObjectMapper objectMapper)
            throws IOException {
        this.dbDirectory = Objects.requireNonNull(dbDirectory, "dbDirectory must not be null");
        this.deleteOnClose = deleteOnClose;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");

        this.dbOptions = new DBOptions()
                .setCreateIfMissing(true)
                .setCreateMissingColumnFamilies(true)
                .setMaxBackgroundJobs(4);

        this.cfOptionsList = new ArrayList<>(5);
        List<ColumnFamilyDescriptor> descriptors = new ArrayList<>(5);
        List<byte[]> cfNames = List.of(
                RocksDB.DEFAULT_COLUMN_FAMILY,
                CF_SANCTIONS.getBytes(StandardCharsets.UTF_8),
                CF_IDENTIFICATIONS.getBytes(StandardCharsets.UTF_8),
                CF_OWNERSHIP.getBytes(StandardCharsets.UTF_8),
                CF_DIRECTORSHIPS.getBytes(StandardCharsets.UTF_8)
        );
        for (byte[] cfName : cfNames) {
            ColumnFamilyOptions cfOpts = new ColumnFamilyOptions()
                    .setCompressionType(CompressionType.LZ4_COMPRESSION);
            cfOptionsList.add(cfOpts);
            descriptors.add(new ColumnFamilyDescriptor(cfName, cfOpts));
        }

        List<ColumnFamilyHandle> handles = new ArrayList<>(5);
        try {
            this.rocksDb = RocksDB.open(dbOptions, dbDirectory.toAbsolutePath().toString(), descriptors, handles);
        } catch (RocksDBException e) {
            closeResourcesQuietly(null, handles, cfOptionsList, dbOptions);
            if (deleteOnClose) {
                deleteDirectoryQuietly(dbDirectory);
            }
            throw new IOException("Failed to open RocksDB side-table store at " + dbDirectory, e);
        }

        this.defaultHandle = handles.get(0);
        this.sanctionsHandle = handles.get(1);
        this.identificationsHandle = handles.get(2);
        this.ownershipHandle = handles.get(3);
        this.directorshipsHandle = handles.get(4);
    }

    public Path getDbDirectory() {
        return dbDirectory;
    }

    public void putSanction(SanctionSideRecord record) {
        ensureOpen();
        if (record == null || isBlank(record.targetEntityId()) || isBlank(record.edgeId())) {
            return;
        }
        putJson(sanctionsHandle, composeKey(record.targetEntityId(), record.edgeId()), record);
    }

    public void putIdentification(IdentificationSideRecord record) {
        ensureOpen();
        if (record == null || isBlank(record.holderEntityId()) || isBlank(record.edgeId())) {
            return;
        }
        putJson(identificationsHandle, composeKey(record.holderEntityId(), record.edgeId()), record);
    }

    public void putOwnership(OwnershipEdgeRecord record) {
        ensureOpen();
        if (record == null || isBlank(record.assetEntityId()) || isBlank(record.edgeId())) {
            return;
        }
        putJson(ownershipHandle, composeKey(record.assetEntityId(), record.edgeId()), record);
    }

    public void putDirectorship(DirectorshipSideRecord record) {
        ensureOpen();
        if (record == null || isBlank(record.organizationEntityId()) || isBlank(record.edgeId())) {
            return;
        }
        putJson(directorshipsHandle, composeKey(record.organizationEntityId(), record.edgeId()), record);
    }

    public List<SanctionSideRecord> scanSanctions(String targetEntityId) {
        return scanPrefix(sanctionsHandle, targetEntityId, SanctionSideRecord.class);
    }

    public List<IdentificationSideRecord> scanIdentifications(String holderEntityId) {
        return scanPrefix(identificationsHandle, holderEntityId, IdentificationSideRecord.class);
    }

    public List<OwnershipEdgeRecord> scanOwnershipForAsset(String assetEntityId) {
        return scanPrefix(ownershipHandle, assetEntityId, OwnershipEdgeRecord.class);
    }

    public List<DirectorshipSideRecord> scanDirectorshipsForOrganization(String organizationEntityId) {
        return scanPrefix(directorshipsHandle, organizationEntityId, DirectorshipSideRecord.class);
    }

    public void forEachOwnership(Consumer<OwnershipEdgeRecord> consumer) {
        ensureOpen();
        Objects.requireNonNull(consumer, "consumer must not be null");
        try (RocksIterator it = rocksDb.newIterator(ownershipHandle)) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
                OwnershipEdgeRecord edge = deserialize(it.value(), OwnershipEdgeRecord.class);
                consumer.accept(edge);
            }
        }
    }

    private <T> List<T> scanPrefix(ColumnFamilyHandle handle, String targetEntityId, Class<T> valueType) {
        ensureOpen();
        if (isBlank(targetEntityId)) {
            return List.of();
        }
        byte[] prefix = composePrefix(targetEntityId);
        List<T> results = new ArrayList<>();
        try (RocksIterator it = rocksDb.newIterator(handle)) {
            for (it.seek(prefix); it.isValid(); it.next()) {
                byte[] key = it.key();
                if (!startsWith(key, prefix)) {
                    break;
                }
                results.add(deserialize(it.value(), valueType));
            }
        }
        return results;
    }

    private void putJson(ColumnFamilyHandle handle, byte[] key, Object value) {
        try {
            byte[] payload = objectMapper.writeValueAsBytes(value);
            rocksDb.put(handle, key, payload);
        } catch (IOException | RocksDBException e) {
            throw new IllegalStateException("Failed writing record to RocksDB side table", e);
        }
    }

    private <T> T deserialize(byte[] bytes, Class<T> type) {
        try {
            return objectMapper.readValue(bytes, type);
        } catch (IOException e) {
            throw new IllegalStateException("Failed deserializing RocksDB side-table record", e);
        }
    }

    static byte[] composePrefix(String targetEntityId) {
        byte[] targetBytes = targetEntityId.getBytes(StandardCharsets.UTF_8);
        byte[] prefix = new byte[targetBytes.length + 1];
        System.arraycopy(targetBytes, 0, prefix, 0, targetBytes.length);
        prefix[targetBytes.length] = KEY_SEPARATOR;
        return prefix;
    }

    static byte[] composeKey(String targetEntityId, String edgeId) {
        byte[] targetBytes = targetEntityId.getBytes(StandardCharsets.UTF_8);
        byte[] edgeBytes = edgeId.getBytes(StandardCharsets.UTF_8);
        byte[] key = new byte[targetBytes.length + 1 + edgeBytes.length];
        System.arraycopy(targetBytes, 0, key, 0, targetBytes.length);
        key[targetBytes.length] = KEY_SEPARATOR;
        System.arraycopy(edgeBytes, 0, key, targetBytes.length + 1, edgeBytes.length);
        return key;
    }

    private static boolean startsWith(byte[] key, byte[] prefix) {
        if (key.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (key[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("RocksDbSideTableStore is already closed");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        List<ColumnFamilyHandle> handles = List.of(
                sanctionsHandle, identificationsHandle, ownershipHandle, directorshipsHandle, defaultHandle);
        closeResourcesQuietly(rocksDb, handles, cfOptionsList, dbOptions);
        if (deleteOnClose) {
            deleteDirectoryQuietly(dbDirectory);
        }
    }

    private static void closeResourcesQuietly(
            RocksDB db,
            List<ColumnFamilyHandle> handles,
            List<ColumnFamilyOptions> cfOptions,
            DBOptions dbOptions
    ) {
        for (ColumnFamilyHandle handle : handles) {
            if (handle != null) {
                try {
                    handle.close();
                } catch (Exception ex) {
                    log.debug("Ignoring RocksDB ColumnFamilyHandle close error", ex);
                }
            }
        }
        if (db != null) {
            try {
                db.close();
            } catch (Exception ex) {
                log.debug("Ignoring RocksDB close error", ex);
            }
        }
        for (ColumnFamilyOptions opt : cfOptions) {
            if (opt != null) {
                try {
                    opt.close();
                } catch (Exception ex) {
                    log.debug("Ignoring ColumnFamilyOptions close error", ex);
                }
            }
        }
        if (dbOptions != null) {
            try {
                dbOptions.close();
            } catch (Exception ex) {
                log.debug("Ignoring DBOptions close error", ex);
            }
        }
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ex) {
                            log.debug("Could not delete RocksDB temp path {}", p, ex);
                        }
                    });
        } catch (IOException ex) {
            log.warn("Failed cleaning up RocksDB directory {}", dir, ex);
        }
    }
}
