package com.example.filestorage.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class Models {
    private Models() {
    }

    public record Download(java.io.InputStream stream, String contentType, long size, String filename) {
    }

    public record FileResponse(UUID uuid, String filename, String contentType, long size, String checksum,
                               String status,
                               String entityType, String entityId, List<String> tags, Worm worm, Instant createdAt,
                               String bucketId) {
    }

    public record Worm(String mode, int retentionDays, Instant retainUntil, boolean legalHold) {
    }

    public record Bucket(String id, String name, String alias, String policyId, String endpoint, String region,
                         long currentSize, long objectCount, Instant lastFullAt, int priority, boolean readOnly,
                         Instant createdAt, boolean active) {
    }

    public record CreateBucket(String name, String alias, String policyId, String region) {
    }

    public record MigrationRequest(String targetBucketId, boolean dryRun) {
    }

    public record MigrationReport(int totalFiles, int migratedFiles, int failedFiles, long migratedBytes,
                                  List<MigrationError> errors) {
    }

    public record MigrationError(UUID fileUuid, String error) {
    }

    public record RotationRecommendation(String bucketId, double currentUsagePercent, String action, String reason) {
    }

    public record RotationPlan(List<RotationRecommendation> recommendations) {
    }

    public record DeleteRequest(String reason) {
    }

    public record LegalHoldRequest(boolean hold) {
    }
}
