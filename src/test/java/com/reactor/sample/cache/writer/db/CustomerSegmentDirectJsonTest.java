package com.reactor.sample.cache.writer.db;

import com.reactor.rust.cache.config.RustCacheConfig;
import com.reactor.rust.cache.core.RedisCacheException;
import com.reactor.rust.cache.core.RustCaches;
import com.reactor.rust.json.DirectJsonWriter;
import com.reactor.rust.cache.jdbc.JdbcRepository.ScopedGroup;
import com.reactor.sample.cache.writer.json.CustomerJsonWriter;
import com.reactor.sample.model.customer.SampleCustomer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CustomerSegmentDirectJsonTest {
    private final CustomerJsonWriter json = new CustomerJsonWriter();

    @Test
    void nestedPayloadMatchesLegacyBytesIncludingNullUtf8ControlsAndLongArithmetic() {
        var encoder = json.segmentEncoder();
        var control = new StringBuilder();
        for (char c = 0; c < 32; c++) control.append(c);
        for (String segment : new String[]{"pilot", "EnTerPrIsE", "standard", null,
                "\u0130\u0131\u00c7\u00e7\u011e\u011f\u00d6\u00f6\u00dc\u00fc", "\ud800x\udc00"}) {
            var customers = List.of(
                    customer(Long.MIN_VALUE, null, null, segment, null),
                    customer(Long.MAX_VALUE, "\"\\\n\t", control.toString(), segment, "passive"),
                    customer(-42, "\ud83d\ude80", "\ud800x\udc00", segment, "active"));
            byte[] expected = json.customerSummaries("segment", segment, customers);
            var jdbc = new Rows(customers);
            var out = ByteBuffer.allocateDirect(expected.length + 32).order(ByteOrder.LITTLE_ENDIAN);
            out.put(0, (byte) 77).put(expected.length + 17, (byte) 88);
            out.position(7).limit(expected.length + 13);
            jdbc.repository().forEachRawSegment(1000, group -> {
                int length = encoder.write(group, out, 13);
                assertEquals(expected.length, length);
                assertArrayEquals(expected, bytes(out, 13, length));
                assertEquals(7, out.position());
                assertEquals(expected.length + 13, out.limit());
                assertEquals(ByteOrder.LITTLE_ENDIAN, out.order());
                assertEquals(77, out.get(0));
            });
            out.limit(out.capacity());
            assertEquals(88, out.get(expected.length + 17));
            assertEquals(3, jdbc.idReads);
            assertEquals(3, jdbc.segmentReads, "Only the group boundary reader may fetch segment");
            jdbc.assertClosed();
        }
    }

    @Test
    void scopedGroupKeyChangesBetweenGroupsWithoutRereadingSegmentInTheEncoder() {
        var customers = List.of(customer(-42, "C-1", "N-1", "enterprise", "active"),
                customer(0, "C-2", "N-2", "enterprise", "passive"),
                customer(Long.MAX_VALUE, "C-3", "N-3", "pilot", "active"));
        var jdbc = new Rows(customers);
        var encoder = json.segmentEncoder();
        var keys = new ArrayList<String>();
        jdbc.repository().forEachRawSegment(1000, group -> {
            String key = group.key();
            keys.add(key);
            byte[] expected = json.customerSummaries("segment", key,
                    customers.stream().filter(row -> key.equals(row.segment())).toList());
            var out = ByteBuffer.allocateDirect(expected.length);
            int length = encoder.write(group, out, 0);
            assertArrayEquals(expected, bytes(out, 0, length));
        });
        assertEquals(List.of("enterprise", "pilot"), keys);
        assertEquals(customers.size(), jdbc.segmentReads);
        assertEquals(customers.size(), jdbc.idReads);
        jdbc.assertClosed();
    }

    @Test
    void sizeBackpatchIsByteExactAtEveryDecimalBoundaryWithExactCapacity() {
        var encoder = json.segmentEncoder();
        for (boolean sliced : new boolean[]{false, true}) {
            for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
                for (int offset : new int[]{0, 1, 13}) {
                    for (int count : new int[]{1, 9, 10, 99, 100, 999, 1000}) {
                        var customers = new ArrayList<SampleCustomer>();
                        for (int i = 0; i < count; i++)
                            customers.add(customer(i, "C", "\u0130zmir\ud83d\ude80" + "n".repeat(i % 8), "pilot", "active"));
                        byte[] expected = json.customerSummaries("segment", "pilot", customers);
                        int capacity = offset + expected.length + 8;
                        var backing = ByteBuffer.allocateDirect(capacity + (sliced ? 6 : 0));
                        var out = (sliced ? backing.slice(3, capacity) : backing).order(order);
                        for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) 77);
                        out.position(offset).limit(offset + expected.length).mark();
                        var jdbc = new Rows(customers);
                        jdbc.repository().forEachRawSegment(1000, group -> {
                            int length = encoder.write(group, out, offset);
                            assertEquals(expected.length, length);
                            assertArrayEquals(expected, bytes(out, offset, length));
                            assertEquals(offset, out.position());
                            out.reset();
                            assertEquals(offset, out.position(), "Absolute backpatch must preserve the mark");
                            assertEquals(offset + expected.length, out.limit());
                            assertEquals(order, out.order());
                        });
                        out.limit(out.capacity());
                        for (int i = 0; i < offset; i++) assertEquals(77, out.get(i));
                        for (int i = offset + expected.length; i < out.capacity(); i++) assertEquals(77, out.get(i));
                        assertEquals(count, jdbc.idReads);
                        assertEquals(1, jdbc.queries, "A single-pass cursor must not be replayed for the size prefix");
                        jdbc.assertClosed();
                    }
                }
            }
        }
    }

    @Test
    void sizeBackpatchPreservesEveryWordTailAndTheSurroundingBytes() {
        var encoder = json.segmentEncoder();
        for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            for (int tail = 0; tail < Long.BYTES; tail++) {
                var customers = new ArrayList<SampleCustomer>();
                for (int i = 0; i < 10; i++)
                    customers.add(customer(i, "C", i == 0 ? "n".repeat(tail) : "N", "pilot", "active"));
                byte[] expected = json.customerSummaries("segment", "pilot", customers);
                var out = ByteBuffer.allocateDirect(expected.length + 2).order(order);
                out.put(0, (byte) 77).put(expected.length + 1, (byte) 88);
                out.position(1).limit(expected.length + 1).mark();
                var jdbc = new Rows(customers);
                jdbc.repository().forEachRawSegment(10, group -> {
                    int length = encoder.write(group, out, 1);
                    assertEquals(expected.length, length);
                    assertArrayEquals(expected, bytes(out, 1, length));
                    out.reset();
                    assertEquals(1, out.position());
                    assertEquals(order, out.order());
                });
                out.limit(out.capacity());
                assertEquals(77, out.get(0));
                assertEquals(88, out.get(expected.length + 1));
                assertEquals(10, jdbc.idReads);
                assertEquals(1, jdbc.queries);
                jdbc.assertClosed();
            }
        }
    }

    @Test
    void everyTruncatedOutputPreservesBoundsAndNeverReplaysTheGroup() {
        var customers = List.of(customer(1, "C", "N", "pilot", "active"));
        byte[] expected = json.customerSummaries("segment", "pilot", customers);
        var encoder = json.segmentEncoder();
        for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            for (int capacity = 1; capacity < expected.length; capacity++) {
                var out = ByteBuffer.allocateDirect(expected.length + 2).order(order);
                out.put(0, (byte) 77).put(capacity + 1, (byte) 88);
                out.position(1).limit(capacity + 1).mark();
                var jdbc = new Rows(customers);
                assertThrows(IllegalStateException.class, () -> jdbc.repository().forEachRawSegment(1,
                        group -> encoder.write(group, out, 1)));
                out.reset();
                assertEquals(1, out.position());
                assertEquals(order, out.order());
                assertEquals(1, jdbc.queries, "A truncated output must not replay the one-pass query");
                jdbc.assertClosed();
                out.limit(out.capacity());
                assertEquals(77, out.get(0));
                assertEquals(88, out.get(capacity + 1));
            }
        }
    }

    @Test
    void outputOverflowStopsBeforeNextGroupAndNeverRetriesTheCursor() {
        var encoder = json.segmentEncoder();
        var jdbc = new Rows(List.of(customer(1, "C", "x".repeat(500), "pilot", "active"),
                customer(2, "C", "N", "standard", "active")));
        var calls = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> jdbc.repository().forEachRawSegment(1000, group -> {
            calls.incrementAndGet();
            encoder.write(group, ByteBuffer.allocateDirect(128), 0);
        }));
        assertEquals(1, calls.get());
        assertEquals(1, jdbc.idReads);
        assertEquals(1, jdbc.queries);
        jdbc.assertClosed();
        // The encoder itself is reusable, but only with a fresh query/group, never the failed cursor.
        var fresh = new Rows(List.of(customer(3, "C", "N", "pilot", "active")));
        fresh.repository().forEachRawSegment(1, group ->
                assertTrue(encoder.write(group, ByteBuffer.allocateDirect(512), 0) > 0));
        fresh.assertClosed();
    }

    @Test
    void sizeGrowthOverflowAlsoFailsWithoutQueryOrProducerReplay() {
        var customers = new ArrayList<SampleCustomer>();
        for (int i = 0; i < 10; i++) customers.add(customer(i, "C", "N", "pilot", "active"));
        byte[] expected = json.customerSummaries("segment", "pilot", customers);
        var jdbc = new Rows(customers);
        var calls = new AtomicInteger();
        var encoder = json.segmentEncoder();
        assertThrows(IllegalStateException.class, () -> jdbc.repository().forEachRawSegment(10, group -> {
            calls.incrementAndGet();
            encoder.write(group, ByteBuffer.allocateDirect(expected.length - 1), 0);
        }));
        assertEquals(1, calls.get());
        assertEquals(10, jdbc.idReads);
        assertEquals(1, jdbc.queries);
        jdbc.assertClosed();
    }

    @Test
    void rowConversionFailureAndCancellationCloseTheCursorWithoutLaterRows() {
        for (boolean cancel : new boolean[]{false, true}) {
            var jdbc = new Rows(List.of(customer(1, "C", "N", "pilot", "active"),
                    customer(2, "C", "N", "pilot", "active")));
            jdbc.failName = !cancel;
            jdbc.cancelName = cancel;
            var encoder = json.segmentEncoder();
            try {
                assertThrows(IllegalStateException.class, () -> jdbc.repository().forEachRawSegment(2,
                        group -> encoder.write(group, ByteBuffer.allocateDirect(1024), 0)));
                assertEquals(1, jdbc.idReads);
                assertEquals(cancel, Thread.currentThread().isInterrupted());
                assertEquals(1, jdbc.queries);
                jdbc.assertClosed();
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void rawAdapterNarrowsOnlyProjectionAndKeepsLimitClampingAndRowBounds() {
        var typed = new Rows(List.of());
        typed.repository().forEachSegment(5000, (key, rows) -> fail("empty"));
        var raw = new Rows(List.of());
        raw.repository().forEachRawSegment(5000, group -> fail("empty"));
        String rawSql = raw.sql.getFirst();
        assertFalse(rawSql.contains("email"));
        assertFalse(rawSql.contains("created_at"));
        assertFalse(rawSql.contains("updated_at"));
        assertEquals(typed.sql.getFirst(), rawSql
                .replace("select c.id, c.customer_no, c.full_name, c.segment, c.status",
                        "select c.id, c.customer_no, c.full_name, c.segment, c.email, c.status, c.created_at, c.updated_at")
                .replace("select id, customer_no, full_name, segment, status from sample_customers where segment",
                        "select * from sample_customers where segment"),
                "Group selection, filters, ordering, bounds and overflow probe must remain unchanged");
        assertEquals(List.of(1000), raw.limits);
        var bounded = new Rows(List.of(customer(1, "C", "N", "pilot", "active"),
                customer(2, "C", "N", "pilot", "active")));
        var encoder = json.segmentEncoder();
        assertThrows(IllegalStateException.class, () -> bounded.repository().forEachRawSegment(-1,
                group -> encoder.write(group, ByteBuffer.allocateDirect(1024), 0)));
        assertEquals(List.of(1), bounded.limits);
        assertEquals(1, bounded.idReads);
        bounded.assertClosed();
    }

    @Test
    @EnabledIfSystemProperty(named = "reactor.cache.redis.integration", matches = "true")
    void p01PublishesExactNestedBytesAndCopiesBeforeScratchReuse() {
        var customers = List.of(customer(42, "C-42", "\u0130zmir \"pilot\"", "pilot", "active"));
        var jdbc = new Rows(customers);
        try (var cache = RustCaches.create(RustCacheConfig.builder()
                .host(System.getProperty("reactor.cache.redis.integration.host", "127.0.0.1"))
                .port(Integer.getInteger("reactor.cache.redis.integration.port", 6379))
                .snapshotBatchEnabled(true).build())) {
            assertTrue(cache.supportsOwnedSnapshotDirect());
            String ns = "segment-direct-" + UUID.randomUUID();
            var scratch = ByteBuffer.allocateDirect(4096).position(7).limit(4000);
            var encoder = json.segmentEncoder();
            var result = cache.versionedJsonWriter(ns).refreshSnapshotWithLock(ns, 30000, 60000, snapshot -> {
                jdbc.repository().forEachRawSegment(1000, group ->
                        snapshot.putIndexDirect("segment", group.key(), group, encoder, scratch));
                assertEquals(7, scratch.position());
                assertEquals(4000, scratch.limit());
                for (int i = 7; i < scratch.limit(); i++) scratch.put(i, (byte) 'x');
            });
            assertTrue(result.published());
            assertArrayEquals(json.customerSummaries("segment", "pilot", customers),
                    cache.getBytes(ns + ":v:" + result.version() + ":idx:segment:pilot"));
            assertEquals("1|" + result.version(), cache.getString(ns + ":current"));
            assertNull(cache.getString("lock:" + ns));
            jdbc.assertClosed();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "reactor.cache.redis.integration", matches = "true")
    void p01CaughtOverflowPoisonsSnapshotKeepsOldPointerAndDoesNotReplayQuery() {
        var jdbc = new Rows(List.of(customer(1, "C", "x".repeat(500), "pilot", "active"),
                customer(2, "C", "N", "standard", "active")));
        try (var cache = RustCaches.create(RustCacheConfig.builder()
                .host(System.getProperty("reactor.cache.redis.integration.host", "127.0.0.1"))
                .port(Integer.getInteger("reactor.cache.redis.integration.port", 6379))
                .snapshotBatchEnabled(true).build())) {
            assertTrue(cache.supportsOwnedSnapshotDirect());
            String ns = "segment-overflow-" + UUID.randomUUID();
            var writer = cache.versionedJsonWriter(ns);
            var old = writer.refreshSnapshotWithLock(ns, 30000, 60000, snapshot -> snapshot.putMeta("{}"));
            var calls = new AtomicInteger();
            var encoder = json.segmentEncoder();
            DirectJsonWriter<ScopedGroup<String>> counted = (group, out, offset) -> {
                calls.incrementAndGet();
                return encoder.write(group, out, offset);
            };
            assertThrows(RedisCacheException.class, () -> writer.refreshSnapshotWithLock(ns, 30000, 60000, snapshot -> {
                assertThrows(IllegalStateException.class, () -> jdbc.repository().forEachRawSegment(1000, group ->
                        snapshot.putIndexDirect("segment", group.key(), group, counted, ByteBuffer.allocateDirect(128))));
                assertThrows(RedisCacheException.class, () -> snapshot.putMeta("{}"));
            }));
            assertEquals(1, calls.get());
            assertEquals(1, jdbc.idReads);
            assertEquals(1, jdbc.queries);
            assertEquals("1|" + old.version(), cache.getString(ns + ":current"));
            assertNull(cache.getString("lock:" + ns));
            jdbc.assertClosed();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "reactor.cache.redis.integration", matches = "true")
    void p01CallbackReturnInterruptRejectsPublicationPreservesFlagAndReleasesLease() {
        var jdbc = new Rows(List.of(customer(1, "C", "N", "pilot", "active")));
        try (var cache = RustCaches.create(RustCacheConfig.builder()
                .host(System.getProperty("reactor.cache.redis.integration.host", "127.0.0.1"))
                .port(Integer.getInteger("reactor.cache.redis.integration.port", 6379))
                .snapshotBatchEnabled(true).build())) {
            assertTrue(cache.supportsOwnedSnapshotDirect());
            String ns = "segment-interrupt-" + UUID.randomUUID();
            var writer = cache.versionedJsonWriter(ns);
            var old = writer.refreshSnapshotWithLock(ns, 30000, 60000, snapshot -> snapshot.putMeta("{}"));
            var encoder = json.segmentEncoder();
            var scratch = ByteBuffer.allocateDirect(1024);
            var callbacks = new AtomicInteger();
            var producers = new AtomicInteger();
            var abortedVersion = new AtomicReference<String>();
            try {
                assertFalse(Thread.currentThread().isInterrupted());
                var failure = assertThrows(RedisCacheException.class,
                        () -> writer.refreshSnapshotWithLock(ns, 30000, 60000, snapshot -> {
                            callbacks.incrementAndGet();
                            abortedVersion.set(snapshot.version());
                            jdbc.repository().forEachRawSegment(1, group -> snapshot.putIndexDirect(
                                    "segment", group.key(), group, (value, out, offset) -> {
                                        producers.incrementAndGet();
                                        return encoder.write(value, out, offset);
                                    }, scratch));
                            // Return normally: only the writer's post-callback guard rejects publication.
                            Thread.currentThread().interrupt();
                        }));
                assertInstanceOf(InterruptedException.class, failure.getCause());
                assertTrue(Thread.currentThread().isInterrupted(), "Writer must not clear the caller's flag");
            } finally {
                Thread.interrupted();
            }
            assertEquals(1, callbacks.get());
            assertEquals(1, producers.get());
            assertEquals(1, jdbc.queries);
            assertEquals(1, jdbc.idReads);
            jdbc.assertClosed();
            assertEquals("1|" + old.version(), cache.getString(ns + ":current"));
            assertEquals("{}", cache.getString(ns + ":v:" + old.version() + ":meta"));
            assertNotNull(abortedVersion.get());
            assertNull(cache.getString(ns + ":v:" + abortedVersion.get() + ":idx:segment:pilot"));
            assertNull(cache.getString("lock:" + ns));
            assertTrue(writer.refreshSnapshotWithLock(ns, 30000, 60000,
                    snapshot -> snapshot.putMeta("{\"recovered\":true}")).published());
            assertNull(cache.getString("lock:" + ns));
        }
    }

    @Test
    void campaignCursorMatchesTypedBytesInOnePassAndExpiresAfterCallback() {
        for (int count : new int[]{1, 9, 10, 99, 100, 999, 1000}) {
            var customers = new ArrayList<SampleCustomer>();
            for (int i = 0; i < count; i++) customers.add(customer(
                    i == 0 ? Long.MIN_VALUE : i == count - 1 ? Long.MAX_VALUE : i,
                    i % 2 == 0 ? null : "\"\\\t\n", "\u0130\ud83d\ude80\ud800x\udc00",
                    i % 2 == 0 ? null : "EnTerPrIsE", "active"));
            var jdbc = new Rows(customers);
            var escaped = new AtomicReference<ScopedGroup<String>>();
            byte[][] body = new byte[1][];
            jdbc.repository().forEachRawRetentionCampaign(1000, group -> {
                assertEquals("retention", group.key());
                assertNull(escaped.getAndSet(group));
                body[0] = json.encodeCampaignGroup(group);
            });
            assertArrayEquals(json.campaignCandidates("retention", customers), body[0], "count=" + count);
            assertEquals(count, jdbc.idReads);
            assertEquals(1, jdbc.queries);
            jdbc.assertClosed();
            assertThrows(IllegalStateException.class, () -> json.encodeCampaignGroup(escaped.get()));
        }
    }

    @Test
    void campaignEncodingFailureOrCancellationClosesWithoutReturningPartialBytes() {
        for (String failure : List.of("column", "interrupt", "overflow")) {
            String name = failure.equals("overflow") ? "x".repeat(1_048_576) : "name";
            var jdbc = new Rows(List.of(customer(42, "C", name, "pilot", "active")));
            jdbc.failName = failure.equals("column");
            jdbc.cancelName = failure.equals("interrupt");
            byte[][] body = new byte[1][];
            try {
                assertThrows(IllegalStateException.class, () -> jdbc.repository()
                        .forEachRawRetentionCampaign(1, group -> body[0] = json.encodeCampaignGroup(group)));
                assertEquals(jdbc.cancelName, Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertNull(body[0]);
            assertEquals(1, jdbc.idReads);
            assertEquals(1, jdbc.queries);
            jdbc.assertClosed();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "reactor.cache.redis.integration", matches = "true")
    void campaignPublishesEmptyPayloadButNeverPublishesAfterJdbcCloseFailure() {
        var values = com.reactor.rust.cache.config.CacheProperties.load("rest-sample-cache-writer.properties")
                .asProperties();
        String ns = "p11-campaign-" + UUID.randomUUID();
        values.setProperty("sample.writer.namespace", ns);
        values.setProperty("sample.writer.projections", "campaign");
        values.setProperty("reactor.cache.redis.snapshot-batch-enabled", "true");
        var rows = new ArrayList<SampleCustomer>();
        var jdbc = new Rows(rows);
        try (var cache = RustCaches.create(RustCacheConfig.builder()
                .host(System.getProperty("reactor.cache.redis.integration.host", "127.0.0.1"))
                .port(Integer.getInteger("reactor.cache.redis.integration.port", 6379))
                .snapshotBatchEnabled(true).build());
             var repository = jdbc.repository()) {
            var materializer = new com.reactor.sample.cache.writer.cache.CustomerCacheMaterializer(
                    repository, cache, com.reactor.rust.cache.config.CacheProperties.from(values));
            String lock = ns + ".lock";
            var first = materializer.refresh("campaign", lock, 30000);
            assertTrue(first.published());
            var reader = cache.versionedJsonReader(ns + ".campaign");
            byte[] empty = ("{\"campaignCode\":\"retention\",\"selection\":{\"source\":\"postgresql-snapshot\","
                    + "\"rule\":\"active customers with fresh precomputed profile\",\"candidateCount\":0},"
                    + "\"candidates\":[]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertArrayEquals(json.campaignCandidates("retention", List.of()), empty);
            assertArrayEquals(empty, reader.getIndex("campaign", "retention").bytes());
            String pointer = ns + ".campaign:current";
            String previous = cache.getString(pointer);
            assertNotNull(previous);
            rows.add(customer(1, "C", "Name", "pilot", "active"));
            jdbc.failClose = true;
            assertThrows(RuntimeException.class, () -> materializer.refresh("campaign", lock, 30000));
            assertEquals(previous, cache.getString(pointer));
            assertArrayEquals(empty, reader.getIndex("campaign", "retention").bytes());
            assertNull(cache.getString("lock:" + lock));
            assertEquals(1, jdbc.idReads, "The nonempty cursor completed before close failed");
            assertEquals(2, jdbc.queries);
            assertEquals(2, jdbc.closedResults);
            assertEquals(2, jdbc.closedStatements);
            assertEquals(2, jdbc.closedConnections);
        }
    }

    @Test
    void heapSummaryCursorKeepsWireBytesWithoutDtoOrTimestampReads() {
        for (String index : List.of("segment", "status")) {
            var encoder = json.summaryEncoder(index);
            for (int count : new int[]{1, 9, 10, 99, 100, 999, 1000}) {
                var customers = new ArrayList<SampleCustomer>();
                for (int i = 0; i < count; i++) customers.add(customer(i == 0 ? Long.MIN_VALUE : i,
                        i % 3 == 0 ? null : "C-\"\\" + i,
                        i % 2 == 0 ? "Çağrı 🚀\n\ud800" : null,
                        index.equals("segment") ? "pilot" : i % 2 == 0 ? "enterprise" : "standard",
                        "active"));
                var jdbc = new Rows(customers);
                String key = index.equals("segment") ? "pilot" : "active";
                byte[] expected = json.customerSummaries(index, key, customers);
                var bodies = new ArrayList<byte[]>();
                if (index.equals("segment"))
                    jdbc.repository().forEachRawSegment(1000, group -> bodies.add(encoder.apply(group)));
                else jdbc.repository().forEachRawStatus(1000, group -> bodies.add(encoder.apply(group)));
                assertEquals(1, bodies.size());
                assertArrayEquals(expected, bodies.getFirst(), index + ":" + count);
                assertEquals(count, jdbc.idReads, "Each row must be consumed exactly once");
                assertEquals(1, jdbc.queries);
                jdbc.assertClosed();
            }
        }
        assertThrows(IllegalArgumentException.class, () -> json.summaryEncoder("unknown"));
    }

    @Test
    void heapSummaryEncoderKeepsLargeAndSmallPublishedGroupsIndependent() {
        var encoder = json.summaryEncoder("segment");
        var published = new ArrayList<byte[]>();
        var expected = new ArrayList<byte[]>();
        for (int nameLength : new int[]{40, 40, 1024, 40, 1}) {
            var customers = new ArrayList<SampleCustomer>();
            for (int i = 0; i < 128; i++) customers.add(customer(i, "C-" + i,
                    "\u0130\ud83d\ude80\"\\" + "x".repeat(nameLength), "pilot", "active"));
            byte[] bytes = json.customerSummaries("segment", "pilot", customers);
            assertTrue(bytes.length > 4096);
            if (nameLength == 40) assertTrue(bytes.length <= 32 * 1024);
            if (nameLength == 1024) assertTrue(bytes.length > 32 * 1024);
            var jdbc = new Rows(customers);
            jdbc.repository().forEachRawSegment(128, group -> published.add(encoder.apply(group)));
            expected.add(bytes);
            assertEquals(128, jdbc.idReads);
            assertEquals(1, jdbc.queries);
            jdbc.assertClosed();
        }
        assertEquals(expected.size(), published.size());
        for (int i = 0; i < expected.size(); i++) {
            assertArrayEquals(expected.get(i), published.get(i), "group=" + i);
            if (i != 0) assertNotSame(published.get(i - 1), published.get(i));
        }
    }

    @Test
    void heapSummaryEncoderCanRecoverAfterTheJsonLimitRejectsAnOversizedGroup() {
        var encoder = json.summaryEncoder("segment");
        var oversized = new Rows(List.of(customer(1, "C-1", "x".repeat(1024 * 1024),
                "pilot", "active")));
        assertThrows(IllegalStateException.class, () ->
                oversized.repository().forEachRawSegment(128, encoder::apply));
        oversized.assertClosed();
        var values = List.of(customer(2, "C-2", "Recovered", "pilot", "active"));
        var recovered = new Rows(values);
        recovered.repository().forEachRawSegment(128, group ->
                assertArrayEquals(json.customerSummaries("segment", "pilot", values), encoder.apply(group)));
        recovered.assertClosed();
    }

    @Test
    void heapSummaryFailureOrCancellationClosesCursorAndEncoderCanBeReused() {
        var encoder = json.summaryEncoder("status");
        for (boolean cancel : new boolean[]{false, true}) {
            var jdbc = new Rows(List.of(customer(1, "C", "Name", "pilot", "active")));
            jdbc.failName = !cancel;
            jdbc.cancelName = cancel;
            try {
                assertThrows(IllegalStateException.class, () ->
                        jdbc.repository().forEachRawStatus(1000, encoder::apply));
                assertEquals(cancel, Thread.currentThread().isInterrupted());
            } finally { Thread.interrupted(); }
            assertEquals(1, jdbc.queries);
            jdbc.assertClosed();
        }
        var values = List.of(customer(2, "C-2", "Recovered", "enterprise", "active"));
        var jdbc = new Rows(values);
        jdbc.repository().forEachRawStatus(1000, group ->
                assertArrayEquals(json.customerSummaries("status", "active", values), encoder.apply(group)));
        jdbc.assertClosed();
    }

    private static SampleCustomer customer(long id, String no, String name, String segment, String status) {
        return new SampleCustomer(id, no, name, segment, "unused", status, Instant.EPOCH, Instant.EPOCH);
    }

    private static byte[] bytes(ByteBuffer out, int offset, int length) {
        byte[] bytes = new byte[length];
        out.get(offset, bytes);
        return bytes;
    }

    private static final class Rows {
        final List<SampleCustomer> rows;
        final List<String> sql = new ArrayList<>();
        final List<Integer> limits = new ArrayList<>();
        int queries;
        int idReads;
        int segmentReads;
        int closedConnections;
        int closedStatements;
        int closedResults;
        boolean failName;
        boolean cancelName;
        boolean failClose;

        Rows(List<SampleCustomer> rows) { this.rows = rows; }

        PostgresCustomerRepository repository() {
            DataSource source = proxy(DataSource.class, (p, method, args) -> {
                if (!method.getName().equals("getConnection")) throw new AssertionError(method);
                return proxy(Connection.class, (c, called, values) -> switch (called.getName()) {
                    case "getAutoCommit" -> true;
                    case "prepareStatement" -> { sql.add((String) values[0]); yield statement(); }
                    case "setAutoCommit", "rollback" -> null;
                    case "close" -> {
                        closedConnections++;
                        if (failClose) throw new SQLException("connection close failed");
                        yield null;
                    }
                    default -> throw new AssertionError(called);
                });
            });
            return new PostgresCustomerRepository(source, false);
        }

        PreparedStatement statement() {
            return proxy(PreparedStatement.class, (p, method, args) -> switch (method.getName()) {
                case "setInt" -> { limits.add((int) args[1]); yield null; }
                case "setFetchSize" -> null;
                case "executeQuery" -> { queries++; yield result(); }
                case "close" -> { closedStatements++; yield null; }
                default -> throw new AssertionError(method);
            });
        }

        ResultSet result() {
            int[] index = {-1};
            return proxy(ResultSet.class, (p, method, args) -> switch (method.getName()) {
                case "next" -> ++index[0] < rows.size();
                case "getBoolean" -> rows.size() > 64;
                case "getMetaData" -> proxy(ResultSetMetaData.class, (m, called, values) -> {
                    if (!called.getName().equals("getColumnCount")) throw new AssertionError(called);
                    return 6;
                });
                case "getLong" -> {
                    assertEquals("id", args[0]);
                    idReads++;
                    yield rows.get(index[0]).id();
                }
                case "getString" -> {
                    SampleCustomer row = rows.get(index[0]);
                    yield switch ((String) args[0]) {
                        case "customer_no" -> row.customerNo();
                        case "segment" -> { segmentReads++; yield row.segment(); }
                        case "status" -> row.status();
                        case "full_name" -> {
                            if (failName) throw new SQLException("name decode failed");
                            if (cancelName) Thread.currentThread().interrupt();
                            yield row.fullName();
                        }
                        default -> throw new AssertionError("Non-summary column read: " + args[0]);
                    };
                }
                case "close" -> { closedResults++; yield null; }
                default -> throw new AssertionError("DTO mapping/unsupported JDBC access: " + method);
            });
        }

        void assertClosed() {
            assertEquals(1, closedConnections);
            assertEquals(queries, closedStatements);
            assertEquals(queries, closedResults);
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
