package com.example.filestorage.integration;

import com.example.filestorage.domain.Models.*;
import com.example.filestorage.infrastructure.ApiException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.camel.Exchange;
import org.apache.camel.attachment.AttachmentMessage;
import org.apache.camel.attachment.CamelFileDataSource;
import org.apache.camel.support.SynchronizationAdapter;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import jakarta.activation.DataHandler;
import java.io.File;
import java.io.InputStream;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Component("fileRouteSupport")
public class FileRouteSupport {
    private static final long ABSOLUTE_MAX = 52_428_800L;
    private final ObjectMapper json;

    public FileRouteSupport(ObjectMapper json) {
        this.json = json;
    }

    /**
     * Bridges the platform-http multipart attachment into the filePart header
     * expected by prepareUpload. The binding exposes each part as an attachment
     * named after its form field. No-op when the header is already set or no
     * attachment is present (validation then reports the missing file).
     */
    public void prepareMultipartFile(Exchange exchange) {
        if (exchange.getMessage().getHeader("filePart") != null) return;
        AttachmentMessage msg = exchange.getMessage(AttachmentMessage.class);
        DataHandler dh = msg.getAttachment("file");
        if (dh == null) {
            Collection<DataHandler> attachments = msg.getAttachments().values();
            if (attachments.size() == 1) dh = attachments.iterator().next();
        }
        if (dh == null) return;
        String filename = Objects.toString(exchange.getMessage().getHeader(Exchange.FILE_NAME), dh.getName());
        String contentType = exchange.getMessage().getHeader(Exchange.FILE_CONTENT_TYPE, String.class);
        exchange.getMessage().setHeader("filePart", new AttachmentMultipartFile(dh, filename, contentType));
    }

    public void requireUploadBucket(Exchange exchange) {
        Map<String, Object> bucket = first(exchange.getMessage().getHeader("bucketRows"), 400,
                exchange.getMessage().getHeader("bucketName") == null
                        ? "routing failed: no default bucket configured"
                        : "bucket " + exchange.getMessage().getHeader("bucketName") + " does not exist");
        if (Boolean.TRUE.equals(bucket.get("read_only")) || !Boolean.TRUE.equals(bucket.get("is_active"))) {
            throw new ApiException(400, "bucket is not writable");
        }
        exchange.getMessage().setHeader("bucket", bucket);
        exchange.getMessage().setHeader("policyId", bucket.get("policy_id"));
    }

    public void requirePolicy(Exchange exchange) {
        Map<String, Object> policy = first(exchange.getMessage().getHeader("policyRows"), 400, "bucket policy not found");
        exchange.getMessage().setHeader("policy", policy);
    }

