# Маршрутизация на Camel

Как устроена оркестрация в сервисе: подход, слои, контракт обмена и полный справочник
49 маршрутов. Источники истины — YAML-файлы в `src/main/resources/camel/` и Java-бины в
`src/main/java/com/example/filestorage/`.

Сквозные сценарии (загрузка, скачивание, миграция) описаны в
[architecture.md](architecture.md); контракты эндпоинтов — в [api.md](api.md).

## Подход

Сервис не содержит Spring MVC-контроллеров и сервисного слоя: вся оркестрация описана
декларативно на Apache Camel YAML DSL. HTTP принимает компонент `platform-http`, каждый
сценарий — отдельный маршрут, связанный с другими через `direct:`-эндпоинты.

| Решение | Причина |
|---|---|
| YAML DSL вместо Java DSL | Маршрут читается как поток шагов; изменения не требуют пересборки логики в классах |
| `platform-http` вместо `rest` DSL и контроллеров | HTTP-вход описан теми же маршрутами, без отдельного слоя контроллеров |
| `direct:` между маршрутами | Синхронный вызов в памяти, без сети и сериализации |
| Заголовки обмена как контракт | Маршруты не зависят от типов Java и порядка вызовов |
| Тонкие stateless-бины (`*RouteSupport`) | Валидация, маппинг и WORM-проверки остаются тестируемым Java-кодом |
| SQL и S3 только в адаптерных маршрутах | Бизнес-маршруты не знают о `sql:` и `minio:` |

Идентификатор маршрута (`id:`) задан у каждого маршрута: он попадает в лог
`Route <routeId> failed: …` и используется при диагностике. Имена — kebab-case,
префикс отражает слой (`rest-`, `file-`, `bucket-`, `db-`, `s3-`, `http-`).

## Слои и направления вызовов

```
rest-* / swagger-*        HTTP-адаптер (platform-http)
        │
        ▼
file-* / bucket-*         бизнес-сценарии (workflow)
        │
        ├── direct:db-*        адаптер PostgreSQL (sql:classpath:…)
        ├── direct:s3-*        адаптер S3/MinIO (minio:, s3AdvancedAdapter)
        └── direct:http-*      нормализация запроса и ответа (Jackson)
```

Правила, которые соблюдаются в текущем коде:

- HTTP-маршрут только разбирает путь и форму, выставляет заголовки и вызывает один
  `direct:`-сценарий. Бизнес-логики в нём нет.
- Сценарий вызывает только `direct:db-*`, `direct:s3-*`, `direct:verify-checksum` и бины
  `*RouteSupport`. Обращений к `sql:` и `minio:` из `file-*`/`bucket-*` нет.
- SQL-текст живёт в `src/main/resources/sql/{file,bucket}/`, маршрут `db-*` только
  подключает файл и указывает `outputHeader`.
- Все операции с S3 идут через `camel/storage/s3.yaml`. Возможности, которых нет в
  `camel-minio` 4.18 (создание бакета с Object Lock, retention, legal hold),
  делегируются бину `s3AdvancedAdapter`.
- Бины `*RouteSupport` не обращаются к БД и S3 и не вызывают другие маршруты: они читают
  заголовки, кидают `ApiException`, меняют тело и свойства обмена.

## Контракт обмена

Тело обмена — полезная нагрузка (`MultipartFile`, `InputStream`, список строк SQL,
record). Всё остальное передаётся заголовками. Соглашения:

- заголовки — camelCase (`fileId`, `s3Key`), колонки SQL — snake_case (`s3_key`);
- результат SQL-запроса с `outputHeader` попадает в заголовок (`fileRows`, `bucketRows`,
  `policyRows`, `migrationFiles`), а не в тело;
- заголовки, которые никто не прочитал, остаются в обмене; перед JSON-ответом они
  удаляются (`http-json-response`).

Основные заголовки:

