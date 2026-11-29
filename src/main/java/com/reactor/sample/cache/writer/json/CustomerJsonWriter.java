package com.reactor.sample.cache.writer.json;

import com.reactor.sample.model.customer.CustomerCounts;
import com.reactor.sample.model.customer.SampleCustomer;
import com.reactor.rust.cache.json.Utf8JsonWriter;
import com.reactor.rust.cache.json.Utf8JsonBuffer;
import com.reactor.rust.cache.jdbc.JdbcRepository.RowVisitor;
import com.reactor.rust.cache.jdbc.JdbcRepository.ScopedGroup;
import com.reactor.rust.json.DirectJsonWriter;
import com.reactor.rust.json.JsonBufferWriter;

import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;

public final class CustomerJsonWriter extends Utf8JsonWriter {
    public static final int MAX_SEGMENT_JSON_BYTES = 1_048_576;
    private final JsonField id = key("id");
    private final JsonField customerNo = key("customerNo");
    private final JsonField fullName = key("fullName");
    private final JsonField displayName = key("displayName");
    private final JsonField segment = key("segment");
    private final JsonField status = key("status");
    private final JsonField email = key("email");
    private final JsonField createdAt = key("createdAt");
    private final JsonField updatedAt = key("updatedAt");
    private final JsonField tier = key("tier");
    private final JsonField points = key("points");
    private final JsonField level = key("level");
    private final JsonField score = key("score");
    private final JsonField addressType = key("type");
    private final JsonField city = key("city");
    private final JsonField district = key("district");
    private final JsonField country = key("country");
    private final JsonField totalAmount = key("totalAmount");
    private final JsonField itemName = key("name");
    private final JsonField quantity = key("quantity");
    private final JsonField projection = key("projection");
    private static final JsonLiteral detailStart = literal("{\"customer\":{");
    private static final JsonLiteral contactStart = literal("},\"contact\":{");
    private static final JsonLiteral phonesStart = literal("\"phones\":[");
    private static final JsonLiteral mobilePrefix = literal("\"+90-532-");
    private static final JsonLiteral landlinePrefix = literal("\"+90-212-");
    private static final JsonLiteral detailProfileStart = literal("]},\"profile\":{");
    private static final JsonLiteral loyaltyStart = literal("\"loyalty\":{");
    private static final JsonLiteral riskStart = literal("},\"risk\":{");
    private static final JsonLiteral addressesStart = literal("}},\"addresses\":[");
    private static final JsonLiteral ordersStart = literal("],\"lastOrders\":[");
    private static final JsonLiteral auditStart = literal("],\"audit\":{");
    private static final JsonLiteral detailEnd = literal("}}");

    public byte[] customer(SampleCustomer customer) {
        return customerDetail(customer);
    }

    public byte[] customerDetail(SampleCustomer customer) {
        Utf8JsonBuffer json = json(1024);
        appendCustomerDetail(json, customer);
        return utf8(json);
    }

    /** One refresh owns this encoder. Never share it between projection tasks. */
    public Function<SampleCustomer, byte[]> detailEncoder() {
        Utf8JsonBuffer json = json(1024);
        return customer -> {
            json.reset(1024);
            appendCustomerDetail(json, customer);
            return utf8(json);
        };
    }

    public byte[] customers(List<SampleCustomer> customers) {
        return customerSummaries("all", "all", customers);
    }

    public byte[] customerSummaries(String indexName, String indexValue, List<SampleCustomer> customers) {
        Utf8JsonBuffer json = json(Math.max(128, customers.size() * 256));
        json.append('{');
        json.append("\"index\":{");
        stringField(json, "name", indexName).append(',');
        stringField(json, "value", indexValue).append(',');
        field(json, "size", customers.size());
        json.append("},\"customers\":");
        appendCustomerSummaryArray(json, customers);
        json.append('}');
        return utf8(json);
    }

    /**
     * Single-owner encoder for the opt-in segment projection. Invoke inside putIndexDirect:
     * row/encoding failures must poison that snapshot. Never retry this single-pass input.
     */
    public DirectJsonWriter<ScopedGroup<String>> segmentEncoder() {
        return new SegmentEncoder();
    }

    /** One refresh owns the bounded heap scratch; rows never escape their JDBC callback. */
    public Function<ScopedGroup<String>, byte[]> summaryEncoder(String indexName) {
        if (!"segment".equals(indexName) && !"status".equals(indexName))
            throw new IllegalArgumentException("Summary index must be segment or status");
        return new SummaryEncoder(indexName);
    }

    private final class SummaryEncoder implements Function<ScopedGroup<String>, byte[]>, RowVisitor {
        private final String indexName;
        private final Utf8JsonBuffer out = json(4096);
        private int rows;
        private boolean active;