    public void prepareUpload(Exchange exchange) throws Exception {
        MultipartFile file = exchange.getMessage().getHeader("filePart", MultipartFile.class);
        if (file == null || file.isEmpty()) throw new ApiException(400, "file is required");
        if (file.getSize() > ABSOLUTE_MAX) throw new ApiException(413, "file exceeds 50MB limit");

        Map<String, Object> bucket = castMap(exchange.getMessage().getHeader("bucket"));
        Map<String, Object> policy = castMap(exchange.getMessage().getHeader("policy"));
        long max = number(policy.getOrDefault("max_object_size", ABSOLUTE_MAX));
        if (file.getSize() > max) throw new ApiException(413, "file exceeds bucket policy limit");

        UUID id = UUID.randomUUID();
        String filename = Optional.ofNullable(file.getOriginalFilename()).orElse("file").replace("/", "_");
        String date = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy/MM/dd"));
        String key = bucket.get("alias") + "/" + date + "/" + id + "_" + filename;
        String checksum;
        try (InputStream hashIn = file.getInputStream()) {
            checksum = sha256(hashIn);
        }
        int days = ((Number) policy.getOrDefault("default_retention_days", 0)).intValue();
        String mode = Objects.toString(policy.get("worm_mode"), "");
        Instant retainUntil = days > 0 ? Instant.now().plus(days, ChronoUnit.DAYS) : null;
        List<String> tags = parseTags(exchange.getMessage().getHeader("tags", String.class));
        String tagsJson = json.writeValueAsString(tags);
        Map<String, Object> worm = new LinkedHashMap<>();
        worm.put("mode", mode);
        worm.put("retention_days", days);
        worm.put("retain_until", retainUntil == null ? "" : retainUntil.toString());
        worm.put("legal_hold", false);
        String wormJson = json.writeValueAsString(worm);

        exchange.getMessage().setHeader("fileId", id);
        exchange.getMessage().setHeader("filename", filename);
        exchange.getMessage().setHeader("contentType", file.getContentType());
        exchange.getMessage().setHeader("fileSize", file.getSize());
        exchange.getMessage().setHeader("checksum", checksum);
        exchange.getMessage().setHeader("bucketId", bucket.get("id"));
        exchange.getMessage().setHeader("s3Bucket", bucket.get("name"));
        exchange.getMessage().setHeader("s3Key", key);
        exchange.getMessage().setHeader("wormMode", mode.isBlank() ? "governance" : mode);
        exchange.getMessage().setHeader("retainUntil", retainUntil);
        exchange.getMessage().setHeader("tagsJson", tagsJson);
        exchange.getMessage().setHeader("wormJson", wormJson);

        InputStream upload = file.getInputStream();
        exchange.getMessage().setBody(upload);
        exchange.getExchangeExtension().addOnCompletion(new SynchronizationAdapter() {
            @Override public void onDone(Exchange ignored) {
                try { upload.close(); } catch (Exception ignoredClose) { }
            }
        });
    }

    public void requireFile(Exchange exchange) {
        Map<String, Object> row = first(exchange.getMessage().getHeader("fileRows"), 404, "file not found");
        exchange.getMessage().setHeader("fileRow", row);
    }

    public void toFileResponse(Exchange exchange) {
        Map<String, Object> row;
        Object body = exchange.getMessage().getBody();
        if (body instanceof List<?>) row = first(body, 404, "file not found");
        else row = castMap(exchange.getMessage().getHeader("fileRow"));
        exchange.getMessage().setBody(mapFile(row));
    }

    public void prepareDownload(Exchange exchange) {
        Map<String, Object> row = first(exchange.getMessage().getHeader("downloadRows"), 404, "file not found");
        exchange.getMessage().setHeader("s3Bucket", row.get("bucket_name"));
        exchange.getMessage().setHeader("s3Key", row.get("s3_key"));
        exchange.getMessage().setHeader("downloadFilename", row.get("filename"));
        exchange.getMessage().setHeader("downloadContentType", row.get("content_type"));
        exchange.getMessage().setHeader("downloadSize", number(row.get("size")));
    }

    /**
     * Streaming checksum verification. The stream is not buffered in memory.
     * SHA-256 is calculated while the client consumes the S3 stream.
     */
    public void verifyChecksum(Exchange exchange) {
        if (!Boolean.TRUE.equals(exchange.getMessage().getHeader("verifyChecksum", Boolean.class))) {
            return;
        }
        InputStream source = exchange.getMessage().getBody(InputStream.class);
        if (source == null) {
            throw new ApiException(500, "S3 download returned no stream");
        }
        String expected = Objects.toString(exchange.getMessage().getHeader("checksum"), "");
        if (expected.isBlank()) {
            Map<String, Object> row = castMap(exchange.getMessage().getHeader("fileRow"));
            expected = Objects.toString(row.get("checksum"), "");
        }
        exchange.getMessage().setBody(new ChecksumInputStream(source, expected));
    }

