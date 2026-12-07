# Restoration audit against the original project

This revision was rebuilt by comparing the Camel refactor with the supplied original `file-stor.zip`.

| Original behaviour | Restored location |
|---|---|
| `FileService.upload` file/global/policy size validation | `FileRouteSupport.prepareUpload` + `camel/file/file-workflow.yaml` |
| default/explicit bucket selection | `sql/bucket/find-default.sql`, `find-by-name.sql` + DB route |
| SHA-256, tags, S3 key, WORM metadata | `FileRouteSupport.prepareUpload` |
| S3 retention upload | `direct:s3-put` + `S3AdvancedAdapter.putWithRetention` |
| DB file insert + bucket counters in one transaction | `direct:db-file-persist-upload` (`transacted`) |
| S3 compensation when DB persistence fails | upload `doTry/doCatch` route |
| file metadata GET | `direct:get-file` |
| streamed S3 download | `direct:download-file` -> `direct:s3-get` |
| WORM retention/legal-hold check before soft delete | `FileRouteSupport.validateDelete` |
| governance-only legal hold | `direct:legal-hold` -> S3 adapter -> SQL update |
| bucket list/create | bucket workflow + bucket SQL resources |
| object-lock bucket creation | `direct:s3-ensure-bucket` + `S3AdvancedAdapter.ensureBucket` |
| migration, dry-run, 1000-file cap | `direct:migrate-bucket` + split workflow |
| per-file migration report/errors/bytes | `BucketRouteSupport.MigrationAccumulator` |
| atomic file move + both bucket counters | `direct:db-bucket-migrate-file` (`transacted`) |
| best-effort source object cleanup | nested migration `doTry/doCatch` |
| rotation plan >85% | `direct:rotation-plan` |
| API key, rate limiter, backpressure, health | original infrastructure retained |
| Flyway schema/seed | original `V1__init.sql` retained |

## Removed old architecture

There are no `FileService`, `BucketService`, `S3Storage`, `JdbcTemplate` or `TransactionTemplate` usages under `src/main`.
The only direct MinIO client usage is the intentionally narrow `S3AdvancedAdapter`, reachable exclusively through Camel S3 adapter routes for capabilities Camel MinIO 4.18 does not expose as producer operations (retention/legal hold/object-lock bucket creation).
