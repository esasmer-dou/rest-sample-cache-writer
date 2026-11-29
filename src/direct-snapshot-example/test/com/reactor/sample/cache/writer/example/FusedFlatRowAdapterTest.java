package com.reactor.sample.cache.writer.example;

import com.reactor.rust.cache.versioned.VersionedJsonSnapshot;
import com.reactor.rust.cache.jdbc.JdbcRepository.RowVisitor;
import com.reactor.rust.cache.jdbc.JdbcRepository.RowMapper;
import com.reactor.rust.cache.jdbc.JdbcRepository.ScopedGroup;
import com.reactor.rust.json.NativeJsonPlan;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class FusedFlatRowAdapterTest {
    @Test
    void oneScopedAdapterFillsRowsWithoutAnIntermediatePacketConsumerOrSinkField() {
        Class<?> type = FusedFlatSnapshotExample.RowAdapter.class;
        assertFalse(type.isRecord());
        assertTrue(Modifier.isStatic(type.getModifiers()));
        assertTrue(Modifier.isFinal(type.getModifiers()));
        assertTrue(RowVisitor.class.isAssignableFrom(type));
        assertTrue(VersionedJsonSnapshot.PlanPacketProducer.class.isAssignableFrom(type));
        assertFalse(Consumer.class.isAssignableFrom(type));
        assertFalse(NativeJsonPlan.PacketConsumer.class.isAssignableFrom(type));
        var fields = Arrays.stream(type.getDeclaredFields()).filter(field -> !field.isSynthetic()).toList();
        assertTrue(fields.stream().noneMatch(field -> field.getType() == ResultSet.class
                || field.getType() == NativeJsonPlan.Values.class || field.getType() == ByteBuffer.class
                || NativeJsonPlan.PacketConsumer.class.isAssignableFrom(field.getType())));
    }

    @Test
    void sameAdapterServesEveryRowAndRejectsRetainedCallbacksAfterCleanupAndClose() throws Exception {
        var producers = new ArrayList<VersionedJsonSnapshot.PlanPacketProducer>();
        var packets = new ArrayList<byte[]>();
        var adapter = new FusedFlatSnapshotExample.RowAdapter(plan(), (id, producer) -> {
            producers.add(producer);
            producer.produce((planId, packet, length) -> packets.add(copy(packet, length)));
        });
        var strings = adapter.getClass().getDeclaredField("strings");
        strings.setAccessible(true);
        Object slots = strings.get(adapter);
        try (adapter) {
            for (long id : new long[]{42, -7, Long.MAX_VALUE}) {
                adapter.appendRow(packetRow(id, "C", "Name", "ACTIVE"), "Mixed");
                assertSame(slots, strings.get(adapter));
                assertCleared(adapter, false);
                assertThrows(IllegalStateException.class, () -> adapter.produce((p, b, n) -> fail()));
                assertThrows(IllegalStateException.class, () -> adapter.accept((ResultSet) null));
            }
            assertEquals(3, packets.size());
            assertTrue(producers.stream().allMatch(producer -> producer == adapter));
            assertFalse(Arrays.equals(packets.get(0), packets.get(1)));
        }
        assertCleared(adapter, true);
        assertThrows(IllegalStateException.class, () -> adapter.appendRow(null, "retained"));
        assertThrows(IllegalStateException.class, () -> adapter.produce((p, b, n) -> fail()));
        adapter.close();
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void reentrantAndForeignThreadCallbacksCannotReplaceActiveRowDuringDirectDelivery() throws Exception {
        var current = new AtomicReference<FusedFlatSnapshotExample.RowAdapter>();
        var calls = new AtomicInteger();
        try (var adapter = new FusedFlatSnapshotExample.RowAdapter(plan(), (id, producer) ->
                producer.produce((planId, packet, length) -> {
                    var active = current.get();
                    byte[] before = copy(packet, length);
                    assertThrows(IllegalStateException.class, () -> active.appendRow(null, "wrong"));
                    assertThrows(IllegalStateException.class, () -> active.produce((p, b, n) -> fail()));
                    assertThrows(IllegalStateException.class, active::close);
                    var failure = new AtomicReference<Throwable>();
                    var foreign = new Thread(() -> {
                        try {
                            assertThrows(IllegalStateException.class, () -> active.appendRow(null, "foreign"));
                            assertThrows(IllegalStateException.class, () -> active.accept((ResultSet) null));
                            assertThrows(IllegalStateException.class, () -> active.produce((p, b, n) -> fail()));
                            assertThrows(IllegalStateException.class, active::close);
                        } catch (Throwable error) {
                            failure.set(error);
                        }
                    });
                    foreign.start();
                    try {
                        foreign.join(5_000);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(error);
                    }
                    assertFalse(foreign.isAlive());
                    assertNull(failure.get());
                    assertArrayEquals(before, copy(packet, length));
                    calls.incrementAndGet();
                }))) {
            current.set(adapter);
            var row = packetRow(42, null, "valid", "ACTIVE");
            var guarded = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class}, (proxy, method, args) -> {
                        assertThrows(IllegalStateException.class, () -> adapter.appendRow(null, "reentrant"));
                        try {
                            return method.invoke(row, args);
                        } catch (java.lang.reflect.InvocationTargetException error) {
                            throw error.getCause();
                        }
                    });
            adapter.appendRow(guarded, "Mixed");
            assertCleared(adapter, false);
            adapter.appendRow(row, "Next");
            assertCleared(adapter, false);
            assertEquals(2, calls.get());
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void nullSinkAndRepeatedProducerCallsCannotAdmitExtraPackets() throws Exception {
        var calls = new AtomicInteger();
        try (var adapter = new FusedFlatSnapshotExample.RowAdapter(plan(), (id, producer) -> {
            assertThrows(NullPointerException.class, () -> producer.produce(null));
            assertEquals(0, NativeJsonPlan.inFlightPackets());
            producer.produce((planId, packet, length) -> calls.incrementAndGet());
            assertThrows(IllegalStateException.class, () -> producer.produce((p, b, n) -> fail()));
        })) {
            adapter.appendRow(packetRow(42, "C", "Name", "ACTIVE"), "Mixed");
            assertEquals(1, calls.get());
            assertCleared(adapter, false);
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void caughtSinkFailureCannotMasqueradeAsACompletedRow() throws Exception {
        var failure = new AssertionError("sink");
        var calls = new AtomicInteger();
        try (var adapter = new FusedFlatSnapshotExample.RowAdapter(plan(), (id, producer) -> {
            assertSame(failure, assertThrows(AssertionError.class, () -> producer.produce((p, b, n) -> {
                calls.incrementAndGet();
                throw failure;
            })));
        })) {
            assertThrows(IllegalStateException.class,
                    () -> adapter.appendRow(packetRow(42, "C", "Name", "ACTIVE"), "Mixed"));
            assertEquals(1, calls.get());
            assertCleared(adapter, false);
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void sharedGroupKeepsItsSegmentAcrossRowsAndClearsSlotsBeforeTheNextGroup() throws Exception {
        var plan = plan();
        var actual = new ArrayList<byte[]>();
        var expected = new ArrayList<byte[]>();
        try (var adapter = new FusedFlatSnapshotExample.RowAdapter(plan, (id, producer) ->
                producer.produce((planId, packet, length) -> actual.add(copy(packet, length))))) {
            for (String segment : new String[]{"Mixed\u0130\ud83d\ude80", null}) {
                ResultSet[] rows = {packetRow(1, null, "First", "ACTIVE"),
                        packetRow(2, "C2", null, null)};
                var index = new AtomicInteger();
                var cursor = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                        new Class<?>[]{ResultSet.class}, (proxy, method, args) ->
                                method.getName().equals("next") ? index.incrementAndGet() < rows.length
                                        : method.invoke(rows[index.get()], args));
                var constructor = ScopedGroup.class.getDeclaredConstructor(
                        ResultSet.class, RowMapper.class, Object.class, int.class);
                constructor.setAccessible(true);
                RowMapper<String> key = ignored -> segment;
                @SuppressWarnings("unchecked")
                var group = (ScopedGroup<String>) constructor.newInstance(cursor, key, segment, 2);
                adapter.accept(group);
                assertCleared(adapter, false);
                try (var first = plan.pack(values -> values.putLong(1).putString(null)
                        .putString("First").putString(segment).putString("ACTIVE"));
                     var second = plan.pack(values -> values.putLong(2).putString("C2")
                             .putString(null).putString(segment).putString(null))) {
                    first.consumePacket((id, packet, length) -> expected.add(copy(packet, length)));
                    second.consumePacket((id, packet, length) -> expected.add(copy(packet, length)));
                }
            }
        }
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) assertArrayEquals(expected.get(i), actual.get(i));
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void adapterMatchesPackedBytesForNullUnicodeAndBoundaryIdsWithOneExactScopedDelivery() throws Exception {
        var plan = plan();
        long[] ids = {Long.MIN_VALUE, -42, 0, Long.MAX_VALUE};
        for (long id : ids) {
            String customerNo = id == 0 ? null : "C\u00dc\ud83d\ude80";
            String name = "Name\"\n\u0130\ud83d\ude80";
            String segment = id < 0 ? null : "EnTerPrIsE";
            String status = id == Long.MAX_VALUE ? null : "ACTIVE";
            var expected = new AtomicReference<byte[]>();
            try (var packed = plan.pack(values -> values.putLong(id).putString(customerNo).putString(name)
                    .putString(segment).putString(status))) {
                packed.consumePacket((planId, packet, length) -> expected.set(copy(packet, length)));
            }
            var calls = new AtomicInteger();
            int before = NativeJsonPlan.inFlightPackets();
            rowProducer(plan, id, customerNo, name, segment, status).produce((planId, packet, length) -> {
                calls.incrementAndGet();
                assertEquals(17, planId);
                assertTrue(packet.isDirect());
                assertTrue(packet.isReadOnly());
                assertEquals(ByteOrder.LITTLE_ENDIAN, packet.order());
                assertEquals(0, packet.position());
                assertEquals(length, packet.limit());
                assertEquals(length, packet.capacity());
                assertEquals(before + 1, NativeJsonPlan.inFlightPackets());
                assertArrayEquals(expected.get(), copy(packet, length));
            });
            assertEquals(1, calls.get());
            assertEquals(before, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void invalidUnicodeAndOversizeReturnLeaseWithoutDeliveryOrFallback() throws Exception {
        var plan = plan();
        var calls = new AtomicInteger();
        int before = NativeJsonPlan.inFlightPackets();
        for (String invalid : new String[]{"\ud800", "\udc00", "x".repeat(8192)}) {
            var producer = rowProducer(plan, 42, null, invalid, "Mixed", "ACTIVE");
            assertThrows(IllegalArgumentException.class,
                    () -> producer.produce((id, packet, length) -> calls.incrementAndGet()));
            assertEquals(0, calls.get());
            assertEquals(before, NativeJsonPlan.inFlightPackets());
        }
        rowProducer(plan, 42, null, "valid", "Mixed", "ACTIVE")
                .produce((id, packet, length) -> calls.incrementAndGet());
        assertEquals(1, calls.get());
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void sinkExceptionsErrorsAndCancellationPropagateOnceAndReturnLease() throws Exception {
        var plan = plan();
        var producer = rowProducer(plan, 42, null, "valid", "Mixed", null);
        int before = NativeJsonPlan.inFlightPackets();
        for (Throwable failure : new Throwable[]{new IllegalStateException("sink"), new AssertionError("sink"),
                new CancellationException("cancelled")}) {
            var calls = new AtomicInteger();
            var actual = assertThrows(failure.getClass(), () -> producer.produce((id, packet, length) -> {
                calls.incrementAndGet();
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw (Error) failure;
            }));
            assertSame(failure, actual);
            assertEquals(1, calls.get());
            assertEquals(before, NativeJsonPlan.inFlightPackets());
        }
        var recovered = new AtomicInteger();
        producer.produce((id, packet, length) -> recovered.incrementAndGet());
        assertEquals(1, recovered.get());
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void poolExhaustionRejectsWithoutDeliveryAndNextCallUsesTheReturnedLease() throws Exception {
        var plan = plan();
        var producer = rowProducer(plan, 42, "C", "Name", "Mixed", "ACTIVE");
        var held = new ArrayList<NativeJsonPlan.Packed>();
        var calls = new AtomicInteger();
        assertEquals(0, NativeJsonPlan.inFlightPackets());
        try {
            for (int i = 0; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS; i++) {
                held.add(plan.pack(values -> values.putLong(1).putNull().putNull().putNull().putNull()));
            }
            assertThrows(RejectedExecutionException.class,
                    () -> producer.produce((id, packet, length) -> calls.incrementAndGet()));
            assertEquals(0, calls.get());
            assertEquals(NativeJsonPlan.MAX_IN_FLIGHT_PACKETS, NativeJsonPlan.inFlightPackets());
            held.remove(held.size() - 1).close();
            producer.produce((id, packet, length) -> calls.incrementAndGet());
            assertEquals(1, calls.get());
            assertEquals(NativeJsonPlan.MAX_IN_FLIGHT_PACKETS - 1, NativeJsonPlan.inFlightPackets());
        } finally {
            held.forEach(NativeJsonPlan.Packed::close);
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void jdbcGettersRunOnceInOrderBeforeSnapshotUseWithoutRereadingSegment() {
        var reads = new ArrayList<String>();
        var row = row(reads, false, null, null);
        assertThrows(NullPointerException.class, () -> FusedFlatSnapshotExample.appendRow(null, null, row, "Mixed"));
        assertEquals(List.of("getLong:id", "wasNull", "getString:customer_no", "getString:full_name",
                "getString:status"), reads);
    }

    @Test
    void nullIdStopsBeforeStringReadsOrSnapshotUse() {
        var reads = new ArrayList<String>();
        var failure = assertThrows(SQLException.class,
                () -> FusedFlatSnapshotExample.appendRow(null, null, row(reads, true, null, null), "Mixed"));
        assertEquals("Flat customer row requires a non-null id", failure.getMessage());
        assertEquals(List.of("getLong:id", "wasNull"), reads);
    }

    @Test
    void jdbcFailuresErrorsAndCancellationPropagateAtTheOriginalReadWithoutReplay() {
        var sequence = List.of("getLong:id", "wasNull", "getString:customer_no", "getString:full_name",
                "getString:status");
        for (int index = 0; index < sequence.size(); index++) {
            for (Throwable failure : new Throwable[]{new SQLException("read"), new IllegalStateException("read"),
                    new AssertionError("read"), new CancellationException("cancelled")}) {
                var reads = new ArrayList<String>();
                var row = row(reads, false, sequence.get(index), failure);
                var actual = assertThrows(failure.getClass(),
                        () -> FusedFlatSnapshotExample.appendRow(null, null, row, "Mixed"));
                assertSame(failure, actual);
                assertEquals(sequence.subList(0, index + 1), reads);
            }
        }
    }

    @Test
    void checkedJdbcFailuresClearPartiallyReadStringsAndAllowTheNextRow() throws Exception {
        var calls = new AtomicInteger();
        try (var adapter = new FusedFlatSnapshotExample.RowAdapter(plan(), (id, producer) ->
                producer.produce((p, b, n) -> calls.incrementAndGet()))) {
            for (Throwable failure : new Throwable[]{new SQLException("read"), new AssertionError("read"),
                    new CancellationException("read")}) {
                var reads = new ArrayList<String>();
                var actual = assertThrows(failure.getClass(), () -> adapter.appendRow(
                        row(reads, false, "getString:status", failure), "Mixed"));
                assertSame(failure, actual);
                assertCleared(adapter, false);
                assertEquals(0, NativeJsonPlan.inFlightPackets());
            }
            adapter.appendRow(packetRow(42, null, "recovered", null), "Next");
            assertEquals(1, calls.get());
            assertCleared(adapter, false);
        }
    }

    private static VersionedJsonSnapshot.PlanPacketProducer rowProducer(NativeJsonPlan plan, long id,
            String customerNo, String fullName, String segment, String status) throws Exception {
        return sink -> {
            var adapter = new FusedFlatSnapshotExample.RowAdapter(plan,
                    (rowId, producer) -> producer.produce(sink));
            try (adapter) {
                try {
                    adapter.appendRow(packetRow(id, customerNo, fullName, status), segment);
                } catch (SQLException error) {
                    throw new AssertionError(error);
                } finally {
                    assertCleared(adapter, false);
                }
            } finally {
                assertCleared(adapter, true);
            }
        };
    }

    private static void assertCleared(FusedFlatSnapshotExample.RowAdapter adapter, boolean closed) {
        try {
            var strings = adapter.getClass().getDeclaredField("strings");
            strings.setAccessible(true);
            assertArrayEquals(new String[4], (String[]) strings.get(adapter));
            var id = adapter.getClass().getDeclaredField("id");
            id.setAccessible(true);
            assertEquals(0L, id.getLong(adapter));
            if (closed) {
                var appender = adapter.getClass().getDeclaredField("appender");
                appender.setAccessible(true);
                assertNull(appender.get(adapter));
            }
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private static ResultSet packetRow(long id, String customerNo, String fullName, String status) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getLong" -> { assertEquals("id", args[0]); yield id; }
                    case "wasNull" -> false;
                    case "getString" -> switch ((String) args[0]) {
                        case "customer_no" -> customerNo;
                        case "full_name" -> fullName;
                        case "status" -> status;
                        default -> throw new AssertionError("Unexpected JDBC column: " + args[0]);
                    };
                    default -> throw new AssertionError(method);
                });
    }

    private static NativeJsonPlan plan() throws Exception {
        // Use the existing package-private encoder seam; these packet tests must not load JNI.
        Class<?> encoder = Class.forName(NativeJsonPlan.class.getName() + "$Encoder");
        Object unused = Proxy.newProxyInstance(encoder.getClassLoader(), new Class<?>[]{encoder},
                (proxy, method, args) -> { throw new AssertionError("Unexpected encoder call: " + method); });
        var constructor = NativeJsonPlan.class.getDeclaredConstructor(NativeJsonPlan.Field[].class,
                int.class, encoder);
        constructor.setAccessible(true);
        return constructor.newInstance(new NativeJsonPlan.Field[]{
                new NativeJsonPlan.Field("id", NativeJsonPlan.Kind.LONG),
                new NativeJsonPlan.Field("customerNo", NativeJsonPlan.Kind.STRING),
                new NativeJsonPlan.Field("fullName", NativeJsonPlan.Kind.STRING),
                new NativeJsonPlan.Field("segment", NativeJsonPlan.Kind.STRING),
                new NativeJsonPlan.Field("status", NativeJsonPlan.Kind.STRING)}, 17, unused);
    }

    private static byte[] copy(ByteBuffer packet, int length) {
        var bytes = new byte[length];
        packet.get(0, bytes);
        return bytes;
    }

    private static ResultSet row(List<String> reads, boolean nullId, String failedRead, Throwable failure) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    String read = method.getName() + (args == null ? "" : ":" + args[0]);
                    reads.add(read);
                    if (read.equals(failedRead)) throw failure;
                    return switch (read) {
                        case "getLong:id" -> 42L;
                        case "wasNull" -> nullId;
                        case "getString:customer_no" -> null;
                        case "getString:full_name" -> "Name\u0130\ud83d\ude80";
                        case "getString:status" -> "ACTIVE";
                        default -> throw new AssertionError("Unexpected JDBC call: " + read);
                    };
                });
    }
}
