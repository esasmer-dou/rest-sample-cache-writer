package com.reactor.sample.cache.writer.example;

import com.reactor.rust.annotations.GenerateDirectJsonWriter;
import com.reactor.sample.model.customer.CustomerCounts;

import java.time.Instant;
import java.util.List;

/** Field order and values deliberately match CustomerJsonWriter.meta, not a new wire model. */
@GenerateDirectJsonWriter
public record CustomerMetadataSnapshot(
        int total,
        int active,
        int passive,
        int versionRows,
        String generatedAt,
        List<String> segments,
        List<String> statuses,
        List<String> availableLookups) {

    private static final List<String> LOOKUPS = List.of(
            "by-id", "by-customer-no", "by-segment", "by-status", "campaign-candidates");

    public static CustomerMetadataSnapshot from(CustomerCounts counts, int versionRows, Instant generatedAt,
            List<String> segments, List<String> statuses) {
        return new CustomerMetadataSnapshot(counts.total(), counts.active(), counts.passive(), versionRows,
                generatedAt.toString(), segments.stream().map(CustomerMetadataSnapshot::legacyText).toList(),
                statuses.stream().map(CustomerMetadataSnapshot::legacyText).toList(), LOOKUPS);
    }

    private static String legacyText(String value) {
        if (value == null) return "";
        // Utf8JsonWriter quotes null as empty and replaces unpaired UTF-16 surrogates with '?'.
        // Normalize only these legacy differences before the existing generated writer runs.
        StringBuilder repaired = null;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch) && i + 1 < value.length()
                    && Character.isLowSurrogate(value.charAt(i + 1))) {
                if (repaired != null) repaired.append(ch).append(value.charAt(i + 1));
                i++;
            } else if (Character.isSurrogate(ch)) {
                if (repaired == null) repaired = new StringBuilder(value.length()).append(value, 0, i);
                repaired.append('?');
            } else if (repaired != null) {
                repaired.append(ch);
            }
        }
        return repaired == null ? value : repaired.toString();
    }
}
