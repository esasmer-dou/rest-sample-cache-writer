package com.reactor.sample.cache.writer.example;

import com.reactor.sample.cache.writer.json.CustomerJsonWriter;
import com.reactor.sample.model.customer.CustomerCounts;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CustomerMetadataSnapshotGoldenTest {
    private static final Instant TIME = Instant.parse("2026-11-01T01:02:03.123456Z");

    @Test
    void emptyMetadataMatchesTheLiteralGoldenAndTheUnchangedHeapWriter() {
        var counts = new CustomerCounts(0, 0, 0);
        byte[] direct = encode(CustomerMetadataSnapshot.from(counts, 0, TIME, List.of(), List.of()));
        String golden = "{\"total\":0,\"active\":0,\"passive\":0,\"versionRows\":0,"
                + "\"generatedAt\":\"2026-11-01T01:02:03.123456Z\",\"segments\":[],\"statuses\":[],"
                + "\"availableLookups\":[\"by-id\",\"by-customer-no\",\"by-segment\",\"by-status\",\"campaign-candidates\"]}";
        assertEquals(golden, new String(direct, StandardCharsets.UTF_8));
        assertArrayEquals(new CustomerJsonWriter().meta(counts, 0, TIME), direct);
    }

    @Test
    void populatedMetadataPreservesOrderNumbersUtf8NullAndEveryControlEscape() {
        var controls = new StringBuilder();
        for (int i = 0; i < 32; i++) controls.append((char) i);
        var counts = new CustomerCounts(Integer.MAX_VALUE, -3, Integer.MIN_VALUE);
        var segments = Arrays.asList("\u00c7a\u011fr\u0131", "\u0130pek", "\ud83d\ude03", "\"\\/", "", null,
                controls.toString(), "x\ud800y", "\udc00", "\ud800\ud800\udc00");
        var statuses = Arrays.asList("passive", "active", null, "line\r\n\t", "\ud83d\ude03\ud800");
        var value = CustomerMetadataSnapshot.from(counts, -7, TIME, segments, statuses);
        assertArrayEquals(new CustomerJsonWriter().meta(counts, -7, TIME, segments, statuses), encode(value));
        assertEquals(List.of("passive", "active", "", "line\r\n\t", "\ud83d\ude03?"), value.statuses());
    }

    @Test
    void oneBoundedScratchCanBeReusedWithoutChangingTheEarlierPayload() {
        var scratch = ByteBuffer.allocateDirect(65536);
        var counts = new CustomerCounts(8, 5, 3);
        byte[] saved = null;
        for (String segment : List.of("x".repeat(6000), "short", "\u00c7a\u011fr\u0131")) {
            scratch.clear().put(0, (byte) 90).put(65535, (byte) 91).position(7).limit(65535);
            var value = CustomerMetadataSnapshot.from(counts, 8, TIME, List.of(segment), List.of("active"));
            int length = CustomerMetadataSnapshotDirectJsonWriter.INSTANCE.write(value, scratch, 7);
            assertTrue(length > 0);
            assertEquals(7, scratch.position());
            assertEquals(65535, scratch.limit());
            assertEquals(90, scratch.get(0));
            assertEquals(91, scratch.duplicate().clear().get(65535));
            byte[] bytes = bytes(scratch, 7, length);
            assertArrayEquals(new CustomerJsonWriter().meta(counts, 8, TIME, List.of(segment), List.of("active")), bytes);
            if (saved == null) saved = bytes;
        }
        assertArrayEquals(new CustomerJsonWriter().meta(counts, 8, TIME,
                List.of("x".repeat(6000)), List.of("active")), saved);
    }

    @Test
    void overflowReportsTheLegacyRequiredLengthWithoutGrowingScratch() {
        var counts = new CustomerCounts(1, 1, 0);
        var segments = List.of("x".repeat(70000));
        byte[] legacy = new CustomerJsonWriter().meta(counts, 1, TIME, segments, List.of("active"));
        var scratch = ByteBuffer.allocateDirect(65536);
        int length = CustomerMetadataSnapshotDirectJsonWriter.INSTANCE.write(
                CustomerMetadataSnapshot.from(counts, 1, TIME, segments, List.of("active")), scratch, 0);
        assertEquals(-legacy.length, length);
        assertEquals(65536, scratch.capacity());
    }

    private static byte[] encode(CustomerMetadataSnapshot value) {
        var scratch = ByteBuffer.allocateDirect(65536);
        int length = CustomerMetadataSnapshotDirectJsonWriter.INSTANCE.write(value, scratch, 0);
        assertTrue(length > 0);
        return bytes(scratch, 0, length);
    }

    private static byte[] bytes(ByteBuffer scratch, int offset, int length) {
        byte[] bytes = new byte[length];
        scratch.duplicate().position(offset).limit(offset + length).get(bytes);
        return bytes;
    }
}
