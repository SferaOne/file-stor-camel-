package com.example.filestorage.integration;

import com.example.filestorage.infrastructure.ApiException;
import io.minio.*;
import io.minio.messages.Retention;
import io.minio.messages.RetentionMode;
import org.apache.camel.Exchange;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * Thin infrastructure bridge for MinIO capabilities that Camel MinIO 4.18 does not expose
 * as producer operations (bucket object-lock creation, object retention and legal hold).
 * It is only invoked from camel/storage/s3.yaml; workflows never call MinioClient directly.
 */
@Component("s3AdvancedAdapter")
public class S3AdvancedAdapter {
    private final MinioClient client;
    public S3AdvancedAdapter(MinioClient client) { this.client = client; }

    public void ensureBucket(Exchange exchange) throws Exception {
        String bucket = exchange.getMessage().getHeader("bucketName", String.class);
        boolean worm = Boolean.TRUE.equals(exchange.getMessage().getHeader("wormBucket", Boolean.class));
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).objectLock(worm).build());
        }
    }

    public void putWithRetention(Exchange exchange) throws Exception {
        String bucket = exchange.getMessage().getHeader("s3Bucket", String.class);
        String key = exchange.getMessage().getHeader("s3Key", String.class);
        long size = ((Number) exchange.getMessage().getHeader("fileSize")).longValue();
        String contentType = exchange.getMessage().getHeader("contentType", String.class);
        Instant retain = exchange.getMessage().getHeader("retainUntil", Instant.class);
        String mode = exchange.getMessage().getHeader("wormMode", String.class);
        InputStream in = exchange.getMessage().getBody(InputStream.class);
        PutObjectArgs.Builder args = PutObjectArgs.builder().bucket(bucket).object(key).stream(in, size, -1).contentType(contentType);
        args.retention(new Retention(RetentionMode.valueOf(mode.toUpperCase()), retain.atZone(ZoneOffset.UTC)));
        client.putObject(args.build());
    }

    public void legalHold(Exchange exchange) {
        String bucket = exchange.getMessage().getHeader("s3Bucket", String.class);
        String key = exchange.getMessage().getHeader("s3Key", String.class);
        boolean hold = Boolean.TRUE.equals(exchange.getMessage().getHeader("hold", Boolean.class));
        try {
            if (hold) client.enableObjectLegalHold(EnableObjectLegalHoldArgs.builder().bucket(bucket).object(key).build());
            else client.disableObjectLegalHold(DisableObjectLegalHoldArgs.builder().bucket(bucket).object(key).build());
        } catch (Exception e) {
            throw new ApiException(500, "S3 legal hold failed");
        }
    }
}