    public void toDownload(Exchange exchange) {
        InputStream stream = exchange.getMessage().getBody(InputStream.class);
        if (stream == null) throw new ApiException(500, "S3 download returned no stream");
        exchange.getMessage().setBody(new Download(stream,
                Objects.toString(exchange.getMessage().getHeader("downloadContentType"), "application/octet-stream"),
                ((Number) exchange.getMessage().getHeader("downloadSize")).longValue(),
                Objects.toString(exchange.getMessage().getHeader("downloadFilename"), "file")));
    }

    /**
     * Maps the Download workflow result onto the HTTP response: the S3 stream
     * becomes the response body and metadata becomes response headers.
     */
    public void writeDownloadResponse(Exchange exchange) {
        Download d = exchange.getMessage().getBody(Download.class);
        if (d == null || d.stream() == null) throw new ApiException(500, "S3 download returned no stream");
        exchange.getMessage().setHeader("Content-Type", d.contentType());
        exchange.getMessage().setHeader("Content-Disposition", "attachment; filename=\"" + d.filename() + "\"");
        exchange.getMessage().setHeader("Content-Length", d.size());
        exchange.getMessage().setBody(d.stream());
    }

    public void validateDelete(Exchange exchange) {
        Map<String, Object> row = first(exchange.getMessage().getHeader("fileRows"), 404, "file not found");
        checkWorm(Objects.toString(row.get("worm_policy"), "{}"));
    }

    public void prepareLegalHold(Exchange exchange) {
        Map<String, Object> row = first(exchange.getMessage().getHeader("fileRows"), 404, "file not found");
        try {
            if (!json.readTree(Objects.toString(row.get("worm_policy"), "{}"))
                    .path("mode").asText("").equals("governance")) {
                throw new ApiException(403, "legal hold only available in governance mode");
            }
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(500, "invalid WORM policy metadata");
        }
        exchange.getMessage().setHeader("s3Bucket", row.get("bucket_name"));
        exchange.getMessage().setHeader("s3Key", row.get("s3_key"));
    }

    public void legalHoldResponse(Exchange exchange) {
        boolean hold = Boolean.TRUE.equals(exchange.getMessage().getHeader("hold", Boolean.class));
        exchange.getMessage().setBody(Map.of("legal_hold", hold));
    }

    public void rememberCaught(Exchange exchange) {
        exchange.setProperty("originalFailure", exchange.getProperty(Exchange.EXCEPTION_CAUGHT, Throwable.class));
    }

    public void rethrowCaught(Exchange exchange) throws Exception {
        Throwable t = exchange.getProperty("originalFailure", Throwable.class);
        if (t == null) t = exchange.getProperty(Exchange.EXCEPTION_CAUGHT, Throwable.class);
        if (t instanceof Exception e) throw e;
        if (t instanceof Error e) throw e;
        if (t == null) throw new RuntimeException("route failed");
        throw new RuntimeException(t);
    }

    private void checkWorm(String wp) {
        try {
            var node = json.readTree(wp);
            if (node.path("legal_hold").asBoolean(false))
                throw new ApiException(403, "WORM policy violation: legal hold active");
            String until = node.path("retain_until").asText("");
            if (!until.isBlank() && Instant.parse(until).isAfter(Instant.now()))
                throw new ApiException(403, "WORM policy violation: retention active");
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(500, "invalid WORM policy metadata");
        }
    }

    private FileResponse mapFile(Map<String, Object> r) {
        try {
            var node = json.readTree(Objects.toString(r.get("worm_policy"), "{}"));
            List<String> tags = json.readValue(Objects.toString(r.get("tags"), "[]"), new TypeReference<>() {});
            String untilText = node.path("retain_until").asText("");
            Instant until = untilText.isBlank() ? null : Instant.parse(untilText);
            return new FileResponse(toUuid(r.get("uuid")), Objects.toString(r.get("filename"), null),
                    Objects.toString(r.get("content_type"), null), number(r.get("size")),
                    Objects.toString(r.get("checksum"), null), Objects.toString(r.get("status"), null),
                    Objects.toString(r.get("entity_type"), null), Objects.toString(r.get("entity_id"), null), tags,
                    new Worm(node.path("mode").asText(""), node.path("retention_days").asInt(0), until,
                            node.path("legal_hold").asBoolean(false)),
                    toInstant(r.get("created_at")), Objects.toString(r.get("bucket_id"), null));
        } catch (Exception e) {
            if (e instanceof ApiException api) throw api;
            throw new ApiException(500, "failed to read file record");
        }
    }