| Заголовок | Кто выставляет | Кто читает | Значение |
|---|---|---|---|
| `fileId` | `rest-*` (из `{uuid}`), `prepareUpload`, `prepareMigrationItem` | SQL-маршруты файла | UUID файла |
| `filePart` | `prepareMultipartFile` | `prepareUpload` | Загружаемая часть multipart |
| `filename`, `contentType`, `fileSize` | `prepareUpload` | `insert.sql`, `s3-put`, `increment-bucket.sql`, `migrationSucceeded` | Метаданные загрузки |
| `checksum` | `prepareUpload` | `insert.sql`; `verifyChecksum` (в скачивании не выставляется) | SHA-256 загруженного файла |
| `bucketId`, `s3Bucket`, `s3Key` | `prepareUpload` | `insert.sql`, `increment-bucket.sql`, `s3-*` | Адрес объекта |
| `wormMode`, `retainUntil`, `wormJson`, `tagsJson` | `prepareUpload` | `s3-put`, `insert.sql` | WORM-метаданные |
| `bucketName` | multipart-форма, `validateCreate` | `find-upload-target`, `s3-ensure-bucket` | Имя бакета |
| `tags` | multipart-форма | `prepareUpload` | Теги через запятую; преобразуются в `tagsJson` |
| `bucketRows`, `policyRows` | SQL-маршруты | `requireUploadBucket`, `requirePolicy`, `prepareCreateFromPolicy` | Строки бакета и политики |
| `bucket`, `policy`, `policyId` | `requireUploadBucket`, `requirePolicy`, `validateCreate` | `prepareUpload`, `db-bucket-policy`, `prepareCreateFromPolicy` | Разобранные строки |
| `fileRows` | `db-file-load`, `db-file-load-with-bucket` | `requireFile`, `validateDelete`, `prepareLegalHold`, `file-download` | Строка файла (с `bucket_name` во втором случае) |
| `downloadRows`, `downloadFilename`, `downloadContentType`, `downloadSize` | `file-download`, `prepareDownload` | `prepareDownload`, `toDownload`, `writeDownloadResponse` | Параметры скачивания |
| `verifyChecksum` | клиент (необязательный) | `file-verify-checksum` | Включить сверку SHA-256 |
| `hold` | `rest-legal-hold` (из тела) | `s3-legal-hold`, `legal-hold.sql`, `legalHoldResponse` | Состояние legal hold |
| `deletedBy`, `deleteReason` | `rest-delete-file` | `soft-delete.sql` | Кто и почему удалил |
| `oldStatus`, `newStatus` | `db-file-persist-upload` | `transition-state.sql` | Переход статуса |
| `sourceBucketId`, `targetBucketId` | `rest-migrate-bucket`, `validateMigration` | `db-bucket-*`, SQL миграции | Бакеты миграции |
| `sourceBucketName`, `targetBucketName` | `prepareMigration` | `prepareMigrationItem` | Имена для S3 |
| `s3DestinationBucket`, `s3DestinationKey` | `prepareMigrationItem` | `s3-copy` | Куда копировать |
| `lookupBucketId` | `bucket-migrate` | `find-by-id.sql` | Параметр поиска бакета |
| `sourceRows`, `targetRows`, `migrationFiles` | `bucket-migrate`, SQL | `prepareMigration` | Данные миграции |
| `newBucketId`, `bucketAlias`, `region`, `priority`, `wormBucket` | `validateCreate`, `prepareCreateFromPolicy` | `create.sql`, `s3-ensure-bucket` | Параметры создания бакета |
| `file.upload.mode` | `rest-multipart-upload` | никто | Маркер multipart; на поведение не влияет |
| `entityType`, `entityId` | никто | `insert.sql` | Всегда `null` |

Внутреннее состояние, не являющееся заголовком, хранится в свойствах обмена:
`migrationAccumulator` (аккумулятор отчёта) и `migrationDryRun` (признак dry-run).

## HTTP-вход

`camel/rest/rest-api.yaml`, `camel/http/multipart.yaml`, `camel/swagger/swagger-ui.yaml`.

