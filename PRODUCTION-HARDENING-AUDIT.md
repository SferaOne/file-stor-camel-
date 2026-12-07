# Production hardening changes

Applied:
- checksum verification hook for download flow
- common API protection entry route
- Camel served OpenAPI resource endpoint

Notes:
- checksum route requires FileRouteSupport.verifyChecksum implementation.
- Swagger UI static assets are intentionally not bundled; OpenAPI contract is served by Camel.
