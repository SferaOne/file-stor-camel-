# Camel API and resilience migration

- REST moved to Camel platform-http routes.
- File upload transition UPLOADING -> READY added.
- Added circuit breaker dependency for external calls.
- Existing rate limiter and backpressure remain infrastructure policies.
