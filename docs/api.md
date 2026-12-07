# HTTP API

Контракты эндпоинтов. Источники истины: `src/main/resources/camel/rest/rest-api.yaml`,
`camel/http/multipart.yaml`, OpenAPI-контракт `camel/openapi/rest-api.yaml`
(отдаётся по `/openapi.yaml`). Реализация HTTP-входа и справочник маршрутов —
в [routing.md](routing.md).

Аутентификация отсутствует: заголовок `X-API-Key` объявлен в OpenAPI, но кодом не
проверяется (см. [known-issues.md](known-issues.md)).

## Эндпоинты

| Метод | Путь | Назначение |
|---|---|---|
| POST | `/api/v1/files` | Загрузка файла (multipart) |
| POST | `/api/v1/files/multipart` | То же, явный multipart-эндпоинт |
| GET | `/api/v1/files/{uuid}` | Метаданные файла |
| GET | `/api/v1/files/{uuid}/download` | Скачивание содержимого |
| DELETE | `/api/v1/files/{uuid}` | Soft delete файла |
| POST | `/api/v1/files/{uuid}/legal-hold` | Включить/снять legal hold |
| GET | `/api/v1/buckets` | Список бакетов |
| POST | `/api/v1/buckets` | Создание бакета |
| POST | `/api/v1/buckets/{id}/migrate` | Миграция файлов между бакетами |
| GET | `/api/v1/rotation-plan` | Рекомендации по ротации |
| GET | `/openapi.yaml` | OpenAPI 3.0.3 контракт |
| GET | `/swagger/index.html` | Swagger UI |
| GET | `/actuator/health`, `/actuator/info`, `/actuator/metrics` | Spring Boot Actuator |

## Загрузка файла

`POST /api/v1/files`, `multipart/form-data`:

| Поле | Обязательное | Описание |
|---|---|---|
| `file` | да | Содержимое файла, максимум 50 МиБ |
| `bucketName` | нет | Имя бакета; без него используется бакет по умолчанию (`priority=0`) |
| `tags` | нет | Теги через запятую, например `invoice,2026` |

Лимиты размера: абсолютный предел 50 МиБ (`52428800` байт) и лимит
`max_object_size` из политики бакета — срабатывает более строгий. Превышение — `413`.

Ответ `200` — объект `FileResponse`:

```json
{
  "uuid": "uuid-файла",
  "filename": "test.txt",
  "contentType": "text/plain",
  "size": 11,
  "checksum": "SHA-256, 64 hex-символа",
  "status": "READY",
  "entityType": null,
  "entityId": null,
  "tags": ["invoice", "2026"],
  "worm": {"mode": "compliance", "retentionDays": 2555, "retainUntil": "2033-…", "legalHold": false},
  "createdAt": "2026-09-11T12:00:00Z",
  "bucketId": "b-worm-01"
}
```

Побочные эффекты: объект кладётся в S3/MinIO (с Object Lock retention, если у политики
бакета `default_retention_days > 0`), в PostgreSQL создаётся запись в `files_worm`
(сначала `UPLOADING`, затем атомарно `READY`), счётчики бакета увеличиваются. Если запись
в БД не удалась после успешной загрузки в S3, объект в S3 удаляется (компенсация).

Ошибки: `400` (нет файла, бакет не найден/не для записи), `413` (превышен размер).

## Метаданные файла

`GET /api/v1/files/{uuid}` → `200` с `FileResponse` или `404` `{"error":"file not found"}`.

## Скачивание

`GET /api/v1/files/{uuid}/download` — потоковая отдача из S3.

Заголовки ответа: `Content-Type` из записи, `Content-Disposition: attachment; filename="…"`,
`Content-Length`. Ошибки: `404` (файл не найден), `500` (S3 не вернул поток).

Проверка контрольной суммы: маршрут `file-verify-checksum` активируется только при
заголовке запроса `verifyChecksum: true`. Ожидаемая сумма берётся из заголовка
`checksum`, а при его отсутствии — из заголовка `fileRow`; в сценарии скачивания ни один
из них не выставляется, поэтому один `verifyChecksum: true` приводит к
`500 {"error":"integration state is invalid"}`. Чтобы сверка выполнилась, передайте
ожидаемую SHA-256 явно: `verifyChecksum: true` и `checksum: <64 hex-символа>`. При
несовпадении клиент получает ошибку чтения потока. Подробнее —
[known-issues.md](known-issues.md).

## Soft delete

`DELETE /api/v1/files/{uuid}` — помечает файл `DELETING` (заполняются `deleted_at`,
`deleted_by=api`, `delete_reason="deleted via API"`).

