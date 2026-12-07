package com.example.filestorage.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "storage")
public record StorageProperties(String apiKey, long maxFileSize, S3 s3, RateLimit rateLimit,
                                Backpressure backpressure) {
    public record S3(String endpoint, String region, String accessKey, String secretKey, boolean useSsl) {
    }

    public record RateLimit(int rps, int burst, int windowSec, int maxRequests) {
    }

    public record Backpressure(int maxConcurrent, int queueSize, int maxWaitSec) {
    }
}
