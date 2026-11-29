package com.reactor.sample.cache.writer.example;

import com.reactor.rust.cache.config.CacheProperties;
import com.reactor.rust.cache.core.RustCaches;
import com.reactor.sample.cache.writer.db.PostgresCustomerRepository;
import com.reactor.sample.cache.writer.json.CustomerJsonWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "sample.writer.jdbc.integration", matches = "true")
class DirectMetadataSnapshotLiveTest {
    @Test
    void realMetadataQueryPublishesTheLegacyBytesWithItsFencedPointerAndReleasesTheLease() {
        var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
        String namespace = "direct-meta-" + UUID.randomUUID();
        values.setProperty("sample.writer.direct-meta.enabled", "true");
        values.setProperty("sample.writer.projections", "meta");
        values.setProperty("sample.writer.namespace", namespace);
        values.setProperty("reactor.cache.redis.snapshot-batch-enabled", "true");
        var properties = CacheProperties.from(values);
        var readerValues = properties.asProperties();
        readerValues.setProperty("reactor.cache.redis.access-mode", "read-only");
        Instant time = Instant.parse("2026-11-01T01:02:03.123456Z");
        try (var cache = RustCaches.create(values);
             var reader = RustCaches.create(readerValues);
             var repository = PostgresCustomerRepository.fromProperties(properties)) {
            var metadata = repository.projectionMetadata();
            byte[] expected = new CustomerJsonWriter().meta(metadata.counts(), metadata.counts().total(), time,
                    metadata.segments(), metadata.statuses());
            var example = new DirectMetadataSnapshotExample(repository, cache, properties, Clock.fixed(time, ZoneOffset.UTC));
            String lock = namespace + ".meta.refresh";
            var result = example.refresh("meta", lock, 30000);
            assertTrue(result.published());
            assertEquals(2, result.writtenKeys());
            String prefix = namespace + ".meta";
            assertArrayEquals(expected, reader.getBytes(prefix + ":v:" + result.version() + ":meta"));
            assertTrue(reader.getString(prefix + ":current").endsWith("|" + result.version()));
            assertTrue(reader.ttlMillis(prefix + ":current") > 0);
            assertTrue(reader.ttlMillis(prefix + ":v:" + result.version() + ":meta") > 0);
            assertNull(reader.getString("lock:" + lock));
        }
    }
}
