package com.reactor.sample.cache.writer.cache;

import com.reactor.rust.cache.core.RustCache;
import com.reactor.rust.cache.config.CacheProperties;
import com.reactor.rust.cache.projection.GenerateProjectionRegistry;
import com.reactor.rust.cache.projection.VersionedJsonProjectionMaterializer;
import com.reactor.rust.cache.projection.VersionedJsonProjectionMaterializer.ProjectionTarget;
import com.reactor.rust.cache.scheduler.ProjectionRefreshResult;
import com.reactor.rust.cache.scheduler.ProjectionRefreshScheduler;
import com.reactor.rust.cache.versioned.VersionedJsonCacheWriter.SnapshotResult;
import com.reactor.rust.cache.jdbc.JdbcRepository.ScopedGroup;
import com.reactor.rust.json.DirectJsonWriter;
import com.reactor.sample.cache.writer.db.PostgresCustomerRepository;
import com.reactor.sample.cache.writer.json.CustomerJsonWriter;
import com.reactor.sample.model.customer.SampleCustomer;
import com.reactor.sample.model.cache.CustomerProjection;

import java.time.Instant;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@GenerateProjectionRegistry(CustomerProjection.class)
public final class CustomerCacheMaterializer implements ProjectionRefreshScheduler.ProjectionRefresher {

    private final PostgresCustomerRepository repository;
    private final CustomerJsonWriter jsonWriter;
    private final VersionedJsonProjectionMaterializer projections;
    private final int pageSize;
    private final int segmentIndexLimit;
    private final int statusIndexLimit;
    private final int campaignCandidateLimit;
    private final DirectSegmentOutput directSegment;

    public CustomerCacheMaterializer(
            PostgresCustomerRepository repository,
            RustCache cache,
            CacheProperties properties) {
        this.repository = repository;
        this.jsonWriter = new CustomerJsonWriter();
        this.pageSize = properties.getInt("sample.writer.page-size");
        this.segmentIndexLimit = properties.getInt("sample.writer.segment-index-limit");
        this.statusIndexLimit = properties.getInt("sample.writer.status-index-limit");
        this.campaignCandidateLimit = properties.getInt("sample.writer.campaign-candidate-limit");
        // Startup-only opt-in; legacy projections allocate no direct scratch buffer.
        if (properties.getBoolean("sample.writer.direct-segment.enabled", false)) {
            if (!cache.supportsOwnedSnapshotDirect())
                throw new IllegalStateException("Direct segment projection requires owned direct snapshot support");
            this.directSegment = new DirectSegmentOutput(jsonWriter.segmentEncoder(),
                    ByteBuffer.allocateDirect(CustomerJsonWriter.MAX_SEGMENT_JSON_BYTES), new AtomicBoolean());
        } else {
            this.directSegment = null;
        }
        this.projections = CustomerCacheMaterializerProjectionRegistry.create(
                this,
                cache,
                properties,
                "sample.writer");
    }

    public List<String> projectionNames() {
        return List.copyOf(projections.projectionNames());
    }

    @Override
    public ProjectionRefreshResult refresh(String projectionName, String lockName, long lockTtlMillis) {
        return projections.refresh(projectionName, lockName, lockTtlMillis);
    }

    SnapshotResult writeDetail(ProjectionTarget projection) throws Exception {
        return projection.writer().refreshSnapshot(projection.ttlMillis(), snapshot -> {
            var encodeDetail = jsonWriter.detailEncoder();
            repository.forEachCustomerPage(pageSize, page -> {
                for (SampleCustomer customer : page) {
                    byte[] detail = encodeDetail.apply(customer);
                    snapshot.putById(customer.id(), detail);
                    snapshot.putIndex("customer-no", customer.customerNo(), detail);
                }
            });
        });
    }

    SnapshotResult writeSegment(ProjectionTarget projection) throws Exception {
        if (directSegment != null) {
            // Do not queue overlapping refreshes behind the single bounded scratch owner.
            if (!directSegment.inUse().compareAndSet(false, true))
                throw new IllegalStateException("Direct segment refresh is already in progress");
            try {
                return projection.writer().refreshSnapshot(projection.ttlMillis(), snapshot -> {
                    repository.forEachRawSegment(segmentIndexLimit, group ->
                            snapshot.putIndexDirect("segment", group.key(), group,
                                    directSegment.encoder(), directSegment.scratch()));
                    if (Thread.currentThread().isInterrupted())
                        throw new InterruptedException("Segment projection cancelled before publish");
                });
            } finally {
                directSegment.inUse().set(false);
            }
        }
        return projection.writer().refreshSnapshot(projection.ttlMillis(), snapshot -> {
            var encode = jsonWriter.summaryEncoder("segment");
            repository.forEachRawSegment(segmentIndexLimit, group ->
                snapshot.putIndex("segment", group.key(), encode.apply(group)));
        });
    }

    private record DirectSegmentOutput(DirectJsonWriter<ScopedGroup<String>> encoder,
            ByteBuffer scratch, AtomicBoolean inUse) {}

    SnapshotResult writeStatus(ProjectionTarget projection) throws Exception {
        return projection.writer().refreshSnapshot(projection.ttlMillis(), snapshot -> {
            var encode = jsonWriter.summaryEncoder("status");
            repository.forEachRawStatus(statusIndexLimit, group ->
                snapshot.putIndex("status", group.key(), encode.apply(group)));
        });
    }

    SnapshotResult writeCampaign(ProjectionTarget projection) throws Exception {
        return projection.writer().refreshSnapshot(projection.ttlMillis(), snapshot -> {
            byte[][] result = new byte[1][];
            repository.forEachRawRetentionCampaign(campaignCandidateLimit,
                    group -> result[0] = jsonWriter.encodeCampaignGroup(group));
            // Only a successful empty SELECT uses the fallback. JDBC has closed before Redis I/O.
            snapshot.putIndex("campaign", "retention", result[0] != null ? result[0]
                    : jsonWriter.campaignCandidates("retention", List.of()));
        });
    }

    SnapshotResult writeMeta(ProjectionTarget projection) throws Exception {
        return projection.writer().refreshSnapshot(projection.ttlMillis(), snapshot -> {
            var metadata = repository.projectionMetadata();
            snapshot.putMeta(jsonWriter.meta(metadata.counts(), metadata.counts().total(), Instant.now(),
                    metadata.segments(), metadata.statuses()));
        });
    }

}
