package com.reactor.sample.cache.writer.example;

import com.reactor.rust.cache.config.CacheProperties;
import com.reactor.rust.cache.config.RedisTopology;
import com.reactor.rust.cache.config.RustCacheConfig;
import com.reactor.rust.cache.core.RustCache;
import com.reactor.rust.cache.jdbc.JdbcRepository.GroupVisitor;
import com.reactor.rust.cache.jdbc.JdbcRepository.RowVisitor;
import com.reactor.rust.cache.jdbc.JdbcRepository.ScopedGroup;
import com.reactor.rust.cache.projection.CacheWriterProjectionSettings;
import com.reactor.rust.cache.projection.VersionedJsonProjectionMaterializer;
import com.reactor.rust.cache.projection.VersionedJsonProjectionMaterializer.ProjectionTarget;
import com.reactor.rust.cache.scheduler.ProjectionRefreshResult;
import com.reactor.rust.cache.scheduler.ProjectionRefreshScheduler;
import com.reactor.rust.cache.scheduler.ProjectionWriterApplication;
import com.reactor.rust.cache.versioned.VersionedJsonCacheWriter.SnapshotResult;
import com.reactor.rust.cache.versioned.VersionedJsonSnapshot;
import com.reactor.rust.json.NativeJsonPlan;
import com.reactor.sample.cache.writer.db.PostgresCustomerRepository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;

import static com.reactor.rust.json.NativeJsonPlan.Kind.LONG;
import static com.reactor.rust.json.NativeJsonPlan.Kind.STRING;

/** Separate flat row demonstration, not the nested customer reader's JSON contract. */
public final class FusedFlatSnapshotExample implements ProjectionRefreshScheduler.ProjectionRefresher {
    private static final String ROOT = "sample.writer";
    private final PostgresCustomerRepository repository;
    private final VersionedJsonProjectionMaterializer projections;
    private final NativeJsonPlan plan;
    private final int rowsPerSegment;

    public static void main(String[] args) {
        var properties = CacheProperties.load("rest-sample-cache-writer.properties");
        validateConfiguration(properties);
        ProjectionWriterApplication.runCache(properties, ROOT, PostgresCustomerRepository::fromProperties,
                (repository, cache, loaded) -> new FusedFlatSnapshotExample(repository, cache, loaded));
    }

    FusedFlatSnapshotExample(PostgresCustomerRepository repository, RustCache cache, CacheProperties properties) {
        validateConfiguration(properties);
        if (!cache.supportsOwnedSnapshotPlan()) {
            throw new IllegalStateException("Fused flat example requires owned JSON-plan append capability v1 at startup");
        }
        this.plan = NativeJsonPlan.register(new NativeJsonPlan.Field("id", LONG),
                new NativeJsonPlan.Field("customerNo", STRING), new NativeJsonPlan.Field("fullName", STRING),
                new NativeJsonPlan.Field("segment", STRING), new NativeJsonPlan.Field("status", STRING));
        this.repository = repository;
        this.rowsPerSegment = properties.getInt(ROOT + ".segment-index-limit");
        this.projections = VersionedJsonProjectionMaterializer.builder(cache,
                        CacheWriterProjectionSettings.resolveAll(properties, ROOT),
                        properties.getInt(ROOT + ".snapshot-batch-size"))
                .projection("flat", this::writeFlat).build();
    }

    static void validateConfiguration(CacheProperties properties) {
        if (!properties.getBoolean(ROOT + ".fused-flat.enabled", false)) {
            throw new IllegalArgumentException("Fused flat example is disabled; set sample.writer.fused-flat.enabled=true explicitly");
        }
        if (!"flat".equals(properties.get(ROOT + ".projections").trim())) {
            throw new IllegalArgumentException("Fused flat example requires sample.writer.projections=flat");
        }
        String namespace = properties.get(ROOT + ".namespace");
        if (!namespace.endsWith(".flat-plan-example") || CacheWriterProjectionSettings.resolveAll(properties, ROOT)
                .stream().anyMatch(setting -> !setting.namespace().equals(namespace + ".flat"))) {
            throw new IllegalArgumentException("Fused flat example requires an isolated *.flat-plan-example namespace, without a projection override");
        }
        var config = RustCacheConfig.fromProperties(properties.asProperties());
        if (!config.snapshotBatchEnabled() || config.topology() == RedisTopology.CLUSTER) {
            throw new IllegalArgumentException("Fused flat example requires owned snapshot batches and standalone or Sentinel topology");
        }
    }