| Маршрут | Точка входа | Шаги | Особенности |
|---|---|---|---|
| `rest-upload-file` | `POST /api/v1/files` | `direct:upload-file` → `direct:http-json-response` | Часть `file` берётся из multipart-вложения; `bucketName` и `tags` читаются из заголовков обмена |
| `rest-multipart-upload` | `POST /api/v1/files/multipart` | `file.upload.mode=multipart` → `direct:upload-file` → `direct:http-json-response` | Полностью идентичен предыдущему; заголовок-маркер не читается |
| `rest-get-file` | `GET /api/v1/files/{uuid}` | `fileId=${header.uuid}` → `direct:get-file` → `direct:http-json-response` | Переменная пути приходит заголовком `uuid` |
| `rest-download-file` | `GET /api/v1/files/{uuid}/download` | `fileId` → `direct:download-file` → `fileRouteSupport.writeDownloadResponse` | Тело ответа — поток S3, JSON-ответ не формируется |
| `rest-delete-file` | `DELETE /api/v1/files/{uuid}` | `fileId`, `deletedBy=api`, `deleteReason=deleted via API` → `direct:delete-file` → тело `{"deleted":true}` | Не проходит через `http-json-response`: заголовки обмена не очищаются |
| `rest-legal-hold` | `POST /api/v1/files/{uuid}/legal-hold` | `fileId` → `direct:http-json-normalize` → `hold=${body[hold]}` → `direct:legal-hold` → `direct:http-json-response` | Тело разбирается в `Map`; отсутствующий `hold` трактуется как `false` |
| `rest-list-buckets` | `GET /api/v1/buckets` | `direct:list-buckets` → `direct:http-json-response` | |
| `rest-create-bucket` | `POST /api/v1/buckets` | `direct:create-bucket` → `direct:http-json-response` | Тело конвертируется в `CreateBucket` Jackson-конвертером |
| `rest-migrate-bucket` | `POST /api/v1/buckets/{id}/migrate` | `sourceBucketId=${header.id}` → `direct:migrate-bucket` → `direct:http-json-response` | Тело конвертируется в `MigrationRequest` |
| `rest-rotation-plan` | `GET /api/v1/rotation-plan` | `direct:rotation-plan` → `direct:http-json-response` | |
| `swagger-openapi-resource` | `GET /openapi.yaml` | `Content-Type: application/yaml` → `swaggerResources.openapiYaml` | Контракт читается из classpath, а не генерируется |
| `swagger-ui-resource` | `GET /swagger/index.html` | `Content-Type: text/html` → `swaggerResources.swaggerUiHtml` | Страница подключает Swagger UI с `unpkg.com` |

Каталог `camel/openapi/` намеренно отсутствует в `routes-include-pattern`: лежащий там
`rest-api.yaml` — это OpenAPI-документ, а не маршруты.

Путь `/api/v1/files/{uuid}` зарегистрирован дважды — отдельными маршрутами для `GET` и
`DELETE` с ограничением `httpMethodRestrict`; конфликта нет, метод выбирает маршрут.

## Файловые сценарии

`camel/file/file-workflow.yaml`.

| Маршрут | Вход | Шаги | Ошибки и особенности |
|---|---|---|---|
| `file-upload` | `direct:upload-file` | `prepareMultipartFile` → `db-bucket-find-upload-target` → `requireUploadBucket` → `db-bucket-policy` → `requirePolicy` → `prepareUpload` → `s3-put` → `db-file-persist-upload` → `db-file-load` → `requireFile` → `toFileResponse` | `400` — нет файла, бакет не найден/не для записи, нет политики; `413` — 50 МиБ или `max_object_size`. `s3-put` и запись в БД обёрнуты в `doTry/doCatch`: при сбое БД объект удаляется через `s3-delete`, затем исходная ошибка пробрасывается (`rememberCaught`/`rethrowCaught`) |
| `file-get` | `direct:get-file` | `db-file-load` → `requireFile` → `toFileResponse` | `404 file not found` |
| `file-download` | `direct:download-file` | `db-file-load-with-bucket` → `downloadRows=fileRows` → `prepareDownload` → `s3-get` → `verify-checksum` → `toDownload` | `404`, `500 S3 download returned no stream`. Сверка SHA-256 включается заголовком `verifyChecksum`, но ожидаемая сумма в этом сценарии не передаётся (см. [known-issues.md](known-issues.md)) |
| `file-soft-delete` | `direct:delete-file` | `db-file-load-with-bucket` → `validateDelete` → `db-file-soft-delete` | `403` при активном retention или legal hold; `404`. Объект в S3 не удаляется |
| `file-legal-hold` | `direct:legal-hold` | `db-file-load-with-bucket` → `prepareLegalHold` → `s3-legal-hold` → `db-file-legal-hold` → `legalHoldResponse` | `403`, если режим не `governance`; `500`, если S3 отклонил операцию |

