package com.example.filestorage.integration;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * Loads static resources (OpenAPI contract, Swagger UI page) from the classpath
 * so they can be served by Camel platform-http routes.
 */
@Component("swaggerResources")
public class SwaggerResources {

    public String openapiYaml() {
        return read("camel/openapi/rest-api.yaml");
    }

    public String swaggerUiHtml() {
        return read("camel/swagger/index.html");
    }

    private String read(String path) {
        try (var in = new ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load classpath resource: " + path, e);
        }
    }
}