Ответ `200`: `{"deleted":true}`.

Отказ `403` при активной WORM-защите:

- `legal_hold: true` в `worm_policy` файла;
- `retain_until` в `worm_policy` ещё не наступил.

Проверка выполняется в Java-бине перед SQL-обновлением. `404`, если файл не найден.
Физический объект из S3 не удаляется.

## Legal hold

`POST /api/v1/files/{uuid}/legal-hold`, тело `{"hold": true|false}`.

Доступен только для файлов в режиме `governance`; для `compliance` и файлов без
WORM-режима — `403`. Ответ `200`: `{"legal_hold": true|false}`.

Побочные эффекты: переключение legal hold в S3 (через `MinioClient`) и обновление
`worm_policy.legal_hold` в БД (для файлов не в статусе `DELETED`).

Поле `hold` не валидируется: при теле без него (например, `{}`) hold снимается в S3, а
`worm_policy` может стать `NULL` — см. [known-issues.md](known-issues.md).

## Список бакетов

`GET /api/v1/buckets` → массив объектов `Bucket` (только `is_active=true`, сортировка по
`priority, id`):

```json
{
  "id": "b-hot-01",
  "name": "company-hot-prod-01",
  "alias": "hot",
  "policyId": "hot-30d",
  "endpoint": "",
  "region": "us-east-1",
  "currentSize": 0,
  "objectCount": 0,
  "lastFullAt": null,
  "priority": 0,
  "readOnly": false,
  "createdAt": "…",
  "active": true
}
```

## Создание бакета

`POST /api/v1/buckets`, тело:

| Поле | Обязательное | Описание |
|---|---|---|
| `name` | да | Имя S3-бакета |
| `alias` | да | Алиас (используется в префиксе ключей S3) |
| `policyId` | да | Идентификатор существующей политики из `bucket_policies` |
| `region` | нет | По умолчанию `us-east-1` |

Новый бакет получает `priority=100` (значение `0` зарезервировано за единственным
бакетом по умолчанию и ограничено уникальным индексом). Если режим политики
`compliance` или `governance`, S3-бакет создаётся с включённым Object Lock.

Ответ `200` — созданный объект `Bucket`. Ошибки: `400` (нет обязательных полей, политика
не найдена).

## Миграция бакета

`POST /api/v1/buckets/{id}/migrate`, тело:

| Поле | Обязательное | Описание |
|---|---|---|
| `targetBucketId` | да | Идентификатор целевого бакета; не должен совпадать с исходным |
| `dryRun` | нет | По умолчанию `false` |

Переносится до 1000 файлов в статусе `READY` из исходного бакета (упорядочены по
`created_at`). Для каждого файла: копирование в S3, обновление записи в БД
(транзакционно: `bucket_id`, счётчики исходного и целевого бакетов), удаление объекта из
исходного бакета. Ошибка удаления из исходного бакета логируется как `WARN` и не
прерывает миграцию; ошибка копирования или обновления БД фиксируется в отчёте.

Ответ `200` — отчёт:

```json
{
  "totalFiles": 10,
  "migratedFiles": 9,
  "failedFiles": 1,
  "migratedBytes": 12345,
  "errors": [{"fileUuid": "…", "error": "…"}]
}
```

При `dryRun=true` файлы не переносятся, возвращается отчёт с нулями
(`totalFiles` — количество кандидатов). Ошибки: `400`, `404` (бакет не найден).

## План ротации

`GET /api/v1/rotation-plan` → `{"recommendations": [...]}`. Кандидаты отбираются SQL-запросом:
активные бакеты, заполненные на 85% и выше от `max_size` политики, либо с наступившим
сроком `transition_to_cold_days`. В ответ попадают только бакеты с заполнением выше 85%:

```json
{
  "bucketId": "b-hot-01",
  "currentUsagePercent": 91.4,
  "action": "migrate_to_new",
  "reason": "Bucket company-hot-prod-01 is 91% full"
}
```

## Формат ошибок

Все ошибки `ApiException` возвращаются в теле `{"error":"<message>"}` с
`Content-Type: application/json` и HTTP-статусом из исключения. Прочие исключения не
обрабатываются (пробрасываются) и дают `500` от platform-http; в лог при этом пишется
`Route <routeId> failed: …`.

Коды, объявленные в OpenAPI, но в текущей конфигурации маршрутов недостижимые: `429`
(rate limiting) и `503` (backpressure) — цепочка `direct:protected-upload` не подключена
к REST-маршрутам загрузки (см. [known-issues.md](known-issues.md)).