Особенности загрузки:

- `prepareMultipartFile` ищет вложение с именем `file`; если его нет, но в запросе ровно
  одно вложение, используется оно.
- Бакет выбирается по заголовку `bucketName`; если он пуст — по
  `find-default.sql` (`is_active=true`, `read_only=false`, `priority=0`).
- `requireUploadBucket` дополнительно проверяет `read_only` и `is_active`: запрос по имени
  не фильтруется в SQL, поэтому проверка нужна на уровне бина.
- Ключ объекта: `<alias>/<yyyy/MM/dd>/<uuid>_<filename>`, где `/` в имени файла заменён
  на `_`. SHA-256 считается по потоку до загрузки.
- Если у политики `default_retention_days > 0`, `retainUntil` заполняется и объект
  кладётся через `s3AdvancedAdapter.putWithRetention`; иначе — обычным producer'ом
  `minio:`.
- `wormMode` для S3 равен `worm_mode` политики, а при пустом значении — `governance`;
  в БД (`wormJson`) записывается исходный `mode`, в том числе пустая строка.

Особенности скачивания и удаления:

- `writeDownloadResponse` переносит метаданные в `Content-Type`,
  `Content-Disposition: attachment; filename="…"` и `Content-Length`, телом становится
  поток S3. Заголовки обмена при этом не удаляются — как и в `rest-delete-file`.
- `ChecksumInputStream` считает SHA-256 по мере чтения клиентом, без буферизации. При
  несовпадении выбрасывается `IOException` уже после отправки статуса `200`: клиент
  увидит оборванную передачу, а не `4xx/5xx`.
- В сценарии скачивания ожидаемая сумма не передаётся: `verifyChecksum` читает заголовок
  `checksum`, которого нет, и падает на `fileRow` с `500`. Сверка работает, только если
  клиент передаст `checksum` явно вместе с `verifyChecksum: true`.
- `validateDelete` проверяет `worm_policy.legal_hold` и `worm_policy.retain_until` в Java.
  SQL-условие `soft-delete.sql` использует ключ `retention_until` и поэтому не срабатывает
  (см. [known-issues.md](known-issues.md)).
- Legal hold выполняется в два шага: сначала S3, затем БД. Если обновление БД не удалось,
  состояние S3 и `worm_policy` разойдутся.
- Наличие `hold` в теле не проверяется: без поля заголовок не выставляется, S3 снимает
  hold, а SQL получает NULL (см. [known-issues.md](known-issues.md)).

## Бакетные сценарии

`camel/bucket/bucket-workflow.yaml`.

| Маршрут | Вход | Шаги | Ошибки и особенности |
|---|---|---|---|
| `bucket-list` | `direct:list-buckets` | `db-bucket-list` → `toBucketList` | Только `is_active=true`, сортировка `priority, id` |
| `bucket-create` | `direct:create-bucket` | `validateCreate` → `db-bucket-policy` → `prepareCreateFromPolicy` → `s3-ensure-bucket` → `db-bucket-create` → `toCreatedBucket` | `400` — нет `name`/`alias`/`policyId` или политика не найдена. `id` генерируется как `b-<uuid>`, `priority=100`, `region` по умолчанию `us-east-1` |
| `bucket-migrate` | `direct:migrate-bucket` | `validateMigration` → `db-bucket-find-by-id` (source) → `db-bucket-find-by-id` (target) → `db-bucket-migration-files` → `prepareMigration` → `choice`/`split` → `migrationReport` | `400` — нет `targetBucketId` или он совпадает с исходным; `404` — бакет не найден. До 1000 файлов `READY` за вызов |
| `bucket-rotation-plan` | `direct:rotation-plan` | `db-bucket-rotation-plan` → `rotationPlan` | В ответ попадают только бакеты с заполнением >85% |

