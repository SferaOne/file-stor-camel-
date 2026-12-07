# Известные ограничения

Функциональность, которая объявлена в коде или OpenAPI-контракте, но не подключена либо
не работает. Каждое утверждение проверено по текущему коду. Устройство маршрутов и
заголовки обмена описаны в [routing.md](routing.md).

## Аутентификация отсутствует

- `storage.api-key` читается в `StorageProperties`, но `apiKey()` не используется ни
  одним классом. Заголовок `X-API-Key` нигде не сверяется со значением конфигурации.
- OpenAPI-контракт объявляет `security: ApiKeyAuth` (`X-API-Key`), но это только
  декларация: запросы без заголовка обрабатываются как обычные.
- Тест `ApiKeyFilterTest` рассчитан на фильтр `com.example.filestorage.api.SecurityFilter`,
  которого нет в исходниках — сборка тестов падает (см. ниже).

Последствие: все эндпоинты доступны без аутентификации.

Как закрыть: реализовать servlet-фильтр (или Camel-перехватчик) для путей `/api/v1/**`,
сравнивающий `X-API-Key` с `storage.api-key`, и зарегистрировать его в Spring-контексте.

## Rate limiting и backpressure не применяются

- Цепочка `api-upload-protected` (`direct:protected-upload`: `rateLimiter.check` →
  `backpressure.acquire` → `direct:upload-file`) определена в `camel/entry/api-gateway.yaml`,
  но ни один REST-маршрут в неё не заходит: `rest-upload-file` и `rest-multipart-upload`
  вызывают `direct:upload-file` напрямую.
- Следствие: коды `429` и `503`, объявленные в OpenAPI для загрузки, недостижимы.
- `Backpressure.leave()` (освобождение семафора) не вызывается нигде.
- Параметр `BP_QUEUE_SIZE` (`storage.backpressure.queue-size`) объявлен в
  `StorageProperties`, но бином `Backpressure` не используется.

Как закрыть: переключить `rest-upload-file` и `rest-multipart-upload` на
`direct:protected-upload` и добавить освобождение семафора после обработки.

## Circuit breaker'ы объявлены, но не подключены

- Маршруты `s3-circuit-breaker`, `postgres-circuit-breaker`, `redis-circuit-breaker`
  (`camel/error/resilience-expanded.yaml`) слушают `direct:s3-protected`,
  `direct:postgres-protected`, `direct:redis-protected` — эти точки входа не вызываются
  ни одним маршрутом.
- Их внутренние конечные точки `direct:s3-call`, `direct:postgres-call`,
  `direct:redis-call` не определены: даже при вызове защищённых маршрутов обмен
  завершится ошибкой разрешения endpoint'а.

Как закрыть: перенести вызовы `direct:s3-*` и SQL-маршрутов внутрь circuit breaker'ов
либо удалить неиспользуемые маршруты и конфигурации resilience4j.

## `direct:api-error` не используется

Маршрут `api-error-handler` (`camel/error/http-error-handling.yaml`) определён, но ни
один маршрут не делает в него `to`. Фактическая обработка ошибок выполняется
`routeConfiguration` из `error-handling.yaml`.

## Сборка тестов падает

```bash
./gradlew compileJava   # успешна
./gradlew compileTestJava   # падает
```

`src/test/java/com/example/filestorage/ApiKeyFilterTest.java` импортирует
`com.example.filestorage.api.SecurityFilter`, а такого класса в проекте нет. Из-за этого
`./gradlew build` и `./gradlew test` не проходят.

Как закрыть: либо реализовать `SecurityFilter` (сигнатура из теста: конструктор
`(StorageProperties, RateLimiter, Backpressure)`, метод `doFilter` с проверкой API-ключа,
rate limit и backpressure), либо удалить/переместить тест.

## SQL-проверка retention в soft delete не срабатывает

- При загрузке WORM-метаданные пишутся с ключом `retain_until`
  (`FileRouteSupport.prepareUpload` → `worm.put("retain_until", …)`).
- `sql/file/soft-delete.sql` проверяет ключ с другим именем:
  `worm_policy->>'retention_until'`. Условие всегда истинно (ключ отсутствует), то есть
  SQL-уровень защиты от удаления в период retention не работает.

Основная проверка всё же выполняется: `FileRouteSupport.validateDelete` (вызывается до
SQL) читает правильный ключ `retain_until` и даёт `403`. Нарушен только второй эшелон
защиты на уровне БД.

Как закрыть: исправить ключ в `soft-delete.sql` на `retain_until`.

## Проверка контрольной суммы при скачивании не работает

- Маршрут `file-verify-checksum` активируется только заголовком `verifyChecksum=true`,
  но ни один маршрут этот заголовок не выставляет.
- Даже если клиент передаст `verifyChecksum: true`, ожидаемая сумма не находится:
  `FileRouteSupport.verifyChecksum` читает заголовок `checksum`, а при его отсутствии —
  заголовок `fileRow`. В сценарии скачивания выставляются только `downloadRows` и
  `fileRows`, поэтому `fileRow` равен `null`, и `castMap` выбрасывает
  `ApiException(500, "integration state is invalid")`.
