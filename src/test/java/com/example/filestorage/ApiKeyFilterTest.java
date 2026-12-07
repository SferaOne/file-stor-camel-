package com.example.filestorage;

import com.example.filestorage.api.SecurityFilter;
import com.example.filestorage.config.StorageProperties;
import com.example.filestorage.infrastructure.Backpressure;
import com.example.filestorage.infrastructure.RateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Exercises SecurityFilter directly (API key check, rate limiting, backpressure)
 * instead of just asserting the JDK version, so the security-critical path has
 * real coverage.
 */
class ApiKeyFilterTest {

    private static final String VALID_KEY = "dev-key-change-in-production";

    private RateLimiter rateLimiter;
    private Backpressure backpressure;
    private SecurityFilter filter;

    @BeforeEach
    void setUp() throws InterruptedException {
        StorageProperties props = new StorageProperties(
                VALID_KEY, 52_428_800L,
                new StorageProperties.S3("http://localhost:9000", "us-east-1", "minioadmin", "minioadmin", false),
                new StorageProperties.RateLimit(10, 20, 60, 100),
                new StorageProperties.Backpressure(20, 100, 5));
        rateLimiter = mock(RateLimiter.class);
        backpressure = mock(Backpressure.class);
        when(rateLimiter.allow(anyString())).thenReturn(true);
        when(backpressure.enter()).thenReturn(true);
        filter = new SecurityFilter(props, rateLimiter, backpressure);
    }

    @Test
    void nonApiPathsBypassAllChecks() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/health");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertNotNull(chain.getRequest(), "request should have reached downstream chain");
        verifyNoInteractions(rateLimiter, backpressure);
    }

    @Test
    void missingOrWrongApiKeyIsRejectedWith401() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/files/123");
        req.addHeader("X-API-Key", "wrong-key");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(401, res.getStatus());
        assertNull(chain.getRequest(), "chain must not be invoked on auth failure");
    }

    @Test
    void rateLimitedRequestIsRejectedWith429() throws Exception {
        when(rateLimiter.allow(VALID_KEY)).thenReturn(false);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/files/123");
        req.addHeader("X-API-Key", VALID_KEY);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(429, res.getStatus());
        assertNull(chain.getRequest());
    }

    @Test
    void overloadedServerIsRejectedWith429() throws Exception {
        when(backpressure.enter()).thenReturn(false);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/files/123");
        req.addHeader("X-API-Key", VALID_KEY);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(429, res.getStatus());
        assertNull(chain.getRequest());
    }

    @Test
    void validRequestPassesThroughAndReleasesBackpressureSlot() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/files/123");
        req.addHeader("X-API-Key", VALID_KEY);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertNotNull(chain.getRequest(), "request should have reached downstream chain");
        verify(backpressure).enter();
        verify(backpressure).leave();
    }
}