Особенности создания бакета:

- `s3-ensure-bucket` создаёт бакет, только если его ещё нет. Object Lock включается
  только в момент создания: для существующего бакета `wormBucket=true` ничего не меняет.
- `db-bucket-create` выполняет `insert` и затем `select` по сгенерированному `id`;
  результат `select` становится телом ответа.

Особенности миграции:

- Каждый файл обрабатывается в `split` отдельно: `s3-copy` → `db-bucket-migrate-file`
  (транзакция: смена `bucket_id`, декремент исходного и инкремент целевого счётчиков) →
  `s3-delete` источника.
- Сбой копирования или БД попадает в `migrationFailed` и отчёт, остальные файлы
  продолжают обрабатываться. Если сбой произошёл после успешного копирования, объект
  остаётся в целевом бакете.
- Сбой удаления из источника только логируется (`WARN`) и не влияет на отчёт: в S3
  остаётся дубль объекта.
- `dryRun=true` возвращает отчёт с нулями (`totalFiles` — число кандидатов) и не трогает
  S3 и БД; ветка `choice` проверяет свойство `migrationDryRun`.
- Отчёт собирает `MigrationAccumulator` — один объект в свойстве обмена, поэтому
  результаты `split`-итераций складываются в общий отчёт.

## Адаптер PostgreSQL

`camel/db/file-db.yaml`, `camel/db/bucket-db.yaml`. SQL-файлы — в
`src/main/resources/sql/`.

| Маршрут | Вход | SQL | Выход |
|---|---|---|---|
| `db-file-load` | `direct:db-file-load` | `sql/file/load.sql` | заголовок `fileRows` |
| `db-file-load-with-bucket` | `direct:db-file-load-with-bucket` | `sql/file/load-with-bucket.sql` | `fileRows` + `bucket_name` |
| `db-file-persist-upload` | `direct:db-file-persist-upload` | `insert.sql` → `increment-bucket.sql` → `transition-state.sql` (через `db-file-transition-state`) | транзакция `transacted` |
| `db-file-soft-delete` | `direct:db-file-soft-delete` | `sql/file/soft-delete.sql` | |
| `db-file-legal-hold` | `direct:db-file-legal-hold` | `sql/file/legal-hold.sql` | |
| `db-file-transition-state` | `direct:db-file-transition-state` | `sql/file/transition-state.sql` | |
| `db-bucket-list` | `direct:db-bucket-list` | `sql/bucket/list.sql` | тело — список строк |
| `db-bucket-find-upload-target` | `direct:db-bucket-find-upload-target` | `find-by-name.sql` при непустом `bucketName`, иначе `find-default.sql` | `bucketRows` |
| `db-bucket-policy` | `direct:db-bucket-policy` | `sql/bucket/policy-by-id.sql` | `policyRows` |
| `db-bucket-create` | `direct:db-bucket-create` | `create.sql` → `created-by-id.sql` | тело — список из одной строки |
| `db-bucket-find-by-id` | `direct:db-bucket-find-by-id` | `find-by-id.sql` по `lookupBucketId` | тело — список строк |
| `db-bucket-migration-files` | `direct:db-bucket-migration-files` | `migration-files.sql` | `migrationFiles` |
| `db-bucket-migrate-file` | `direct:db-bucket-migrate-file` | `migrate-file.sql` → `decrement-source.sql` → `increment-target.sql` | транзакция `transacted` |
| `db-bucket-rotation-plan` | `direct:db-bucket-rotation-plan` | `sql/bucket/rotation-plan.sql` | тело — список строк |