    private static List<String> parseTags(String tags) {
        if (tags == null || tags.isBlank()) return List.of();
        return Arrays.stream(tags.split(",")).map(String::trim).filter(t -> !t.isEmpty()).toList();
    }

    private static final class AttachmentMultipartFile implements MultipartFile {
        private final DataHandler handler;
        private final String originalFilename;
        private final String contentType;

        private AttachmentMultipartFile(DataHandler handler, String originalFilename, String contentType) {
            this.handler = handler;
            this.originalFilename = originalFilename;
            this.contentType = contentType;
        }

        @Override public String getName() { return handler.getName(); }
        @Override public String getOriginalFilename() { return originalFilename; }
        @Override public String getContentType() { return contentType != null ? contentType : handler.getContentType(); }
        @Override public boolean isEmpty() { return getSize() == 0; }
        @Override public long getSize() {
            if (handler.getDataSource() instanceof CamelFileDataSource fds) return fds.getFile().length();
            return 0;
        }
        @Override public byte[] getBytes() throws java.io.IOException { return handler.getInputStream().readAllBytes(); }
        @Override public InputStream getInputStream() throws java.io.IOException { return handler.getInputStream(); }
        @Override public void transferTo(File dest) throws java.io.IOException {
            try (InputStream in = handler.getInputStream()) {
                java.nio.file.Files.copy(in, dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static final class ChecksumInputStream extends java.io.FilterInputStream {
        private final MessageDigest digest;
        private final String expected;
        private boolean verified;

        private ChecksumInputStream(InputStream in, String expected) {
            super(in);
            try { this.digest = MessageDigest.getInstance("SHA-256"); }
            catch (Exception e) { throw new IllegalStateException(e); }
            this.expected = expected;
        }

        @Override
        public int read() throws java.io.IOException {
            int value = super.read();
            if (value >= 0) digest.update((byte)value);
            else verify();
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) throws java.io.IOException {
            int count = super.read(b, off, len);
            if (count > 0) digest.update(b, off, count);
            else if (count == -1) verify();
            return count;
        }

        private void verify() throws java.io.IOException {
            if (verified) return;
            verified = true;
            if (!expected.isBlank()) {
                String actual = HexFormat.of().formatHex(digest.digest());
                if (!actual.equalsIgnoreCase(expected)) {
                    throw new java.io.IOException("SHA-256 checksum mismatch");
                }
            }
        }
    }

    private static String sha256(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        in.transferTo(new java.io.OutputStream() {
            @Override public void write(int b) { md.update((byte) b); }
            @Override public void write(byte[] b, int o, int l) { md.update(b, o, l); }
        });
        return HexFormat.of().formatHex(md.digest());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> first(Object value, int status, String message) {
        if (!(value instanceof List<?> list) || list.isEmpty()) throw new ApiException(status, message);
        return (Map<String, Object>) list.getFirst();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> castMap(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new ApiException(500, "integration state is invalid");
        return (Map<String, Object>) value;
    }

    static long number(Object v) { return v == null ? 0 : ((Number) v).longValue(); }
    static UUID toUuid(Object v) { return v instanceof UUID u ? u : UUID.fromString(String.valueOf(v)); }
    static Instant toInstant(Object v) {
        if (v == null) return null;
        if (v instanceof Instant i) return i;
        if (v instanceof Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        if (v instanceof LocalDateTime l) return l.toInstant(ZoneOffset.UTC);
        return Instant.parse(String.valueOf(v));
    }
}
