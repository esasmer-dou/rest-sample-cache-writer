package com.reactor.sample.cache.writer.example;

import com.reactor.rust.cache.config.CacheProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FusedFlatSnapshotConfigurationTest {
    @Test
    void disabledByDefaultBeforeResourcesAreOpened() {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        assertFalse(properties.getBoolean("sample.writer.fused-flat.enabled", false));
        assertThrows(IllegalArgumentException.class, () -> FusedFlatSnapshotExample.validateConfiguration(properties));
    }

    @Test
    void explicitFlatIsolatedNamespaceAndOwnedBatchAreRequired() {
        var values = CacheProperties.load("rest-sample-cache-writer.properties").asProperties();
        values.setProperty("sample.writer.fused-flat.enabled", "true");
        values.setProperty("sample.writer.projections", "flat");
        values.setProperty("sample.writer.namespace", "crm.customer.flat-plan-example");
        assertDoesNotThrow(() -> FusedFlatSnapshotExample.validateConfiguration(CacheProperties.from(values)));
        for (String[] invalid : new String[][]{
                {"sample.writer.projections", "segment"},
                {"sample.writer.namespace", "crm.customer"},
                {"sample.writer.flat.namespace", "crm.customer.detail"},
                {"reactor.cache.redis.snapshot-batch-enabled", "false"},
                {"reactor.cache.redis.topology", "cluster"},
                {"sample.writer.fused-flat.enabled", "maybe"}}) {
            var changed = new java.util.Properties();
            changed.putAll(values);
            changed.setProperty(invalid[0], invalid[1]);
            assertThrows(IllegalArgumentException.class,
                    () -> FusedFlatSnapshotExample.validateConfiguration(CacheProperties.from(changed)), invalid[0]);
        }
    }
}
