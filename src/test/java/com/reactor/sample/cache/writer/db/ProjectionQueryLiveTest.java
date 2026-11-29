package com.reactor.sample.cache.writer.db;

import com.reactor.rust.cache.config.CacheProperties;
import com.reactor.sample.cache.writer.json.CustomerJsonWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import java.util.LinkedHashMap;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "sample.writer.jdbc.integration", matches = "true")
class ProjectionQueryLiveTest {
    @Test
    void detailPaginationUsesBoundedLookaheadWithoutEmptyFetchOrDuplicateRows() throws Exception {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        var source = new TrackingSource();
        source.setURL(properties.get("sample.db.jdbc-url"));
        source.setUser(properties.get("sample.db.username"));
        source.setPassword(properties.get("sample.db.password"));
        String schema = "detail_pages_" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var admin = source.getConnection(); var sql = admin.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                sql.execute("create table " + schema + ".sample_customers (id bigint primary key, "
                        + "customer_no text, full_name text, segment text, email text, status text, "
                        + "created_at timestamptz default now(), updated_at timestamptz default now())");
                source.setCurrentSchema(schema);
                try (var repository = new PostgresCustomerRepository(source, false)) {
                    for (int size : new int[]{0, 1, 63, 64, 65, 128, 129}) {
                        sql.execute("truncate " + schema + ".sample_customers");
                        sql.execute("insert into " + schema + ".sample_customers "
                                + "(id,customer_no,full_name,segment,email,status) "
                                + "select n * 3, 'C-'||n, 'Name '||n, 'enterprise', 'a@b', 'active' "
                                + "from generate_series(1," + size + ") n");
                        var ids = new java.util.ArrayList<Long>();
                        int before = source.preparedQueries;
                        repository.forEachCustomerPage(64, page -> {
                            assertDoesNotThrow(() -> assertTrue(source.last.isClosed(),
                                    "Redis callbacks must not hold the JDBC connection"));
                            assertTrue(page.size() <= 64);
                            assertFalse(page.isEmpty());
                            for (var row : page) ids.add(row.id());
                        });
                        assertEquals(size, ids.size());
                        for (int row = 0; row < size; row++) assertEquals((row + 1L) * 3, ids.get(row));
                        assertEquals(Math.max(1, (size + 63) / 64), source.preparedQueries - before,
                                "A full last page must not cause an empty SELECT; size=" + size);
                        assertTrue(source.last.isClosed());
                    }
                    int before = source.preparedQueries;
                    var failure = new IllegalArgumentException("stop after the first page");
                    assertSame(failure, assertThrows(IllegalArgumentException.class,
                            () -> repository.forEachCustomerPage(64, page -> { throw failure; })));
                    assertEquals(1, source.preparedQueries - before, "Failed callbacks must not replay SQL");
                    assertTrue(source.last.isClosed());
                    var singleRows = new java.util.ArrayList<Long>();
                    repository.forEachCustomerPage(0, page -> {
                        assertEquals(1, page.size());
                        singleRows.add(page.getFirst().id());
                    });
                    assertEquals(129, singleRows.size());
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    @Test
    void metadataPreservesCountsAndBoundedOrderedKeysInOneQuery() {
        try (var repository = PostgresCustomerRepository.fromProperties(
                CacheProperties.load("rest-sample-cache-writer.properties"))) {
            var metadata = repository.projectionMetadata();
            assertEquals(repository.countCustomersByStatus(), metadata.counts());
            assertEquals(repository.findSegments(), metadata.segments());
            assertEquals(repository.findStatuses(), metadata.statuses());
            assertTrue(metadata.segments().size() <= 64);
            assertTrue(metadata.statuses().size() <= 32);
        }
    }

    @Test
    void metadataMatchesLegacyForEmptyAndOverLimitKeySets() throws Exception {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        var source = new org.postgresql.ds.PGSimpleDataSource();
        source.setURL(properties.get("sample.db.jdbc-url"));
        source.setUser(properties.get("sample.db.username"));
        source.setPassword(properties.get("sample.db.password"));
        String schema = "metadata_" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var admin = source.getConnection(); var sql = admin.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                sql.execute("create table " + schema + ".sample_customers (segment text, status text)");
                source.setCurrentSchema(schema);
                try (var repository = new PostgresCustomerRepository(source, false)) {
                    var empty = repository.projectionMetadata();
                    assertEquals(new com.reactor.sample.model.customer.CustomerCounts(0, 0, 0), empty.counts());
                    assertEquals(java.util.List.of(), empty.segments());
                    assertEquals(java.util.List.of(), empty.statuses());
                    sql.execute("insert into " + schema + ".sample_customers "
                            + "select 'segment-' || n, 'status-' || n from generate_series(1, 80) n");
                    sql.execute("insert into " + schema + ".sample_customers values "
                            + "(null, null), ('', ''), ('  ', '  '), ('Çağrı', 'active'), ('İpek', 'passive')");
                    var full = repository.projectionMetadata();
                    assertEquals(repository.countCustomersByStatus(), full.counts());
                    assertEquals(repository.findSegments(), full.segments());
                    assertEquals(repository.findStatuses(), full.statuses());
                    assertEquals(85, full.counts().total());
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    @Test
    void retentionCampaignFiltersOrdersClampsAndClosesOnCallbackFailure() throws Exception {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        var source = new TrackingSource();
        source.setURL(properties.get("sample.db.jdbc-url"));
        source.setUser(properties.get("sample.db.username"));
        source.setPassword(properties.get("sample.db.password"));
        String schema = "campaign_" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var admin = source.getConnection(); var sql = admin.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                String table = schema + ".sample_customers";
                sql.execute("create table " + table + " (id bigint primary key, customer_no text, "
                        + "full_name text, segment text, status text)");
                sql.execute("insert into " + table + " values (-1,null,null,null,'passive')");
                source.setCurrentSchema(schema);
                try (var repository = new PostgresCustomerRepository(source, false)) {
                    int start = source.preparedQueries;
                    repository.forEachRawRetentionCampaign(1, g -> fail("No active candidates"));
                    assertEquals(start + 1, source.preparedQueries);
                    assertTrue(source.last.isClosed());
                    sql.execute("insert into " + table + " select n,'C-'||n,'Name '||n,'pilot','active' "
                            + "from generate_series(1001,1,-1) n");
                    for (int requested : new int[]{0, 10, Integer.MAX_VALUE}) {
                        int before = source.preparedQueries;
                        var callbacks = new java.util.concurrent.atomic.AtomicInteger();
                        var rows = new java.util.concurrent.atomic.AtomicInteger();
                        repository.forEachRawRetentionCampaign(requested, group -> {
                            assertEquals(1, callbacks.incrementAndGet());
                            assertFalse(source.last.getAutoCommit());
                            assertEquals("retention", group.key());
                            group.forEachRow(row -> {
                                if (rows.get() == 0) assertEquals(5, row.getMetaData().getColumnCount());
                                assertEquals(rows.incrementAndGet(), row.getLong("id"));
                            });
                        });
                        assertEquals(1, callbacks.get());
                        assertEquals(Math.clamp(requested, 1, 1000), rows.get());
                        assertEquals(before + 1, source.preparedQueries);
                        assertTrue(source.last.isClosed());
                    }
                    int before = source.preparedQueries;
                    var failure = new IllegalArgumentException("stop during campaign encoding");
                    var calls = new java.util.concurrent.atomic.AtomicInteger();
                    var thrown = assertThrows(IllegalStateException.class, () ->
                            repository.forEachRawRetentionCampaign(10, group -> group.forEachRow(row -> {
                                calls.incrementAndGet();
                                throw failure;
                            })));
                    assertSame(failure, thrown.getCause());
                    assertEquals(1, calls.get());
                    assertEquals(before + 1, source.preparedQueries);
                    assertTrue(source.last.isClosed());
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    @Test
    void groupedCursorPreservesOrderedPayloadsAndPerGroupLimits() {
        try (var repository = PostgresCustomerRepository.fromProperties(
                CacheProperties.load("rest-sample-cache-writer.properties"))) {
            var writer = new CustomerJsonWriter();
            for (int limit : new int[]{1, 2, 1000}) {
                var expected = new LinkedHashMap<String, byte[]>();
                for (String segment : repository.findSegments())
                    expected.put(segment, writer.customerSummaries("segment", segment,
                            repository.findCustomersBySegment(segment, limit)));
                var actual = new LinkedHashMap<String, byte[]>();
                repository.forEachSegment(limit, (key, rows) ->
                        actual.put(key, writer.customerSummaries("segment", key, rows)));
                assertEquals(expected.keySet().stream().toList(), actual.keySet().stream().toList());
                expected.forEach((key, bytes) -> assertArrayEquals(bytes, actual.get(key), key));
                actual.clear();
                var segmentEncoder = writer.summaryEncoder("segment");
                repository.forEachRawSegment(limit, group -> actual.put(group.key(), segmentEncoder.apply(group)));
                assertEquals(expected.keySet().stream().toList(), actual.keySet().stream().toList());
                expected.forEach((key, bytes) -> assertArrayEquals(bytes, actual.get(key), key));
                expected.clear(); actual.clear();
                for (String status : repository.findStatuses())
                    expected.put(status, writer.customerSummaries("status", status,
                            repository.findCustomersByStatus(status, limit)));
                repository.forEachStatus(limit, (key, rows) ->
                        actual.put(key, writer.customerSummaries("status", key, rows)));
                assertEquals(expected.keySet().stream().toList(), actual.keySet().stream().toList());
                expected.forEach((key, bytes) -> assertArrayEquals(bytes, actual.get(key), key));
                actual.clear();
                var statusEncoder = writer.summaryEncoder("status");
                repository.forEachRawStatus(limit, group -> actual.put(group.key(), statusEncoder.apply(group)));
                assertEquals(expected.keySet().stream().toList(), actual.keySet().stream().toList());
                expected.forEach((key, bytes) -> assertArrayEquals(bytes, actual.get(key), key));
            }
        }
    }

    @Test
    void failedConsumerClosesItsCursorAndReturnsThePoolConnection() {
        try (var repository = PostgresCustomerRepository.fromProperties(
                CacheProperties.load("rest-sample-cache-writer.properties"))) {
            for (int i = 0; i < 4; i++)
                assertThrows(IllegalStateException.class, () -> repository.forEachSegment(1,
                        (key, rows) -> { throw new IllegalArgumentException("consumer failed"); }));
            var keys = new java.util.ArrayList<String>();
            repository.forEachSegment(1, (key, rows) -> keys.add(key));
            assertEquals(repository.findSegments(), keys);
            assertTrue(repository.countCustomersByStatus().total() > 0);
        }
    }

    @Test
    void rawSegmentProjectionUsesOnlyFiveColumnsInOneCursorQuery() throws Exception {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        var source = new TrackingSource();
        source.setURL(properties.get("sample.db.jdbc-url"));
        source.setUser(properties.get("sample.db.username"));
        source.setPassword(properties.get("sample.db.password"));
        String schema = "raw_columns_" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var admin = source.getConnection(); var sql = admin.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                // Missing detail-only columns makes accidental raw-query widening fail at the database.
                sql.execute("create table " + schema + ".sample_customers (id bigint primary key, "
                        + "customer_no text, full_name text, segment text, status text)");
                source.setCurrentSchema(schema);
                try (var repository = new PostgresCustomerRepository(source, false)) {
                    for (int size : new int[]{0, 64, 65}) {
                        sql.execute("truncate " + schema + ".sample_customers");
                        sql.execute("insert into " + schema + ".sample_customers "
                                + "select n, 'C-'||n, 'Name '||n, 'enterprise', 'active' "
                                + "from generate_series(1," + size + ") n");
                        var rows = new java.util.concurrent.atomic.AtomicInteger();
                        int before = source.preparedQueries;
                        repository.forEachRawSegment(1000, group -> {
                            assertEquals("enterprise", group.key());
                            group.forEachRow(row -> {
                                var metadata = row.getMetaData();
                                assertEquals(5, metadata.getColumnCount());
                                var columns = java.util.List.of("id", "customer_no", "full_name", "segment", "status");
                                for (int column = 0; column < columns.size(); column++)
                                    assertEquals(columns.get(column), metadata.getColumnLabel(column + 1));
                                assertEquals(rows.incrementAndGet(), row.getLong("id"));
                            });
                        });
                        assertEquals(size, rows.get());
                        assertEquals(1, source.preparedQueries - before);
                        assertTrue(source.last.isClosed());
                    }
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    @Test
    void rawSegmentDirectWriterMatchesNestedBytesAcrossResultSizes() throws Exception {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        var source = new TrackingSource();
        source.setURL(properties.get("sample.db.jdbc-url"));
        source.setUser(properties.get("sample.db.username"));
        source.setPassword(properties.get("sample.db.password"));
        String schema = "raw_group_" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var admin = source.getConnection(); var sql = admin.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                sql.execute("create table " + schema + ".sample_customers (id bigint primary key, "
                        + "customer_no text, full_name text, segment text, email text, status text, "
                        + "created_at timestamptz default now(), updated_at timestamptz default now())");
                source.setCurrentSchema(schema);
                var writer = new CustomerJsonWriter();
                var encoder = writer.segmentEncoder();
                var scratch = java.nio.ByteBuffer.allocateDirect(CustomerJsonWriter.MAX_SEGMENT_JSON_BYTES);
                try (var repository = new PostgresCustomerRepository(source, false)) {
                    for (int size : new int[]{0, 5, 64, 65, 130, 1000}) {
                        sql.execute("truncate " + schema + ".sample_customers");
                        sql.execute("insert into " + schema + ".sample_customers "
                                + "(id,customer_no,full_name,segment,email,status) "
                                + "select n, 'C-'||n, 'Name '||n, 'enterprise', 'a@b', 'active' "
                                + "from generate_series(1," + size + ") n");
                        var expected = new LinkedHashMap<String, byte[]>();
                        repository.forEachSegment(1000, (key, rows) ->
                                expected.put(key, writer.customerSummaries("segment", key, rows)));
                        var actual = new LinkedHashMap<String, byte[]>();
                        int before = source.preparedQueries;
                        repository.forEachRawSegment(1000, group -> {
                            assertFalse(source.last.getAutoCommit());
                            int length = encoder.write(group, scratch, 0);
                            byte[] bytes = new byte[length];
                            scratch.get(0, bytes);
                            actual.put(group.key(), bytes);
                        });
                        assertEquals(1, source.preparedQueries - before,
                                "The default segment read must execute one cursor query without a probe");
                        assertEquals(expected.keySet(), actual.keySet());
                        expected.forEach((key, bytes) -> assertArrayEquals(bytes, actual.get(key), "size=" + size));
                        assertTrue(source.last.isClosed());
                        if (size != 0) {
                            var calls = new java.util.concurrent.atomic.AtomicInteger();
                            int beforeFailure = source.preparedQueries;
                            assertThrows(IllegalStateException.class, () -> repository.forEachRawSegment(1000, group -> {
                                calls.incrementAndGet();
                                encoder.write(group, java.nio.ByteBuffer.allocateDirect(32), 0);
                            }));
                            assertEquals(1, calls.get(), "Failed direct encoding must not replay query callbacks");
                            assertEquals(1, source.preparedQueries - beforeFailure,
                                    "Failed producer must not restart the SQL query");
                            assertTrue(source.last.isClosed());
                        }
                    }
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "reactor.cache.redis.integration", matches = "true")
    void realPgProducerOverflowPoisonsP01WithoutReplayingCursor() throws Exception {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        var source = new TrackingSource();
        source.setURL(properties.get("sample.db.jdbc-url"));
        source.setUser(properties.get("sample.db.username"));
        source.setPassword(properties.get("sample.db.password"));
        String schema = "raw_failure_" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var admin = source.getConnection(); var sql = admin.createStatement();
             var cache = com.reactor.rust.cache.core.RustCaches.create(
                     com.reactor.rust.cache.config.RustCacheConfig.builder()
                             .host(System.getProperty("reactor.cache.redis.integration.host", "127.0.0.1"))
                             .port(Integer.getInteger("reactor.cache.redis.integration.port", 6379))
                             .snapshotBatchEnabled(true).build())) {
            assertTrue(cache.supportsOwnedSnapshotDirect());
            sql.execute("create schema " + schema);
            try {
                sql.execute("create table " + schema + ".sample_customers (id bigint primary key, "
                        + "customer_no text, full_name text, segment text, email text, status text, "
                        + "created_at timestamptz default now(), updated_at timestamptz default now())");
                source.setCurrentSchema(schema);
                var encoder = new CustomerJsonWriter().segmentEncoder();
                var scratch = java.nio.ByteBuffer.allocateDirect(512);
                try (var repository = new PostgresCustomerRepository(source, false)) {
                    for (int size : new int[]{5, 130}) {
                        sql.execute("truncate " + schema + ".sample_customers");
                        sql.execute("insert into " + schema + ".sample_customers "
                                + "(id,customer_no,full_name,segment,email,status) "
                                + "select n, 'C-'||n, repeat('x',2048), 'enterprise', 'a@b', 'active' "
                                + "from generate_series(1," + size + ") n");
                        String ns = "p11-pg-failure-" + java.util.UUID.randomUUID();
                        var writer = cache.versionedJsonWriter(ns);
                        var old = writer.refreshSnapshotWithLock(ns, 30000, 60000, snapshot -> snapshot.putMeta("{}"));
                        var producers = new java.util.concurrent.atomic.AtomicInteger();
                        int before = source.preparedQueries;
                        assertThrows(com.reactor.rust.cache.core.RedisCacheException.class,
                                () -> writer.refreshSnapshotWithLock(ns, 30000, 60000, snapshot -> {
                                    assertThrows(IllegalStateException.class,
                                            () -> repository.forEachRawSegment(1000, group ->
                                                    snapshot.putIndexDirect("segment", group.key(), group,
                                                            (value, out, offset) -> {
                                                                producers.incrementAndGet();
                                                                return encoder.write(value, out, offset);
                                                            }, scratch)));
                                    assertThrows(com.reactor.rust.cache.core.RedisCacheException.class,
                                            () -> snapshot.putMeta("{}"));
                                }));
                        assertEquals(1, producers.get(), "The single-pass producer must not be replayed");
                        assertEquals(1, source.preparedQueries - before,
                                "No SQL retry after a partially consumed producer");
                        assertTrue(source.last.isClosed());
                        assertEquals("1|" + old.version(), cache.getString(ns + ":current"));
                        assertEquals("{}", cache.getString(ns + ":v:" + old.version() + ":meta"));
                        assertNull(cache.getString("lock:" + ns));
                    }
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    @Test
    void defaultMappedSegmentUsesOneCursorWithoutPartialCallbacks() throws Exception {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        var source = new TrackingSource();
        source.setURL(properties.get("sample.db.jdbc-url"));
        source.setUser(properties.get("sample.db.username"));
        source.setPassword(properties.get("sample.db.password"));
        String schema = "group_probe_" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var admin = source.getConnection(); var sql = admin.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                sql.execute("create table " + schema + ".sample_customers (id bigint primary key, "
                        + "customer_no text, full_name text, segment text, email text, status text, "
                        + "created_at timestamptz default now(), updated_at timestamptz default now())");
                source.setCurrentSchema(schema);
                try (var repository = new PostgresCustomerRepository(source, false)) {
                    for (int size : new int[]{0, 5, 64, 65, 130}) {
                        sql.execute("truncate " + schema + ".sample_customers");
                        sql.execute("insert into " + schema + ".sample_customers "
                                + "(id,customer_no,full_name,segment,email,status) "
                                + "select n, 'C-'||n, 'Çağrı '||n, 'standard', 'a@b', 'active' "
                                + "from generate_series(1," + size + ") n");
                        var actual = new java.util.ArrayList<Long>();
                        var calls = new java.util.concurrent.atomic.AtomicInteger();
                        int before = source.preparedQueries;
                        repository.forEachSegment(1000, (key, rows) -> {
                            calls.incrementAndGet();
                            try {
                                assertFalse(source.last.getAutoCommit());
                            } catch (java.sql.SQLException failed) { throw new AssertionError(failed); }
                            rows.forEach(row -> actual.add(row.id()));
                        });
                        assertEquals(1, source.preparedQueries - before, "Default read must not probe first");
                        assertEquals(size == 0 ? 0 : 1, calls.get(), "Each group must be delivered once");
                        assertEquals(java.util.stream.LongStream.rangeClosed(1, size).boxed().toList(), actual);
                        assertTrue(source.last.isClosed(), "Connection leaked after grouped read");
                        if (size > 0) {
                            int beforeFailure = source.preparedQueries;
                            assertThrows(IllegalStateException.class, () -> repository.forEachSegment(1000,
                                    (key, rows) -> { throw new IllegalArgumentException("callback failed"); }));
                            assertEquals(1, source.preparedQueries - beforeFailure, "Failed callback must not retry SQL");
                            assertTrue(source.last.isClosed(), "Callback failure leaked a connection");
                        }
                    }
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    @Test
    void defaultStatusUsesOneBoundedCursorWithoutProbeOrCallbackReplay() throws Exception {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        var source = new TrackingSource();
        source.setURL(properties.get("sample.db.jdbc-url"));
        source.setUser(properties.get("sample.db.username"));
        source.setPassword(properties.get("sample.db.password"));
        String schema = "status_cursor_" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var admin = source.getConnection(); var sql = admin.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                sql.execute("create table " + schema + ".sample_customers (id bigint primary key, "
                        + "customer_no text, full_name text, segment text, email text, status text, "
                        + "created_at timestamptz default now(), updated_at timestamptz default now())");
                source.setCurrentSchema(schema);
                try (var repository = new PostgresCustomerRepository(source, false)) {
                    for (int size : new int[]{0, 5, 64, 65, 128, 256}) {
                        sql.execute("truncate " + schema + ".sample_customers");
                        sql.execute("insert into " + schema + ".sample_customers "
                                + "(id,customer_no,full_name,segment,email,status) "
                                + "select n, 'C-'||n, 'Customer '||n, 'standard', 'a@b', 'active' "
                                + "from generate_series(1," + size + ") n");
                        var ids = new java.util.ArrayList<Long>();
                        int before = source.preparedQueries;
                        repository.forEachStatus(128, (key, rows) -> {
                            assertEquals("active", key);
                            rows.forEach(row -> ids.add(row.id()));
                        });
                        assertEquals(1, source.preparedQueries - before, "Status must not probe and requery");
                        assertEquals(java.util.stream.LongStream.rangeClosed(1, Math.min(size, 128))
                                .boxed().toList(), ids);
                        assertTrue(source.last.isClosed());
                    }
                    int before = source.preparedQueries;
                    assertThrows(IllegalStateException.class, () -> repository.forEachStatus(128,
                            (key, rows) -> { throw new IllegalArgumentException("callback"); }));
                    assertEquals(1, source.preparedQueries - before);
                    assertTrue(source.last.isClosed());
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    @Test
    void streamingEntryPointMatchesDefaultCursorAndClosesOnFailure() throws Exception {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        var source = new TrackingSource();
        source.setURL(properties.get("sample.db.jdbc-url"));
        source.setUser(properties.get("sample.db.username"));
        source.setPassword(properties.get("sample.db.password"));
        String schema = "raw_cursor_" + java.util.UUID.randomUUID().toString().replace("-", "");
        try (var admin = source.getConnection(); var sql = admin.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                sql.execute("create table " + schema + ".sample_customers (id bigint primary key, "
                        + "customer_no text, full_name text, segment text, status text)");
                source.setCurrentSchema(schema);
                var encoder = new CustomerJsonWriter().segmentEncoder();
                var scratch = java.nio.ByteBuffer.allocateDirect(CustomerJsonWriter.MAX_SEGMENT_JSON_BYTES);
                try (var repository = new PostgresCustomerRepository(source, false)) {
                    for (int size : new int[]{0, 5, 64, 65, 128, 1000}) {
                        sql.execute("truncate " + schema + ".sample_customers");
                        sql.execute("insert into " + schema + ".sample_customers "
                                + "select n, 'C-'||n, 'Çağrı '||n, 'enterprise', 'active' "
                                + "from generate_series(1," + size + ") n");
                        for (int limit : new int[]{1, 1000}) {
                            var expected = new LinkedHashMap<String, byte[]>();
                            repository.forEachRawSegment(limit, group -> {
                                int length = encoder.write(group, scratch, 0);
                                byte[] bytes = new byte[length];
                                scratch.get(0, bytes);
                                expected.put(group.key(), bytes);
                            });
                            var actual = new LinkedHashMap<String, byte[]>();
                            int before = source.preparedQueries;
                            repository.forEachRawSegmentStreaming(limit, group -> {
                                assertFalse(source.last.getAutoCommit());
                                int length = encoder.write(group, scratch, 0);
                                byte[] bytes = new byte[length];
                                scratch.get(0, bytes);
                                assertNull(actual.put(group.key(), bytes), "Callback must not be replayed");
                            });
                            assertEquals(1, source.preparedQueries - before, "Cursor must skip the probe");
                            assertEquals(expected.keySet(), actual.keySet());
                            expected.forEach((key, bytes) -> assertArrayEquals(bytes, actual.get(key),
                                    "size=" + size + ", limit=" + limit));
                            assertTrue(source.last.isClosed());
                        }
                        if (size > 0) {
                            var calls = new java.util.concurrent.atomic.AtomicInteger();
                            int before = source.preparedQueries;
                            assertThrows(IllegalStateException.class, () ->
                                    repository.forEachRawSegmentStreaming(1000, group -> {
                                        calls.incrementAndGet();
                                        group.forEachRow(row -> { throw new IllegalArgumentException("encode failed"); });
                                    }));
                            assertEquals(1, calls.get());
                            assertEquals(1, source.preparedQueries - before);
                            assertTrue(source.last.isClosed());
                        }
                    }
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    private static final class TrackingSource extends org.postgresql.ds.PGSimpleDataSource {
        java.sql.Connection last;
        int preparedQueries;
        @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
            last = super.getConnection();
            var connection = last;
            return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                    java.sql.Connection.class.getClassLoader(), new Class<?>[]{java.sql.Connection.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement")) preparedQueries++;
                        try {
                            return method.invoke(connection, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }
    }
}
