package com.reactor.sample.cache.writer.cache;

import com.reactor.rust.cache.config.CacheProperties;
import com.reactor.rust.cache.core.RustCaches;
import com.reactor.sample.cache.writer.db.PostgresCustomerRepository;
import com.reactor.sample.cache.writer.json.CustomerJsonWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "sample.writer.jdbc.integration", matches = "true")
class CustomerSegmentDirectMaterializerLiveTest {
    @Test
    void cancelledCampaignDoesNotQueryDatabaseOrReplacePublishedVersion() throws Exception {
        assertCancelledBeforeDatabase("campaign");
    }

    @Test
    void cancelledMetadataDoesNotQueryDatabaseOrReplacePublishedVersion() throws Exception {
        assertCancelledBeforeDatabase("meta");
    }

    private static void assertCancelledBeforeDatabase(String name) throws Exception {
        for (boolean batching : new boolean[]{false, true}) {
            var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
            String namespace = "p11-cancel-" + UUID.randomUUID();
            values.setProperty("sample.writer.namespace", namespace);
            values.setProperty("reactor.cache.redis.access-mode", "read-write");
            values.setProperty("reactor.cache.redis.snapshot-batch-enabled", Boolean.toString(batching));
            var properties = CacheProperties.from(values);
            try (var cache = RustCaches.create(values)) {
                var repository = PostgresCustomerRepository.fromProperties(properties);
                var materializer = new CustomerCacheMaterializer(repository, cache, properties);
                // Any premature SQL attempt now fails instead of satisfying the cancellation assertion.
                repository.close();
                String pointer = namespace + ":current";
                cache.setString(pointer, "7|unchanged", 30000);
                var target = new com.reactor.rust.cache.projection.VersionedJsonProjectionMaterializer.ProjectionTarget(
                        name, namespace, 30000, cache.versionedJsonWriter(namespace));
                try {
                    Thread.currentThread().interrupt();
                    assertThrows(InterruptedException.class, () -> {
                        if (name.equals("campaign")) materializer.writeCampaign(target);
                        else materializer.writeMeta(target);
                    });
                    assertTrue(Thread.currentThread().isInterrupted());
                } finally {
                    Thread.interrupted();
                }
                assertEquals("7|unchanged", cache.getString(pointer));
                cache.delete(pointer);
            }
        }
    }

    @Test
    void defaultWriterPublishesNestedCursorResultsWithoutOptIn() {
        var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
        assertFalse(CacheProperties.from(values).getBoolean("sample.writer.direct-segment.enabled", false));
        assertFalse(CacheProperties.from(values).getBoolean("sample.writer.fused-flat.enabled", false));
        String namespace = "p11-default-segment-" + UUID.randomUUID();
        values.setProperty("sample.writer.namespace", namespace);
        values.setProperty("reactor.cache.redis.access-mode", "read-write");
        var properties = CacheProperties.from(values);
        try (var cache = RustCaches.create(values);
             var repository = PostgresCustomerRepository.fromProperties(properties)) {
            var materializer = new CustomerCacheMaterializer(repository, cache, properties);
            String lock = namespace + ".segment.lock";
            var result = materializer.refresh("segment", lock, 30000);
            assertTrue(result.published());
            var json = new CustomerJsonWriter();
            var reader = cache.versionedJsonReader(namespace + ".segment");
            var keys = repository.findSegments();
            assertFalse(keys.isEmpty(), "Fixture must exercise snapshot publication");
            for (String key : keys) {
                assertArrayEquals(json.customerSummaries("segment", key,
                                repository.findCustomersBySegment(key, properties.getInt("sample.writer.segment-index-limit"))),
                        reader.getIndex("segment", key).bytes());
            }
            assertEquals("1|" + result.version(), cache.getString(namespace + ".segment:current"));
            assertNull(cache.getString("lock:" + lock));
        }
    }

    @Test
    void explicitStartupOptInPublishesLegacyNestedBytesViaP01() {
        var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
        String namespace = "p11-segment-" + UUID.randomUUID();
        values.setProperty("sample.writer.namespace", namespace);
        values.setProperty("sample.writer.direct-segment.enabled", "true");
        values.setProperty("reactor.cache.redis.snapshot-batch-enabled", "true");
        values.setProperty("reactor.cache.redis.access-mode", "read-write");
        var properties = CacheProperties.from(values);
        try (var cache = RustCaches.create(values);
             var repository = PostgresCustomerRepository.fromProperties(properties)) {
            var materializer = new CustomerCacheMaterializer(repository, cache, properties);
            cache.resetMetrics();
            String lock = namespace + ".segment.lock";
            var result = materializer.refresh("segment", lock, 30000);
            assertTrue(result.published());
            var json = new CustomerJsonWriter();
            repository.forEachSegment(properties.getInt("sample.writer.segment-index-limit"), (key, rows) ->
                    assertArrayEquals(json.customerSummaries("segment", key, rows),
                            cache.versionedJsonReader(namespace + ".segment").getIndex("segment", key).bytes()));
            assertEquals("1|" + result.version(), cache.getString(namespace + ".segment:current"));
            assertNull(cache.getString("lock:" + lock));
            assertTrue(cache.metricsJson().contains("\"write_calls\":2,"), cache.metricsJson());
        }
    }

    @Test
    void explicitOptInRejectsLegacyCapabilityAtStartupRatherThanFallingBack() {
        var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
        assertFalse(CacheProperties.from(values).getBoolean("sample.writer.direct-segment.enabled", false));
        values.setProperty("sample.writer.direct-segment.enabled", "true");
        values.setProperty("reactor.cache.redis.snapshot-batch-enabled", "false");
        var properties = CacheProperties.from(values);
        try (var cache = RustCaches.create(values);
             var repository = PostgresCustomerRepository.fromProperties(properties)) {
            var error = assertThrows(IllegalStateException.class,
                    () -> new CustomerCacheMaterializer(repository, cache, properties));
            assertTrue(error.getMessage().contains("owned direct snapshot support"));
        }
    }
}
