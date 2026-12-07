# Camel architecture

The original behaviour is preserved, but orchestration is no longer implemented by `FileService`, `BucketService` or `S3Storage`.

## Layers

* `api/*Controller` — HTTP adapter only; delegates to `direct:*` use-case routes.
* `camel/file` and `camel/bucket` — use-case orchestration.
* `camel/db` — PostgreSQL adapter routes. All statements live under `resources/sql`.
* `camel/storage` — S3/MinIO adapter routes.
* `integration/*RouteSupport` — stateless mapping/validation processors only; they do not access PostgreSQL or orchestrate workflows.
* `S3AdvancedAdapter` — intentionally small infrastructure bridge for object-lock/retention/legal-hold operations not exposed by Camel MinIO 4.18 producer operations. It can only be reached through the S3 Camel adapter routes.

## Restored original behaviours

* upload validation: required file, global 50 MB cap, bucket policy object-size cap;
* explicit/default bucket routing and writable/active checks;
* SHA-256 checksum, path generation, tags and WORM metadata;
* retention-aware upload and orphan cleanup when DB persistence fails;
* atomic file-row + bucket-counter persistence;
* metadata get and streamed download;
* WORM-aware soft delete;
* governance-only legal hold with S3 + PostgreSQL update;
* bucket list/create including object-lock bucket creation;
* bucket migration (1000 active files per request), dry-run, per-file errors and atomic DB counter moves;
* rotation-plan recommendations above 85% policy max size;
* API key, Redis rate limiting, backpressure, Flyway schema and health endpoint from the original project.
