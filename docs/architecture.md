# Архитектура

WORM-хранилище файлов: метаданные в PostgreSQL, объекты в MinIO/S3, оркестрация целиком
на Apache Camel YAML DSL (Camel 4.18, Spring Boot 3.5.5, Java 21). Spring MVC-контроллеров
нет — HTTP принимают маршруты `platform-http`.

## Слои

```
HTTP (platform-http)          rest-api.yaml, multipart.yaml, swagger-ui.yaml
        │
        ▼
Защитная цепочка (не подключена)   api-gateway.yaml: rateLimiter → backpressure
        │
        ▼
Бизнес-маршруты (workflow)    file-workflow.yaml, bucket-workflow.yaml, checksum.yaml
        │
        ├──────────────┬──────────────────────┐
        ▼              ▼                      ▼
Адаптер БД        Адаптер S3           HTTP-утилиты
file-db.yaml      storage/s3.yaml      http/json-mapping.yaml
bucket-db.yaml    (camel-minio +       error/http-error-handling.yaml
(sql-файлы из     s3AdvancedAdapter)   error/resilience-expanded.yaml (не подключён)
sql/)
```

Правила слоёв:

- Бизнес-маршруты не обращаются к SQL и MinIO напрямую — только через `direct:db-*` и
  `direct:s3-*`.
- Весь доступ к S3 принадлежит `camel/storage/s3.yaml`; возможности, которых нет в
  компоненте `camel-minio` (создание бакета с Object Lock, retention, legal hold),
  делегируются бину `s3AdvancedAdapter`.
- Интеграционным контрактом между маршрутами служат заголовки обмена (`fileId`,
  `s3Bucket`, `s3Key`, `fileRows`, `bucketRows`, `policyRows` и т.д.).

## Java-бины

| Бин | Класс | Роль |
|---|---|---|
| `fileRouteSupport` | `integration.FileRouteSupport` | Валидация и подготовка загрузки, маппинг строк БД в `FileResponse`, WORM-проверки, стриминговая проверка SHA-256, формирование HTTP-ответа скачивания |
| `bucketRouteSupport` | `integration.BucketRouteSupport` | Валидация создания/миграции, маппинг строк БД в `Bucket`, аккумулятор отчёта миграции, план ротации |
| `s3AdvancedAdapter` | `integration.S3AdvancedAdapter` | `MinioClient`: создание бакета с Object Lock, put с retention, legal hold |
| `rateLimiter` | `infrastructure.RateLimiter` | Токенное ведро локально + скользящее окно в Redis; вызывается только из неподключённого `direct:protected-upload` |
| `backpressure` | `infrastructure.Backpressure` | Семафор одновременных обработок; вызывается только из `direct:protected-upload` |
| `swaggerResources` | `integration.SwaggerResources` | Отдача `/openapi.yaml` и `/swagger/index.html` из classpath |

Доменные модели — record'ы в `domain.Models` (`FileResponse`, `Bucket`, `CreateBucket`,
`MigrationRequest`, `MigrationReport`, `RotationPlan`, `Download` и др.).

## Маршруты

Всего 49 маршрутов. Подробный справочник — точки входа, заголовки обмена, шаги и
особенности каждого маршрута — в [routing.md](routing.md). Распределение по слоям:

| Группа | Файлы | Маршрутов | Роль |
|---|---|---|---|
| HTTP-вход | `rest/rest-api.yaml`, `http/multipart.yaml`, `swagger/swagger-ui.yaml` | 12 | `platform-http`, вызов сценария, JSON-ответ, Swagger |
| Сценарии файлов | `file/file-workflow.yaml` | 5 | загрузка, метаданные, скачивание, удаление, legal hold |
| Сценарии бакетов | `bucket/bucket-workflow.yaml` | 4 | список, создание, миграция, план ротации |
| Адаптер БД | `db/file-db.yaml`, `db/bucket-db.yaml` | 14 | SQL из `sql/` |
| Адаптер S3 | `storage/s3.yaml` | 6 | `camel-minio` + `s3AdvancedAdapter` |
| Утилиты | `http/json-mapping.yaml`, `checksum/checksum.yaml` | 3 | JSON-преобразования, сверка SHA-256 |
| Не подключены | `entry/api-gateway.yaml`, `error/*.yaml` | 5 | rate limiting, backpressure, error handler, circuit breaker'ы |

