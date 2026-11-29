package com.reactor.sample.cache.writer.example;

import com.reactor.rust.cache.config.CacheProperties;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class DirectMetadataSnapshotConfigurationTest {
    @Test
    void disabledIsTheDefaultAndFailsBeforeAnyDatabaseOrNativeResourceIsOpened() {
        var values = new Properties();
        var failure = assertThrows(IllegalArgumentException.class,
                () -> DirectMetadataSnapshotExample.validateConfiguration(CacheProperties.from(values)));
        assertTrue(failure.getMessage().contains("disabled"));
        assertFalse(CacheProperties.load("rest-sample-cache-writer.properties")
                .getBoolean("sample.writer.direct-meta.enabled"));
    }

    @Test
    void explicitSingleMetaAndNativeBatchSelectionIsAccepted() {
        assertDoesNotThrow(() -> DirectMetadataSnapshotExample.validateConfiguration(CacheProperties.from(enabled())));
    }

    @Test
    void ordinaryProjectionSetAndLegacyBatchSelectionAreNotSilentlyRewritten() {
        var values = enabled();
        values.setProperty("sample.writer.projections", "detail,segment,status,campaign,meta");
        assertThrows(IllegalArgumentException.class,
                () -> DirectMetadataSnapshotExample.validateConfiguration(CacheProperties.from(values)));
        values.setProperty("sample.writer.projections", "meta");
        values.setProperty("reactor.cache.redis.snapshot-batch-enabled", "false");
        assertThrows(IllegalArgumentException.class,
                () -> DirectMetadataSnapshotExample.validateConfiguration(CacheProperties.from(values)));
    }

    @Test
    void clusterAndMalformedOptInAreRejectedWithoutFallback() {
        var values = enabled();
        values.setProperty("reactor.cache.redis.topology", "cluster");
        values.setProperty("reactor.cache.redis.nodes", "127.0.0.1:6379");
        assertThrows(IllegalArgumentException.class,
                () -> DirectMetadataSnapshotExample.validateConfiguration(CacheProperties.from(values)));
        values.setProperty("reactor.cache.redis.topology", "standalone");
        values.setProperty("sample.writer.direct-meta.enabled", "perhaps");
        assertThrows(IllegalArgumentException.class,
                () -> DirectMetadataSnapshotExample.validateConfiguration(CacheProperties.from(values)));
    }

    private static Properties enabled() {
        var values = new Properties();
        values.setProperty("sample.writer.direct-meta.enabled", "true");
        values.setProperty("sample.writer.projections", "meta");
        values.setProperty("reactor.cache.redis.snapshot-batch-enabled", "true");
        return values;
    }
}
