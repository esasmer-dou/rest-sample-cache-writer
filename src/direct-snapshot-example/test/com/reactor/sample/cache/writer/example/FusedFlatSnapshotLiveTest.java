package com.reactor.sample.cache.writer.example;

import com.reactor.rust.cache.config.CacheProperties;
import com.reactor.rust.cache.core.RustCaches;
import com.reactor.rust.cache.core.RedisCacheException;
import com.reactor.rust.cache.versioned.VersionedJsonSnapshot;
import com.reactor.rust.json.JsonBufferWriter;
import com.reactor.rust.json.NativeJsonPlan;
import com.reactor.sample.cache.writer.db.PostgresCustomerRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "sample.writer.jdbc.integration", matches = "true")
class FusedFlatSnapshotLiveTest {
    @Test
    void flatRowsUseSuppliedGroupKeyWithoutRereadingSegment() throws Exception {
        var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
        values.setProperty("reactor.cache.redis.access-mode", "read-write");
        long[] ids = {Long.MIN_VALUE, -42, 0, Long.MAX_VALUE};
        var longReads = new AtomicInteger();
        var nullChecks = new AtomicInteger();
        var stringReads = new AtomicInteger();
        String segment = "EnTerPrIsE";
        String namespace = "p11-group-key-" + UUID.randomUUID();
        try (var cache = RustCaches.create(values)) {
            assertTrue(cache.supportsOwnedSnapshotPlan());
            var plan = NativeJsonPlan.register(new NativeJsonPlan.Field("id", NativeJsonPlan.Kind.LONG),
                    new NativeJsonPlan.Field("customerNo", NativeJsonPlan.Kind.STRING),
                    new NativeJsonPlan.Field("fullName", NativeJsonPlan.Kind.STRING),
                    new NativeJsonPlan.Field("segment", NativeJsonPlan.Kind.STRING),
                    new NativeJsonPlan.Field("status", NativeJsonPlan.Kind.STRING));
            var result = cache.versionedJsonWriter(namespace).refreshSnapshotWithLock(namespace, 30000, 60000, snapshot -> {
                assertTrue(snapshot.supportsPlanWrites());
                try (var rows = new FusedFlatSnapshotExample.RowAdapter(plan, snapshot::putByIdPlan)) {
                    for (long id : ids) {
                        var row = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                                new Class<?>[]{ResultSet.class}, (proxy, method, args) -> switch (method.getName()) {
                                    case "getLong" -> { longReads.incrementAndGet(); assertEquals("id", args[0]); yield id; }
                                    case "wasNull" -> { nullChecks.incrementAndGet(); yield false; }
                                    case "getString" -> {
                                        stringReads.incrementAndGet();
                                        yield switch ((String) args[0]) {
                                            case "customer_no" -> "C";
                                            case "full_name" -> "Name";
                                            case "status" -> "active";
                                            default -> throw new AssertionError("Unexpected row column: " + args[0]);
                                        };
                                    }
                                    default -> throw new AssertionError(method);
                                });
                        rows.appendRow(row, segment);
                    }
                }
            });
            assertTrue(result.published());
            assertEquals(ids.length + 1, result.writtenKeys());
            assertEquals(ids.length, longReads.get());
            assertEquals(ids.length, nullChecks.get());
            assertEquals(ids.length * 3, stringReads.get());
            for (long id : ids) {
                String expected = "{\"id\":" + id + ",\"customerNo\":\"C\",\"fullName\":\"Name\","
                        + "\"segment\":\"" + segment + "\",\"status\":\"active\"}";
                assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8),
                        cache.getBytes(namespace + ":v:" + result.version() + ":id:" + id));
            }
            assertEquals(0, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void scopedRealJdbcRowsUseFusedAppendAndPublishOnlyTheSeparateFlatContract() {
        var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
        String namespace = "p11-" + UUID.randomUUID() + ".flat-plan-example";
        values.setProperty("sample.writer.fused-flat.enabled", "true");
        values.setProperty("sample.writer.projections", "flat");
        values.setProperty("sample.writer.namespace", namespace);
        values.setProperty("reactor.cache.redis.access-mode", "read-write");
        var properties = CacheProperties.from(values);
        try (var cache = RustCaches.create(values);
             var repository = PostgresCustomerRepository.fromProperties(properties)) {
            var example = new FusedFlatSnapshotExample(repository, cache, properties);
            String lock = namespace + ".flat.refresh";
            var result = example.refresh("flat", lock, 30000);
            assertTrue(result.published());
            var rows = new AtomicInteger();
            repository.forEachRawSegment(properties.getInt("sample.writer.segment-index-limit"), group ->
                    group.forEachRow(row -> {
                        var out = ByteBuffer.allocate(16384);
                        int length = JsonBufferWriter.wrap(out, 0).beginObject().fieldLong("id", row.getLong("id"))
                                .comma().fieldString("customerNo", row.getString("customer_no"))
                                .comma().fieldString("fullName", row.getString("full_name"))
                                .comma().fieldString("segment", row.getString("segment"))
                                .comma().fieldString("status", row.getString("status")).endObject().result();
                        assertTrue(length > 0);
                        var expected = new byte[length];
                        out.get(0, expected);
                        assertArrayEquals(expected, cache.getBytes(namespace + ".flat:v:" + result.version() + ":id:" + row.getLong("id")));
                        rows.incrementAndGet();
                    }));
            assertTrue(rows.get() > 0, "Dedicated sample database must contain seed customers");
            assertEquals(rows.get() + 1, result.writtenKeys());
            assertEquals("1|" + result.version(), cache.getString(namespace + ".flat:current"));
            assertTrue(cache.ttlMillis(namespace + ".flat:current") > 0);
            assertNull(cache.getString("lock:" + lock));
            assertNull(cache.getString(namespace + ".segment:current"));
            assertEquals(0, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void missingOwnedPlanCapabilityFailsStartupBeforeQueryOrPlanRegistration() {
        var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
        values.setProperty("sample.writer.fused-flat.enabled", "true");
        values.setProperty("sample.writer.projections", "flat");
        values.setProperty("sample.writer.namespace", "capability.flat-plan-example");
        var properties = CacheProperties.from(values);
        var cacheValues = properties.asProperties();
        cacheValues.setProperty("reactor.cache.redis.snapshot-batch-enabled", "false");
        try (var cache = RustCaches.create(cacheValues)) {
            var failure = assertThrows(IllegalStateException.class,
                    () -> new FusedFlatSnapshotExample(null, cache, properties));
            assertTrue(failure.getMessage().contains("capability v1"));
            assertEquals(0, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void reusedRowPackingFailureReleasesPacketPreservesPointerAndAllowsNextRefresh() {
        var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
        values.setProperty("reactor.cache.redis.access-mode", "read-write");
        String namespace = "p11-row-packet-" + UUID.randomUUID();
        var reads = new AtomicInteger();
        try (var cache = RustCaches.create(values)) {
            assertTrue(cache.supportsOwnedSnapshotPlan());
            var plan = NativeJsonPlan.register(new NativeJsonPlan.Field("id", NativeJsonPlan.Kind.LONG),
                    new NativeJsonPlan.Field("customerNo", NativeJsonPlan.Kind.STRING),
                    new NativeJsonPlan.Field("fullName", NativeJsonPlan.Kind.STRING),
                    new NativeJsonPlan.Field("segment", NativeJsonPlan.Kind.STRING),
                    new NativeJsonPlan.Field("status", NativeJsonPlan.Kind.STRING));
            var writer = cache.versionedJsonWriter(namespace);
            var initial = writer.refreshSnapshotWithLock(namespace, 30000, 60000, snapshot ->
                    appendRows(snapshot, plan, reads, "valid"));
            assertTrue(initial.published());
            String pointer = cache.getString(namespace + ":current");
            assertNotNull(pointer);
            var failure = assertThrows(RedisCacheException.class, () ->
                    writer.refreshSnapshotWithLock(namespace, 30000, 60000, snapshot ->
                            appendRows(snapshot, plan, reads, "valid-prefix", "\ud800")));
            assertInstanceOf(IllegalArgumentException.class, failure.getCause());
            assertTrue(failure.getCause().getMessage().contains("Unpaired surrogate"));
            assertEquals(pointer, cache.getString(namespace + ":current"));
            assertEquals(0, NativeJsonPlan.inFlightPackets());
            var recovered = writer.refreshSnapshotWithLock(namespace, 30000, 60000, snapshot ->
                    appendRows(snapshot, plan, reads, "valid"));
            assertTrue(recovered.published());
            assertNotEquals(initial.version(), recovered.version());
            assertArrayEquals(("{\"id\":42,\"customerNo\":null,\"fullName\":\"valid\","
                    + "\"segment\":\"Mixed\",\"status\":\"ACTIVE\"}").getBytes(StandardCharsets.UTF_8),
                    cache.getBytes(namespace + ":v:" + recovered.version() + ":id:42"));
            assertEquals(12, reads.get()); // Three JDBC string getters per row, no callback replay.
            assertEquals(0, NativeJsonPlan.inFlightPackets());
            assertNull(cache.getString("lock:" + namespace));
        }
    }

    private static void appendRows(VersionedJsonSnapshot snapshot, NativeJsonPlan plan, AtomicInteger reads,
                                   String... fullNames) throws SQLException {
        try (var rows = new FusedFlatSnapshotExample.RowAdapter(plan, snapshot::putByIdPlan)) {
            for (String fullName : fullNames) rows.appendRow(packetRow(fullName, reads), "Mixed");
        }
    }

    private static ResultSet packetRow(String fullName, AtomicInteger reads) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getLong" -> { assertEquals("id", args[0]); yield 42L; }
                    case "wasNull" -> false;
                    case "getString" -> {
                        reads.incrementAndGet();
                        yield switch ((String) args[0]) {
                            case "customer_no" -> null;
                            case "full_name" -> fullName;
                            case "status" -> "ACTIVE";
                            default -> throw new AssertionError("Unexpected row column: " + args[0]);
                        };
                    }
                    default -> throw new AssertionError(method);
                });
    }
}