    @Override
    public synchronized ProjectionRefreshResult refresh(String projection, String lockName, long lockTtlMillis) {
        return projections.refresh(projection, lockName, lockTtlMillis);
    }

    private SnapshotResult writeFlat(ProjectionTarget projection) throws Exception {
        return projection.writer().refreshSnapshot(projection.ttlMillis(), snapshot -> {
            try (var rows = new RowAdapter(plan, snapshot::putByIdPlan)) {
                repository.forEachRawSegmentStreaming(rowsPerSegment, rows);
            }
        });
    }

    static void appendRow(VersionedJsonSnapshot snapshot, NativeJsonPlan plan, ResultSet row, String segment) throws SQLException {
        try (var rows = new RowAdapter(plan, (id, producer) -> snapshot.putByIdPlan(id, producer))) {
            rows.appendRow(row, segment);
        }
    }

    @FunctionalInterface
    interface RowAppender {
        void append(long id, VersionedJsonSnapshot.PlanPacketProducer producer);
    }

    /** One refresh owns this adapter; borrowed JDBC rows and packet arguments never become fields. */
    static final class RowAdapter implements GroupVisitor<String>, RowVisitor, AutoCloseable,
            VersionedJsonSnapshot.PlanPacketProducer {
        private static final int IDLE = 0, READING = 1, PRODUCING = 2, FILLING = 3,
                FINISHED = 4, CLOSED = 5;
        private final Thread owner = Thread.currentThread();
        private final NativeJsonPlan plan;
        private RowAppender appender;
        private int phase;
        private boolean groupActive;
        private long id;
        // Keep string writes at one call site; slots live only for this refresh.
        private final String[] strings = new String[4];

        RowAdapter(NativeJsonPlan plan, RowAppender appender) {
            this.plan = plan;
            this.appender = Objects.requireNonNull(appender, "appender");
        }

        @Override
        public void accept(ScopedGroup<String> group) throws Exception {
            beginGroup();
            try {
                strings[2] = group.key();
                group.forEachRow(this);
            } finally {
                strings[2] = null;
                groupActive = false;
            }
        }

        void appendRow(ResultSet row, String segment) throws SQLException {
            beginGroup();
            try {
                strings[2] = segment;
                accept(row);
            } finally {
                strings[2] = null;
                groupActive = false;
            }
        }

        private void beginGroup() {
            requirePhase(IDLE);
            if (groupActive) throw new IllegalStateException("Flat row group is already active");
            groupActive = true;
        }

        @Override
        public void accept(ResultSet row) throws SQLException {
            requirePhase(IDLE);
            if (!groupActive) throw new IllegalStateException("Flat row visitor is outside its group");
            phase = READING;
            try {
                id = row.getLong("id");
                if (row.wasNull()) throw new SQLException("Flat customer row requires a non-null id");
                strings[0] = row.getString("customer_no");
                strings[1] = row.getString("full_name");
                strings[3] = row.getString("status");
                phase = PRODUCING;
                appender.append(id, this);
                requirePhase(FINISHED);
            } finally {
                id = 0;
                strings[0] = strings[1] = strings[3] = null;
                phase = IDLE;
            }
        }

        @Override
        public void produce(VersionedJsonSnapshot.PlanPacketConsumer sink) {
            requirePhase(PRODUCING);
            Objects.requireNonNull(sink, "sink");
            phase = FILLING;
            plan.withPacket(id, strings, sink);
            requirePhase(FILLING);
            phase = FINISHED;
        }

        private void requirePhase(int expected) {
            if (Thread.currentThread() != owner || phase != expected) {
                throw new IllegalStateException("Flat row adapter is outside its synchronous owner callback");
            }
        }

        @Override
        public void close() {
            if (Thread.currentThread() == owner && phase == CLOSED) return;
            requirePhase(IDLE);
            if (groupActive) throw new IllegalStateException("Flat row group is still active");
            appender = null;
            strings[2] = null;
            phase = CLOSED;
        }
    }
}
