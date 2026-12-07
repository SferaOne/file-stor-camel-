package com.example.filestorage.config;

import io.minio.MinioClient;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class Config {
    @Bean
    MinioClient minioClient(StorageProperties p) {
        // storage.s3.endpoint may or may not already include a scheme; normalize it so that
        // storage.s3.use-ssl actually controls http vs https instead of being silently ignored.
        String hostAndPort = p.s3().endpoint().replaceFirst("^https?://", "");
        String scheme = p.s3().useSsl() ? "https://" : "http://";
        return MinioClient.builder().endpoint(scheme + hostAndPort).credentials(p.s3().accessKey(), p.s3().secretKey()).region(p.s3().region()).build();
    }
}
