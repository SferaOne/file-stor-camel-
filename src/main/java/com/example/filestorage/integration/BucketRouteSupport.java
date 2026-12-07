package com.example.filestorage.integration;

import com.example.filestorage.domain.Models.*;
import com.example.filestorage.infrastructure.ApiException;
import org.apache.camel.Exchange;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Component("bucketRouteSupport")
public class BucketRouteSupport {
    public void toBucketList(Exchange exchange) {
        List<?> rows = exchange.getMessage().getBody(List.class);
        List<Bucket> result = new ArrayList<>();
        if (rows != null) for (Object row : rows) result.add(map(FileRouteSupport.castMap(row)));
        exchange.getMessage().setBody(result);
    }

    public void validateCreate(Exchange exchange) {
        CreateBucket c = exchange.getMessage().getBody(CreateBucket.class);
        if (c == null || c.name() == null || c.alias() == null || c.policyId() == null)
            throw new ApiException(400, "name, alias and policy_id are required");
        exchange.getMessage().setHeader("bucketName", c.name());
        exchange.getMessage().setHeader("bucketAlias", c.alias());
        exchange.getMessage().setHeader("policyId", c.policyId());
        exchange.getMessage().setHeader("region", c.region() == null ? "us-east-1" : c.region());
        // priority=0 is reserved for the single default bucket; new buckets start at 100.
        exchange.getMessage().setHeader("priority", 100);
    }

    public void prepareCreateFromPolicy(Exchange exchange) {
        Map<String, Object> policy = FileRouteSupport.first(exchange.getMessage().getHeader("policyRows"), 400, "bucket policy not found");
        String mode = Objects.toString(policy.get("worm_mode"), "");
        exchange.getMessage().setHeader("wormBucket", "compliance".equals(mode) || "governance".equals(mode));
        exchange.getMessage().setHeader("newBucketId", "b-" + UUID.randomUUID());
    }

    public void toCreatedBucket(Exchange exchange) {
        Map<String, Object> row = FileRouteSupport.first(exchange.getMessage().getBody(), 500, "created bucket not found");
        exchange.getMessage().setBody(map(row));
    }

    public void validateMigration(Exchange exchange) {
        MigrationRequest req = exchange.getMessage().getBody(MigrationRequest.class);
        String source = exchange.getMessage().getHeader("sourceBucketId", String.class);
        if (req == null || req.targetBucketId() == null) throw new ApiException(400, "target_bucket_id is required");
        if (req.targetBucketId().equals(source)) throw new ApiException(400, "source and target buckets must differ");
        exchange.getMessage().setHeader("targetBucketId", req.targetBucketId());
        exchange.getMessage().setHeader("dryRun", req.dryRun());
    }

    public void prepareMigration(Exchange exchange) {
        Map<String, Object> source = FileRouteSupport.first(exchange.getMessage().getHeader("sourceRows"), 404, "bucket not found");
        Map<String, Object> target = FileRouteSupport.first(exchange.getMessage().getHeader("targetRows"), 404, "bucket not found");
        List<?> files = Optional.ofNullable(exchange.getMessage().getHeader("migrationFiles", List.class)).orElse(List.of());
        exchange.getMessage().setHeader("sourceBucketName", source.get("name"));
        exchange.getMessage().setHeader("targetBucketName", target.get("name"));
        MigrationAccumulator acc = new MigrationAccumulator(files.size());
        exchange.setProperty("migrationAccumulator", acc);
        if (Boolean.TRUE.equals(exchange.getMessage().getHeader("dryRun", Boolean.class))) {
            exchange.getMessage().setBody(new MigrationReport(files.size(), 0, 0, 0, List.of()));
            exchange.setProperty("migrationDryRun", true);
        } else {
            exchange.getMessage().setBody(files);
            exchange.setProperty("migrationDryRun", false);
        }
    }