        private SummaryEncoder(String indexName) { this.indexName = indexName; }

        @Override public byte[] apply(ScopedGroup<String> group) {
            if (active) throw new IllegalStateException("Summary encoder is already in use");
            active = true;
            rows = 0;
            // Reuse ordinary group scratch only for this refresh; oversized groups still shed it.
            out.reset(32 * 1024);
            try {
                SegmentEncoder.checkCancelled();
                out.append("{\"index\":{");
                stringField(out, "name", indexName).append(',');
                stringField(out, "value", group.key()).append(",\"size\":");
                int countOffset = out.reserveNonNegativeInt();
                out.append("},\"customers\":[");
                int count = group.forEachRow(this);
                out.append("]}");
                SegmentEncoder.checkCancelled();
                return out.toByteArrayWithNonNegativeInt(countOffset, count);
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException("Encode summary JDBC group failed", failure);
            } finally {
                active = false;
            }
        }

        @Override public void accept(ResultSet row) throws SQLException {
            SegmentEncoder.checkCancelled();
            if (rows++ != 0) out.append(',');
            appendCustomerSummary(out, row.getLong("id"), row.getString("customer_no"),
                    row.getString("full_name"), row.getString("segment"), row.getString("status"));
        }
    }

    private static final class SegmentEncoder implements DirectJsonWriter<ScopedGroup<String>>, RowVisitor {
        private JsonBufferWriter json;
        private String groupSegment;
        private int rows;

        @Override
        public int write(ScopedGroup<String> group, ByteBuffer out, int offset) {
            if (json != null) throw new IllegalStateException("Segment encoder is already in use");
            if (out == null || !out.isDirect() || out.isReadOnly() || offset < 0
                    || offset >= out.limit() || out.limit() - offset > MAX_SEGMENT_JSON_BYTES)
                throw new IllegalArgumentException("Segment output requires 1..1048576 writable direct bytes");
            json = JsonBufferWriter.wrap(out, offset);
            rows = 0;
            try {
                checkCancelled();
                groupSegment = group.key();
                json.rawAscii("{\"index\":{\"name\":\"segment\",\"value\":").string(wireString(groupSegment));
                json.rawAscii(",\"size\":");
                int sizeOffset = offset + requireSpace();
                json.rawAscii("0},\"customers\":[");
                requireSpace();
                int count = group.forEachRow(this);
                json.rawAscii("]}");
                int length = requireSpace();
                // Size precedes the rows on the wire. Grow its one-digit slot in place,
                // after consuming the cursor once; no row retention or JSON byte array.
                int digits = count >= 1000 ? 4 : count >= 100 ? 3 : count >= 10 ? 2 : 1;
                int extra = digits - 1;
                if (length > out.limit() - offset - extra) throw overflow();
                if (extra != 0) {
                    int suffix = sizeOffset + 1;
                    shiftSuffix(out, suffix, offset + length, extra);
                }
                for (int i = sizeOffset + digits - 1, value = count; i >= sizeOffset; i--, value /= 10)
                    out.put(i, (byte) ('0' + value % 10));
                checkCancelled();
                return length + extra;
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException("Encode segment JDBC group failed", failure);
            } finally {
                json = null;
                groupSegment = null;
            }
        }

        @Override
        public void accept(ResultSet row) throws SQLException {
            checkCancelled();
            if (rows == 1000) throw new IllegalStateException("Segment row bound exceeded");
            long id = row.getLong("id");
            String segment = groupSegment;
            if (rows++ != 0) json.comma();
            json.rawAscii("{\"id\":").number(id);
            json.rawAscii(",\"customerNo\":").string(wireString(row.getString("customer_no")));
            json.rawAscii(",\"displayName\":").string(wireString(row.getString("full_name")));
            json.rawAscii(",\"profile\":{\"segment\":").string(wireString(segment));
            json.rawAscii(",\"status\":").string(wireString(row.getString("status")));
            json.rawAscii(",\"tier\":").string(loyaltyTier(segment));
            json.rawAscii("},\"lastOrder\":{\"orderNo\":\"ORD-").number(id).rawAscii("-202600\"");
            json.rawAscii(",\"totalAmount\":").number(orderTotal(id, 0)).rawAscii("}}");
            requireSpace();
        }

        private int requireSpace() {
            int length = json.result();
            if (length < 0) throw overflow();
            return length;
        }