Параметры SQL подставляются из заголовков: `:#${header.fileId}` в большинстве файлов и
`:#fileId` / `:#newStatus` в `transition-state.sql`. `insert.sql` приводит `tagsJson` и
`wormJson` к `jsonb`; `load-with-bucket.sql` соединяет `files_worm` с `buckets`, чтобы
получить имя бакета для S3.

## Адаптер S3

`camel/storage/s3.yaml`. Идентификаторы маршрутов и их точки входа не совпадают по
форме: `s3-put-object` слушает `direct:s3-put` и т.д.

| Маршрут | Вход | Реализация |
|---|---|---|
| `s3-put-object` | `direct:s3-put` | При заданном `retainUntil` — `s3AdvancedAdapter.putWithRetention`; иначе `minio://${header.s3Bucket}?autoCreateBucket=false` с заголовками `CamelMinioObjectName`, `CamelMinioContentType`, `CamelMinioContentLength` |
| `s3-get-object` | `direct:s3-get` | `minio:…?operation=getObject` |
| `s3-delete-object` | `direct:s3-delete` | `minio:…?operation=deleteObject` |
| `s3-copy-object` | `direct:s3-copy` | `minio:…?operation=copyObject` с `CamelMinioDestinationBucketName` / `CamelMinioDestinationObjectName` |
| `s3-ensure-bucket` | `direct:s3-ensure-bucket` | `s3AdvancedAdapter.ensureBucket`: `makeBucket(objectLock=wormBucket)`, если бакета нет |
| `s3-legal-hold` | `direct:s3-legal-hold` | `s3AdvancedAdapter.legalHold`: enable/disable по заголовку `hold`; ошибка S3 → `500` |

Динамический URI (`toD`) нужен потому, что имя бакета известно только во время обмена.
`autoCreateBucket=false` гарантирует, что загрузка не создаст бакет в обход БД.

## Утилиты и защита

| Маршрут | Файл | Поведение |
|---|---|---|
| `http-json-normalize` | `camel/http/json-mapping.yaml` | `unmarshal` JSON (Jackson) — используется legal hold |
| `http-json-response` | `camel/http/json-mapping.yaml` | Удаляет все заголовки, кроме `CamelHttpResponseCode`, затем `marshal` JSON |
| `file-verify-checksum` | `camel/checksum/checksum.yaml` | Вызывает `verifyChecksum` только при `header.verifyChecksum == true` |
| `api-upload-protected` | `camel/entry/api-gateway.yaml` | `rateLimiter.check` → `backpressure.acquire` → `direct:upload-file`; **не вызывается** |
| `api-error-handler` | `camel/error/http-error-handling.yaml` | `direct:api-error` → `500 {"error":"internal_error"}`; **не вызывается** |
| `s3-circuit-breaker` | `camel/error/resilience-expanded.yaml` | `direct:s3-protected` → circuitBreaker `s3CB` → `direct:s3-call`; **не вызывается, `direct:s3-call` не определён** |
| `postgres-circuit-breaker` | `camel/error/resilience-expanded.yaml` | Аналогично для `postgresCB` / `direct:postgres-call` |
| `redis-circuit-breaker` | `camel/error/resilience-expanded.yaml` | Аналогично для `redisCB` / `direct:redis-call` |

Причины, по которым эти маршруты не подключены, и способ закрытия — в
[known-issues.md](known-issues.md).

## Обработка ошибок

`routeConfiguration` в `camel/error/error-handling.yaml` применяется ко всем маршрутам,
у которых не указан собственный `routeConfigurationId`:

1. `ApiException` — `handled=true`: статус берётся из `exception.status`, тело
   `{"error":"<message>"}`, `Content-Type: application/json`.
2. Любое другое исключение — `handled=false`: в лог пишется
   `Route <routeId> failed: <message>`, исключение уходит в `platform-http`, клиент
   получает `500`.

Поэтому валидация в бинах сводится к `throw new ApiException(status, message)`; маршрут
не должен сам формировать ответ об ошибке.

