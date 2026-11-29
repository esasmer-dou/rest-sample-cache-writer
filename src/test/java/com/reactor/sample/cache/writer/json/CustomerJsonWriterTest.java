package com.reactor.sample.cache.writer.json;

import com.reactor.sample.model.customer.SampleCustomer;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

class CustomerJsonWriterTest {

    @Test
    void orderNumbersKeepLegacyWireFormatForZeroNegativeAndExtremeIds() {
        var writer = new CustomerJsonWriter();
        var detailEncoder = writer.detailEncoder();
        for (long id : new long[]{Long.MIN_VALUE, -42, -1, 0, 42, Long.MAX_VALUE}) {
            var customer = new SampleCustomer(id, "C", "N", "pilot", "E", "active", Instant.EPOCH, Instant.EPOCH);
            String order = "ORD-" + id + "-202600";
            String expectedSummary = "{\"index\":{\"name\":\"segment\",\"value\":\"pilot\",\"size\":1},\"customers\":["
                    + "{\"id\":" + id + ",\"customerNo\":\"C\",\"displayName\":\"N\",\"profile\":{\"segment\":\"pilot\","
                    + "\"status\":\"active\",\"tier\":\"gold\"},\"lastOrder\":{\"orderNo\":\"" + order
                    + "\",\"totalAmount\":" + (500 + id * 25) + "}}]}";
            assertEquals(expectedSummary, new String(writer.customerSummaries("segment", "pilot", List.of(customer)),
                    StandardCharsets.UTF_8));
            byte[] detail = writer.customerDetail(customer);
            assertArrayEquals(detail, detailEncoder.apply(customer));
            String encoded = new String(detail, StandardCharsets.UTF_8);
            assertTrue(encoded.contains("\"orderNo\":\"" + order + "\",\"status\":\"DELIVERED\""));
            assertTrue(encoded.contains("\"orderNo\":\"ORD-" + id + "-202601\",\"status\":\"PREPARING\""));
        }
    }

    @Test
    void phoneAndSkuFormattingPreservesLegacyPaddingAndOverflow() {
        var writer = new CustomerJsonWriter();
        var detailEncoder = writer.detailEncoder();
        long[] ids = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -100000, -99999, -10000, -9999,
                -78, -77, -76, -42, -1, 0, 1, 9922, 9923, 9998, 9999, 10000,
                99998, 99999, 100000, Long.MAX_VALUE - 77, Long.MAX_VALUE - 76,
                Long.MAX_VALUE - 1, Long.MAX_VALUE};
        byte[][] expected = new byte[ids.length][];
        byte[][] freshResults = new byte[ids.length][];
        byte[][] reusableResults = new byte[ids.length][];
        for (int i = 0; i < ids.length; i++) {
            long id = ids[i];
            var customer = new SampleCustomer(id, "C", "N", "pilot", "E", "active", Instant.EPOCH, Instant.EPOCH);
            byte[] fresh = writer.customerDetail(customer);
            byte[] reusable = detailEncoder.apply(customer);
            assertNotSame(fresh, reusable);
            assertArrayEquals(fresh, reusable, "id=" + id);
            String encoded = new String(fresh, StandardCharsets.UTF_8);
            String phones = "\"phones\":[\"+90-532-" + legacyPadded(id, 4)
                    + "\",\"+90-212-" + legacyPadded(id + 77, 4) + "\"]";
            assertTrue(encoded.contains(phones), "phones id=" + id);
            for (int index = 0; index < 2; index++) {
                String sku = "\"sku\":\"SKU-" + legacyPadded(id + index, 5) + "\"";
                assertTrue(encoded.contains(sku), "sku=" + index + " id=" + id);
            }
            expected[i] = fresh.clone();
            freshResults[i] = fresh;
            reusableResults[i] = reusable;
        }
        for (int i = 0; i < ids.length; i++) {
            assertArrayEquals(expected[i], freshResults[i], "fresh id=" + ids[i]);
            assertArrayEquals(expected[i], reusableResults[i], "reusable id=" + ids[i]);
        }
    }

    private static String legacyPadded(long value, int width) {
        String raw = Long.toString(Math.abs(value));
        if (raw.length() >= width) return raw;
        return "0".repeat(width - raw.length()) + raw;
    }

    @Test
    void refreshScopedEncoderMatchesFreshBuffersAndKeepsOutputsIndependent() {
        var writer = new CustomerJsonWriter();
        var encode = writer.detailEncoder();
        Instant time = Instant.parse("2026-06-28T00:00:00Z");
        byte[] saved = null;
        SampleCustomer first = null;
        for (String text : new String[]{"İıÇçĞğÖöÜü", "\"\\\n\t", "🚀", "\ud800x\udc00", "x".repeat(3000), "short"}) {
            var customer = new SampleCustomer(42, text, text, text, text, text, time, time);
            byte[] actual = encode.apply(customer);
            assertArrayEquals(writer.customerDetail(customer), actual);
            if (saved == null) { saved = actual; first = customer; }
        }
        assertArrayEquals(writer.customerDetail(first), saved);
    }

    @Test
    void representativeDetailExceedsOldCapacityAndFitsTheInitialBuffer() {
        Instant created = Instant.parse("2026-06-28T00:00:00.123456Z");
        Instant updated = Instant.parse("2026-06-29T12:34:56.123456Z");
        SampleCustomer customer = new SampleCustomer(10003, "PERF-010000", "Customer 10000",
                "standard", "customer10000@example.com", "active", created, updated);
        byte[] bytes = new CustomerJsonWriter().customerDetail(customer);
        assertTrue(bytes.length > 768 && bytes.length < 1024);
        String json = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"createdAt\":\"" + created + "\""));
        assertTrue(json.contains("\"updatedAt\":\"" + updated + "\""));
    }

    @Test
    void customerJsonPreservesUtf8AndEscapesControlCharacters() {
        SampleCustomer customer = new SampleCustomer(
                42,
                "CUST-42",
                "Mustafa Korkmaz \"Pilot\"",
                "pilot",
                "mustafa@example.com",
                "active",
                Instant.parse("2026-06-28T00:00:00Z"),
                Instant.parse("2026-06-28T00:00:00Z"));

        String json = new String(new CustomerJsonWriter().customer(customer), StandardCharsets.UTF_8);

        assertTrue(json.contains("\"customer\""));
        assertTrue(json.contains("\"fullName\":\"Mustafa Korkmaz \\\"Pilot\\\"\""));
        assertTrue(json.contains("\"profile\""));
        assertTrue(json.contains("\"lastOrders\""));
    }
}