- Следствие: OpenAPI описывает скачивание как «with checksum verification», но
  фактически проверка не выполняется и не может быть включена без доработки.
- Обходной путь: клиент может передать ожидаемую SHA-256 сам — заголовки
  `verifyChecksum: true` и `checksum: <64 hex-символа>`. Тогда `ChecksumInputStream`
  сверит поток с переданным значением.

Как закрыть: в `prepareDownload` выставлять `checksum` из строки `downloadRows` (или
читать в `verifyChecksum` заголовок `downloadRows` вместо `fileRow`) и, если проверка
обязательна, включать `verifyChecksum=true` в маршруте `file-download`.

## Внутренние заголовки не очищаются в download и delete

- `rest-download-file` и `rest-delete-file` не вызывают `direct:http-json-response`,
  поэтому заголовки обмена (`fileId`, `s3Bucket`, `s3Key`, `fileRows`, `bucket`,
  `policy` и др.) остаются в ответе.
- Комментарий в `json-mapping.yaml` объясняет, зачем нужна очистка: иначе служебные
  заголовки попадают в HTTP-ответ, а `s3Key` может содержать не-ASCII символы.
  Для этих двух маршрутов очистки нет; значения-`Map` (`bucket`, `policy`) к тому же
  не являются строками.
- Следствие: в HTTP-ответ могут попасть служебные заголовки.

Как закрыть: добавить `removeHeaders` перед формированием ответа, сохранив
`Content-Type`, `Content-Disposition`, `Content-Length` и `CamelHttpResponseCode`.

## Legal hold без поля `hold` обнуляет WORM-метаданные

- `rest-legal-hold` выставляет заголовок `hold` из тела запроса: `hold=${body[hold]}`.
  Если тело — валидный JSON без поля `hold` (например, `{}`), заголовок не выставляется.
- `s3-legal-hold` в этом случае снимает legal hold: `Boolean.TRUE.equals(null)` даёт
  `false`.
- `legal-hold.sql` подставляет в `jsonb_set` значение
  `to_jsonb(cast(NULL as boolean))`. `jsonb_set` с NULL-значением возвращает NULL,
  поэтому `worm_policy` строки может стать NULL. Последующие проверки `checkWorm`
  читают NULL как `{}` и не находят ни `legal_hold`, ни `retain_until`.
- Проверено статически по коду и семантике PostgreSQL; на живой БД не воспроизводилось.

Как закрыть: требовать наличие `hold` в `prepareLegalHold` (400 при отсутствии) и
использовать в SQL `coalesce(:#${header.hold}, false)`.

## Неиспользуемые параметры и заголовки

- `storage.max-file-size` (`52428800`) объявлен в `application.yml` и
  `StorageProperties`, но лимит в `FileRouteSupport` задан константой `ABSOLUTE_MAX`.
  Изменение параметра ни на что не влияет.
- `file.upload.mode` выставляется маршрутом `rest-multipart-upload`, но не читается ни
  одним маршрутом или бином: оба эндпоинта загрузки ведут себя одинаково.

## План ротации теряет кандидатов «холодного» перехода

`rotation-plan.sql` отбирает и бакеты с заполнением ≥85%, и бакеты с наступившим
`transition_to_cold_days`. Java-бин `BucketRouteSupport.rotationPlan` добавляет в ответ
только бакеты с заполнением выше 85%, поэтому вторая категория кандидатов из SQL-выборки
в ответ не попадает.

## Таблицы и колонки, не используемые приложением

- `bucket_assignments` — правила маршрутизации загрузок не читаются (выбор бакета идёт
  по `bucketName` или `priority=0`).
- `file_access_log` — журнал доступа не заполняется.
- `cleanup_queue` — очередь очистки не заполняется и не обрабатывается; физическое
  удаление объектов из S3 (в том числе после soft delete) не автоматизировано.
- `audit_event` (V2) — аудит-события не записываются.
- `files_worm.entity_type` / `entity_id` — при загрузке не заполняются (заголовки
  `entityType`/`entityId` не выставляются ни одним маршрутом).

## Расхождение значений по умолчанию с `compose.yaml`

`application.yml` по умолчанию указывает на `DB_HOST=172.18.0.1:7678`,
`DB_NAME=file_stor_v1`, `REDIS_HOST=172.19.0.1`, `S3_ENDPOINT=http://172.22.0.1:9000`,
тогда как `compose.yaml` поднимает PostgreSQL на `localhost:5432` с базой `filestorage`,
Redis на `localhost:6379` и MinIO на `localhost:9000`. Для локального запуска переменные
нужно переопределить (см. [quickstart.md](quickstart.md)).

## Что проверено и что нет

- Проверено статически и компиляцией: `./gradlew compileJava` успешен; перечень
  подключённых и неподключённых маршрутов соответствует YAML-файлам.
- Не проверено на живой системе: выполнение запросов к работающему стеку
  (PostgreSQL + Redis + MinIO), поведение S3 Object Lock/legal hold на реальном MinIO,
  компенсация при сбоях записи в БД.