## Транзакции и согласованность

- `db-file-persist-upload` и `db-bucket-migrate-file` объявлены `transacted`: вставка
  записи и изменение счётчиков бакетов применяются атомарно.
- Загрузка не атомарна относительно S3: объект сначала кладётся в S3, затем пишется в БД.
  Компенсация — удаление объекта при сбое БД; если не удалось и это, остаётся осиротевший
  объект и запись `WARN`.
- Миграция не атомарна относительно S3: копирование → БД → удаление источника. Возможны
  дубль в целевом бакете (сбой БД после копирования) и дубль в исходном (сбой удаления).

## Загрузка маршрутов и конфигурация

Маршруты подключаются через `camel.main.routes-include-pattern` — по одному шаблону
`classpath:camel/<каталог>/*.yaml` на каталог:

```
classpath:camel/bucket/*.yaml,classpath:camel/checksum/*.yaml,classpath:camel/db/*.yaml,
classpath:camel/entry/*.yaml,classpath:camel/error/*.yaml,classpath:camel/file/*.yaml,
classpath:camel/http/*.yaml,classpath:camel/rest/*.yaml,classpath:camel/storage/*.yaml,
classpath:camel/swagger/*.yaml
```

Значение разбито на строки только для читаемости; в `application.yml` оно записано
одной строкой — Camel не удаляет пробелы после запятых. Рекурсивная маска
`camel/**/*.yaml` не используется: в Spring Boot fat jar она
ломается из-за CAMEL-23370 (nested URL теряет подкаталог). Новый каталог с маршрутами
нужно добавить в список.

Дополнительно включены:

- `CamelJacksonEnableTypeConverter` и `CamelJacksonTypeConverterToPojo` — конвертация
  JSON-тела в `CreateBucket` и `MigrationRequest`;
- `JavaTimeModule` и отключённый `WRITE_DATES_AS_TIMESTAMPS` — даты в ответах в ISO-8601;
- компонент `minio` из `storage.s3.*` с `auto-create-bucket=false`.

## Как добавить маршрут

1. Выберите слой: HTTP-адаптер (`camel/rest/`), сценарий (`camel/file/`,
   `camel/bucket/`), адаптер (`camel/db/`, `camel/storage/`).
2. Добавьте маршрут в соответствующий YAML с уникальным `id` в kebab-case и входом
   `direct:<слой>-<действие>`.
3. Если создан новый каталог, добавьте `classpath:camel/<каталог>/*.yaml` в
   `routes-include-pattern` (одной строкой, без пробелов).
4. В сценарии используйте только `direct:db-*` и `direct:s3-*`; SQL и `minio:` — только
   в адаптерных маршрутах.
5. Опишите новые заголовки обмена в разделе «Контракт обмена» этой страницы.
6. Для HTTP-эндпоинта добавьте маршрут в `camel/rest/rest-api.yaml`, завершите его
   `direct:http-json-response` и обновите контракт
   `camel/openapi/rest-api.yaml`.
7. Проверьте: `./gradlew compileJava`, затем запуск и стартовый лог — Camel печатает
   количество загруженных маршрутов; `curl http://localhost:8190/actuator/health`.
   Отдельного эндпоинта со списком маршрутов в текущей конфигурации нет: открыты только
   `health`, `info`, `metrics`.

## Ограничения

- Защитная цепочка `direct:protected-upload` (rate limiting, backpressure) не подключена
  к REST-маршрутам, поэтому `429` и `503` недостижимы.
- Circuit breaker'ы и `direct:api-error` объявлены, но не используются.
- Проверка SHA-256 при скачивании фактически не работает: без явного заголовка
  `checksum` маршрут завершается `500`.
- `file.upload.mode` выставляется и не читается; `entityType`/`entityId` не выставляются.
- Лимит 50 МиБ захардкожен в `FileRouteSupport`, параметр `storage.max-file-size` не
  используется.

Полный перечень с доказательствами — [known-issues.md](known-issues.md).