        private static void shiftSuffix(ByteBuffer out, int start, int end, int extra) {
            // Copy backwards: the ranges overlap even when the buffer is unaligned.
            while (end - start >= Long.BYTES) {
                end -= Long.BYTES;
                out.putLong(end + extra, out.getLong(end));
            }
            while (end > start) {
                --end;
                out.put(end + extra, out.get(end));
            }
        }

        private static IllegalStateException overflow() {
            return new IllegalStateException("Segment JSON output bound exceeded; cursor cannot be replayed");
        }

        private static void checkCancelled() {
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Segment encoding cancelled");
        }
    }

    // JsonBufferWriter handles malformed UTF-16 during encoding; only enforce this
    // projection's null and size contract here, without scanning or retaining a copy.
    private static String wireString(String value) {
        if (value == null) return "";
        if (value.length() > MAX_SEGMENT_JSON_BYTES) throw SegmentEncoder.overflow();
        return value;
    }

    public byte[] campaignCandidates(String campaignCode, List<SampleCustomer> customers) {
        Utf8JsonBuffer json = json(Math.max(160, customers.size() * 280));
        appendCampaignHeader(json, campaignCode);
        json.append(customers.size()).append("},\"candidates\":");
        appendCustomerSummaryArray(json, customers);
        json.append('}');
        return utf8(json);
    }

    /** Consumes the group inside its JDBC callback; only the finished bytes escape. */
    public byte[] encodeCampaignGroup(ScopedGroup<String> group) throws Exception {
        String code = group.key();
        Utf8JsonBuffer out = json(4096);
        appendCampaignHeader(out, code);
        int offset = out.reserveNonNegativeInt();
        out.append("},\"candidates\":[");
        int count = group.forEachRow(new RowVisitor() {
            private boolean first = true;

            @Override public void accept(ResultSet row) throws SQLException {
                if (!first) out.append(',');
                first = false;
                appendCustomerSummary(out, row.getLong("id"), row.getString("customer_no"),
                        row.getString("full_name"), row.getString("segment"), row.getString("status"));
            }
        });
        out.append("]}");
        SegmentEncoder.checkCancelled();
        return out.toByteArrayWithNonNegativeInt(offset, count);
    }

    private void appendCampaignHeader(Utf8JsonBuffer json, String campaignCode) {
        json.append('{');
        stringField(json, "campaignCode", campaignCode).append(',');
        json.append("\"selection\":{");
        stringField(json, "source", "postgresql-snapshot").append(',');
        stringField(json, "rule", "active customers with fresh precomputed profile").append(",\"candidateCount\":");
    }

    public byte[] meta(CustomerCounts counts, int versionRows, Instant generatedAt,
            List<String> segments, List<String> statuses) {
        Utf8JsonBuffer json = json(320);
        json.append('{');
        field(json, "total", counts.total()).append(',');
        field(json, "active", counts.active()).append(',');
        field(json, "passive", counts.passive()).append(',');
        field(json, "versionRows", versionRows).append(',');
        stringField(json, "generatedAt", generatedAt.toString()).append(',');
        stringArrayField(json, "segments", segments).append(',');
        stringArrayField(json, "statuses", statuses).append(',');
        json.append("\"availableLookups\":[");
        quote(json, "by-id").append(',');
        quote(json, "by-customer-no").append(',');
        quote(json, "by-segment").append(',');
        quote(json, "by-status").append(',');
        quote(json, "campaign-candidates");
        json.append("]}");
        return utf8(json);
    }

    public byte[] meta(CustomerCounts counts, int versionRows, Instant generatedAt) {
        return meta(counts, versionRows, generatedAt, List.of(), List.of());
    }

    private void appendCustomerDetail(Utf8JsonBuffer json, SampleCustomer customer) {
        detailStart.appendTo(json);
        id.number(json, customer.id()).append(',');
        customerNo.string(json, customer.customerNo()).append(',');
        fullName.string(json, customer.fullName()).append(',');
        status.string(json, customer.status());
        contactStart.appendTo(json);
        email.string(json, customer.email()).append(',');
        phonesStart.appendTo(json);
        appendPadded(mobilePrefix.appendTo(json), customer.id(), 4).append("\",");
        appendPadded(landlinePrefix.appendTo(json), customer.id() + 77, 4).append('"');
        detailProfileStart.appendTo(json);
        segment.string(json, customer.segment()).append(',');
        loyaltyStart.appendTo(json);
        tier.string(json, loyaltyTier(customer)).append(',');
        points.number(json, loyaltyPoints(customer));
        riskStart.appendTo(json);
        level.string(json, riskLevel(customer)).append(',');
        score.number(json, riskScore(customer));
        addressesStart.appendTo(json);
        appendAddress(json, "billing", customer).append(',');
        appendAddress(json, "shipping", customer);
        ordersStart.appendTo(json);
        appendOrder(json, customer, 0).append(',');
        appendOrder(json, customer, 1);
        auditStart.appendTo(json);
        createdAt.string(json, customer.createdAt().toString()).append(',');
        updatedAt.string(json, customer.updatedAt().toString()).append(',');
        projection.string(json, "customer-detail-v1");
        detailEnd.appendTo(json);
    }