    public void prepareMigrationItem(Exchange exchange) {
        Map<String, Object> f = FileRouteSupport.castMap(exchange.getMessage().getBody());
        exchange.getMessage().setHeader("fileId", f.get("uuid"));
        exchange.getMessage().setHeader("s3Key", f.get("s3_key"));
        exchange.getMessage().setHeader("fileSize", FileRouteSupport.number(f.get("size")));
        exchange.getMessage().setHeader("s3Bucket", exchange.getMessage().getHeader("sourceBucketName"));
        exchange.getMessage().setHeader("s3DestinationBucket", exchange.getMessage().getHeader("targetBucketName"));
        exchange.getMessage().setHeader("s3DestinationKey", f.get("s3_key"));
    }

    public void migrationSucceeded(Exchange exchange) {
        MigrationAccumulator acc = exchange.getProperty("migrationAccumulator", MigrationAccumulator.class);
        acc.success(((Number) exchange.getMessage().getHeader("fileSize")).longValue());
    }

    public void migrationFailed(Exchange exchange) {
        MigrationAccumulator acc = exchange.getProperty("migrationAccumulator", MigrationAccumulator.class);
        Throwable t = exchange.getProperty(Exchange.EXCEPTION_CAUGHT, Throwable.class);
        acc.failure(FileRouteSupport.toUuid(exchange.getMessage().getHeader("fileId")), t == null ? "migration failed" : t.getMessage());
    }

    public void migrationReport(Exchange exchange) {
        if (Boolean.TRUE.equals(exchange.getProperty("migrationDryRun", Boolean.class))) return;
        MigrationAccumulator acc = exchange.getProperty("migrationAccumulator", MigrationAccumulator.class);
        exchange.getMessage().setBody(acc.report());
    }

    public void rotationPlan(Exchange exchange) {
        List<?> rows = exchange.getMessage().getBody(List.class);
        List<RotationRecommendation> rec = new ArrayList<>();
        if (rows != null) for (Object obj : rows) {
            Map<String, Object> b = FileRouteSupport.castMap(obj);
            long max = FileRouteSupport.number(b.get("max_size"));
            long size = FileRouteSupport.number(b.get("current_size"));
            double pct = max > 0 ? 100d * size / max : 0;
            if (pct > 85) rec.add(new RotationRecommendation(Objects.toString(b.get("id"), null), pct,
                    "migrate_to_new", "Bucket " + b.get("name") + " is " + String.format("%.0f", pct) + "% full"));
        }
        exchange.getMessage().setBody(new RotationPlan(rec));
    }

    private Bucket map(Map<String, Object> r) {
        return new Bucket(Objects.toString(r.get("id"), null), Objects.toString(r.get("name"), null),
                Objects.toString(r.get("alias"), null), Objects.toString(r.get("policy_id"), null),
                Objects.toString(r.get("endpoint"), null), Objects.toString(r.get("region"), null),
                FileRouteSupport.number(r.get("current_size")), FileRouteSupport.number(r.get("object_count")),
                instant(r.get("last_full_at")), ((Number) r.getOrDefault("priority", 0)).intValue(),
                Boolean.TRUE.equals(r.get("read_only")), instant(r.get("created_at")), Boolean.TRUE.equals(r.get("is_active")));
    }

    private Instant instant(Object v) {
        if (v == null) return null;
        if (v instanceof Instant i) return i;
        if (v instanceof Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        if (v instanceof LocalDateTime l) return l.toInstant(ZoneOffset.UTC);
        return Instant.parse(String.valueOf(v));
    }

    public static final class MigrationAccumulator {
        private final int total;
        private int migrated;
        private long bytes;
        private final List<MigrationError> errors = new ArrayList<>();
        public MigrationAccumulator(int total) { this.total = total; }
        public synchronized void success(long size) { migrated++; bytes += size; }
        public synchronized void failure(UUID id, String error) { errors.add(new MigrationError(id, error)); }
        public synchronized MigrationReport report() { return new MigrationReport(total, migrated, errors.size(), bytes, List.copyOf(errors)); }
    }
}