Кроме маршрутов, `error/error-handling.yaml` объявляет `routeConfiguration` с двумя
`onException` (см. «Обработка ошибок»).

## Ключевые потоки

### Загрузка файла

```
rest-upload-file
  → file-upload:
      prepareMultipartFile      (attachment → header filePart)
      db-bucket-find-upload-target   (по bucketName или default priority=0)
      requireUploadBucket       (400: нет бакета / read_only / is_active=false)
      db-bucket-policy + requirePolicy
      prepareUpload             (400: нет файла; 413: размер; SHA-256; s3Key; wormJson)
      doTry:
        s3-put                  (с retention, если default_retention_days > 0)
        db-file-persist-upload  (транзакция: insert UPLOADING → счётчики → READY)
      doCatch:                  (компенсация: s3-delete, затем rethrow)
      db-file-load + requireFile + toFileResponse
  → http-json-response
```

### Скачивание

```
rest-download-file
  → file-download: db-file-load-with-bucket → prepareDownload → s3-get
      → file-verify-checksum (только при header.verifyChecksum=true)
      → toDownload (Download(stream, contentType, size, filename))
  → writeDownloadResponse (Content-Type / Content-Disposition / Content-Length, тело — поток)
```

### Миграция бакета

```
rest-migrate-bucket
  → bucket-migrate: validateMigration (400: нет/совпадает target)
      db-bucket-find-by-id (source) → db-bucket-find-by-id (target) → db-bucket-migration-files
      prepareMigration (404: бакеты; dryRun → отчёт с нулями и выход)
      split по файлам:
        s3-copy → db-bucket-migrate-file (транзакция) → s3-delete (ошибка — WARN, не фатально)
        успех → migrationSucceeded, сбой → migrationFailed (в accumulator)
      migrationReport
```

## Обработка ошибок

`routeConfiguration` в `error/error-handling.yaml` применяется ко всем маршрутам без
явного `routeConfigurationId`:

- `ApiException` — `handled=true`, статус из `exception.status`, тело
  `{"error":"<message>"}`, `Content-Type: application/json`;
- прочие `Exception` — `handled=false`, лог `ERROR` вида
  `Route <routeId> failed: …`, исключение пробрасывается наверх (HTTP 500).

Сбои внутри загрузки компенсируются: если после успешного S3 put падает запись в БД,
объект удаляется из S3 (`s3-delete`), после чего исходная ошибка пробрасывается заново
(`rememberCaught`/`rethrowCaught`).

## Транзакции

- `db-file-persist-upload` и `db-bucket-migrate-file` помечены `transacted` — вставка
  записи и обновление счётчиков выполняются атомарно.
- Миграция файла между бакетами не атомарна относительно S3: сначала копирование, затем
  БД, затем удаление из источника. Сбой удаления из источника оставляет дубль объекта
  в S3 и логируется как `WARN`.

## Конфигурация Camel

- Все маршруты подключаются через `camel.main.routes-include-pattern` — по шаблону
  `classpath:camel/<каталог>/*.yaml` на каждый каталог. Рекурсивная маска `**` не используется:
  в fat jar она ломается из-за CAMEL-23370 (nested URL теряет подкаталог).
- Jackson-конвертер включён глобально (`CamelJacksonEnableTypeConverter`,
  `CamelJacksonTypeConverterToPojo`) — тела запросов конвертируются в record'ы
  (`CreateBucket`, `MigrationRequest`).
- `JavaTimeModule` + `WRITE_DATES_AS_TIMESTAMPS` отключён — даты в ответах в ISO-8601.
- Компонент `minio` сконфигурирован из `storage.s3.*`; `auto-create-bucket=false`.

Детали загрузки маршрутов, контракт обмена и справочник по каждому маршруту — в
[routing.md](routing.md).
