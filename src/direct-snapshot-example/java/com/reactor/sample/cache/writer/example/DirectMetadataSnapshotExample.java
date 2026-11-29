package com.reactor.sample.cache.writer.example;

import com.reactor.rust.cache.config.CacheProperties;
import com.reactor.rust.cache.config.RedisTopology;
import com.reactor.rust.cache.config.RustCacheConfig;
import com.reactor.rust.cache.core.RustCache;
import com.reactor.rust.cache.projection.CacheWriterProjectionSettings;
import com.reactor.rust.cache.projection.VersionedJsonProjectionMaterializer;
import com.reactor.rust.cache.projection.VersionedJsonProjectionMaterializer.ProjectionTarget;
import com.reactor.rust.cache.scheduler.ProjectionRefreshResult;
import com.reactor.rust.cache.scheduler.ProjectionRefreshScheduler;
import com.reactor.rust.cache.scheduler.ProjectionWriterApplication;
import com.reactor.rust.cache.versioned.VersionedJsonCacheWriter.SnapshotResult;
import com.reactor.sample.cache.writer.db.PostgresCustomerRepository;

import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Instant;

/** Separate opt-in startup: one existing metadata projection, no change to the ordinary writer. */
public final class DirectMetadataSnapshotExample implements ProjectionRefreshScheduler.ProjectionRefresher {
    private static final String ROOT = "sample.writer";
    private static final int SCRATCH_BYTES = 64 * 1024;
    private final PostgresCustomerRepository repository;
    private final VersionedJsonProjectionMaterializer projections;
    private final Clock clock;
    // One scratch for this single-projection instance; refresh serializes access to the buffer.
    private final ByteBuffer scratch;

    public static void main(String[] args) {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        validateConfiguration(properties);
        ProjectionWriterApplication.runCache(properties, ROOT, PostgresCustomerRepository::fromProperties,
                (repository, cache, loaded) -> new DirectMetadataSnapshotExample(repository, cache, loaded, Clock.systemUTC()));
    }

    DirectMetadataSnapshotExample(PostgresCustomerRepository repository, RustCache cache,
            CacheProperties properties, Clock clock) {
        validateConfiguration(properties);
        if (!cache.supportsOwnedSnapshotDirect()) {
            throw new IllegalStateException("Direct metadata requires a matching native library with direct snapshot append support");
        }
        this.repository = repository;
        this.clock = clock;
        this.scratch = ByteBuffer.allocateDirect(SCRATCH_BYTES);
        this.projections = VersionedJsonProjectionMaterializer.builder(cache,
                        CacheWriterProjectionSettings.resolveAll(properties, ROOT),
                        properties.getInt(ROOT + ".snapshot-batch-size"))
                .projection("meta", this::writeMeta).build();
    }

    static void validateConfiguration(CacheProperties properties) {
        if (!properties.getBoolean(ROOT + ".direct-meta.enabled", false)) {
            throw new IllegalArgumentException("Direct metadata example is disabled; explicitly set sample.writer.direct-meta.enabled=true");
        }
        if (!"meta".equals(properties.get(ROOT + ".projections").trim())) {
            throw new IllegalArgumentException("Direct metadata example requires sample.writer.projections=meta");
        }
        var cache = RustCacheConfig.fromProperties(properties.asProperties());
        if (!cache.snapshotBatchEnabled() || cache.topology() == RedisTopology.CLUSTER) {
            throw new IllegalArgumentException("Direct metadata requires snapshot-batch-enabled=true and standalone or Sentinel topology");
        }
    }

    @Override
    public synchronized ProjectionRefreshResult refresh(String projection, String lockName, long lockTtlMillis) {
        return projections.refresh(projection, lockName, lockTtlMillis);
    }

    private SnapshotResult writeMeta(ProjectionTarget projection) throws Exception {
        // Reuse the same single metadata query and Java business values as CustomerCacheMaterializer.
        var metadata = repository.projectionMetadata();
        var value = CustomerMetadataSnapshot.from(metadata.counts(), metadata.counts().total(), Instant.now(clock),
                metadata.segments(), metadata.statuses());
        return projection.writer().refreshSnapshot(projection.ttlMillis(), snapshot ->
                snapshot.putMetaDirect(value, CustomerMetadataSnapshotDirectJsonWriter.INSTANCE, scratch));
    }
}