    private void appendCustomerSummaryArray(Utf8JsonBuffer json, List<SampleCustomer> customers) {
        json.append('[');
        for (int i = 0; i < customers.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            appendCustomerSummary(json, customers.get(i));
        }
        json.append(']');
    }

    private void appendCustomerSummary(Utf8JsonBuffer json, SampleCustomer customer) {
        appendCustomerSummary(json, customer.id(), customer.customerNo(), customer.fullName(),
                customer.segment(), customer.status());
    }

    private void appendCustomerSummary(Utf8JsonBuffer json, long customerId, String number,
            String name, String customerSegment, String customerStatus) {
        json.append('{');
        id.number(json, customerId).append(',');
        customerNo.string(json, number).append(',');
        displayName.string(json, name).append(',');
        json.append("\"profile\":{");
        segment.string(json, customerSegment).append(',');
        status.string(json, customerStatus).append(',');
        tier.string(json, loyaltyTier(customerSegment));
        json.append("},\"lastOrder\":{");
        json.append("\"orderNo\":\"ORD-").append(customerId).append("-202600\",");
        totalAmount.number(json, orderTotal(customerId, 0));
        json.append('}');
        json.append('}');
    }

    private Utf8JsonBuffer appendAddress(Utf8JsonBuffer json, String type, SampleCustomer customer) {
        json.append('{');
        addressType.string(json, type).append(',');
        city.string(json, city(customer)).append(',');
        district.string(json, type.equals("billing") ? "Merkez" : "Operasyon").append(',');
        country.string(json, "TR");
        json.append('}');
        return json;
    }

    private Utf8JsonBuffer appendOrder(Utf8JsonBuffer json, SampleCustomer customer, int index) {
        json.append('{');
        orderNoField(json, customer, index).append(',');
        status.string(json, index == 0 ? "DELIVERED" : "PREPARING").append(',');
        totalAmount.number(json, orderTotal(customer, index)).append(',');
        json.append("\"items\":[");
        json.append('{');
        appendPadded(json.append("\"sku\":\"SKU-"), customer.id() + index, 5).append("\",");
        itemName.string(json, index == 0 ? "Aylık abonelik" : "Ek hizmet paketi").append(',');
        quantity.number(json, index + 1);
        json.append('}');
        json.append("]}");
        return json;
    }

    private static String loyaltyTier(SampleCustomer customer) {
        return loyaltyTier(customer.segment());
    }

    private static String loyaltyTier(String segment) {
        if ("enterprise".equalsIgnoreCase(segment)) {
            return "platinum";
        }
        if ("pilot".equalsIgnoreCase(segment)) {
            return "gold";
        }
        return "standard";
    }

    private static long loyaltyPoints(SampleCustomer customer) {
        return 1_000 + customer.id() * 137;
    }

    private static String riskLevel(SampleCustomer customer) {
        return "passive".equalsIgnoreCase(customer.status()) ? "watch" : "normal";
    }

    private static long riskScore(SampleCustomer customer) {
        return "passive".equalsIgnoreCase(customer.status()) ? 68 : 18 + (customer.id() % 9);
    }

    private static String city(SampleCustomer customer) {
        return switch ((int) (customer.id() % 4)) {
            case 0 -> "İstanbul";
            case 1 -> "Ankara";
            case 2 -> "İzmir";
            default -> "Bursa";
        };
    }

    private static Utf8JsonBuffer orderNoField(Utf8JsonBuffer json, SampleCustomer customer, int index) {
        return json.append("\"orderNo\":\"ORD-").append(customer.id()).append('-').append(202600 + index).append('"');
    }

    private static long orderTotal(SampleCustomer customer, int index) {
        return orderTotal(customer.id(), index);
    }

    private static long orderTotal(long id, int index) {
        return 500 + id * 25 + index * 75;
    }

    private static Utf8JsonBuffer appendPadded(Utf8JsonBuffer json, long value, int width) {
        long magnitude = Math.abs(value);
        // Math.abs(MIN_VALUE) retains its sign and legacy 20-character width.
        int digits = magnitude < 0 ? 20 : 1;
        for (long remaining = magnitude; remaining >= 10; remaining /= 10) digits++;
        for (int i = digits; i < width; i++) json.append('0');
        return json.append(magnitude);
    }
}
