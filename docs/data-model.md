# Модель данных

PostgreSQL 17. Схема создаётся миграциями Flyway (`src/main/resources/db/migration/`) либо
вручную теми же SQL-файлами, так как по умолчанию `spring.flyway.enabled=false`.

## Миграции

| Файл | Содержимое |
|---|---|
| `V1__init.sql` | Таблицы, индексы, сид-данные |
| `V2__domain_constraints.sql` | CHECK по статусам, уникальный индекс дефолтного бакета, `audit_event` |

`baseline-on-migrate=true`, `baseline-version=1` — миграции можно применять к уже
существующей схеме: она базируется как версия 1.

## Таблицы

### `bucket_policies`

Политики хранения, на которые ссылаются бакеты.

| Колонка | Тип | По умолчанию | Описание |
|---|---|---|---|
| `id` | varchar(100) PK | | Идентификатор политики |
| `storage_class` | varchar(50) | `STANDARD` | Класс хранения |
| `worm_mode` | varchar(20) | `''` | `''`, `governance` или `compliance` |
| `default_retention_days` | integer | `0` | Срок retention для новых объектов (0 — без retention) |
| `max_object_size` | bigint | `52428800` | Лимит размера объекта, байт |
| `transition_to_cold_days` | integer | `0` | Порог перевода в холодное хранение |
| `max_size` | bigint | `107374182400` | Ёмкость бакета, байт (порог ротации 85%) |
| `created_at` | timestamptz | `now()` | |

### `buckets`

| Колонка | Тип | По умолчанию | Описание |
|---|---|---|---|
| `id` | varchar(100) PK | | Например `b-hot-01` |
| `name` | varchar(63) UNIQUE | | Имя S3-бакета |
| `alias` | varchar(100) | | Префикс ключей S3 |
| `policy_id` | varchar(100) FK → `bucket_policies` | | Политика |
| `endpoint` | varchar(255) | | Пусто при использовании общего endpoint |
| `region` | varchar(100) | `us-east-1` | |
| `current_size` | bigint | `0` | Суммарный размер объектов (счётчик приложения) |
| `object_count` | bigint | `0` | Количество объектов (счётчик приложения) |
| `last_full_at` | timestamptz | | |
| `priority` | integer | `100` | `0` — единственный бакет по умолчанию |
| `read_only` | boolean | `false` | |
| `created_at` | timestamptz | `now()` | |
| `is_active` | boolean | `true` | |

Ограничение `V2`: уникальный частичный индекс `idx_one_default_bucket on buckets(priority) where priority = 0` — гарантирует единственный бакет по умолчанию.

### `files_worm`

Метаданные файлов с WORM-политикой.

| Колонка | Тип | Описание |
|---|---|---|
| `uuid` | uuid PK | Идентификатор файла |
| `filename` | varchar(1024) | Имя файла (`/` заменяется на `_`) |
| `content_type` | varchar(255) | MIME-тип |
| `size` | bigint | Размер; CHECK `size <= 52428800` |
| `checksum` | char(64) | SHA-256 hex |
| `status` | varchar(20) | CHECK: `CREATED`, `UPLOADING`, `READY`, `DELETING`, `DELETED`, `ERROR` |
| `entity_type`, `entity_id` | varchar(255) | Привязка к бизнес-сущности (приложением не заполняются) |
| `tags` | jsonb | Массив строк, `[]` |
| `bucket_id` | varchar(100) FK → `buckets` | Бакет |
| `s3_key` | varchar(2048) | Ключ объекта: `<alias>/<yyyy/MM/dd>/<uuid>_<filename>` |
| `worm_policy` | jsonb | WORM-метаданные (см. ниже) |
| `created_at` | timestamptz | |
| `deleted_at` | timestamptz | Момент soft delete |
| `deleted_by` | varchar(255) | Например `api` |
| `delete_reason` | text | Например `deleted via API` |

Индексы: `idx_files_bucket_status (bucket_id, status)`, `idx_files_created (created_at)`.

### `bucket_assignments`

Правила маршрутизации загрузок по условиям (`conditions jsonb`, `priority`,
`is_active`). Приложением не используется — выбор бакета идёт по `bucketName` или
`priority=0`.

### `file_access_log`

Журнал доступа, партиционирован по `accessed_at` (диапазоны), есть дефолтная партиция
`file_access_log_default`. Колонки: `id bigserial`, `file_uuid FK`, `action`,
`accessed_at`, `principal`. Приложением не заполняется.

### `cleanup_queue`

Очередь очистки: `id`, `file_uuid FK`, `reason`, `created_at`, `processed_at`.
Приложением не используется.

### `audit_event` (V2)

`id bigserial PK`, `object_id uuid`, `operation varchar(50)`, `status varchar(20)`,
`message text`, `created_at`. Приложением не заполняется.

## Статусы файла

`CREATED → UPLOADING → READY → DELETING → DELETED`, плюс `ERROR`.

В приложении реально используются:

- `UPLOADING` — записывается при вставке (`insert.sql`);
- `READY` — атомарный переход `UPLOADING → READY` в той же транзакции после успешного
  сохранения (`transition-state.sql`);
- `DELETING` — устанавливается soft delete (`soft-delete.sql`);
- `READY` — условие выборки файлов для миграции (`migration-files.sql`).

## WORM-метаданные

`worm_policy` (jsonb) формируется при загрузке в `FileRouteSupport.prepareUpload`:

```json
{
  "mode": "compliance",
  "retention_days": 2555,
  "retain_until": "2033-09-11T12:00:00Z",
  "legal_hold": false
}
```

- `mode` — из `worm_mode` политики бакета; пустая строка сохраняется как есть, но в S3
  передаётся как `governance` (`wormMode`-заголовок).
- `retain_until` заполняется, только если `default_retention_days > 0`; иначе пустая
  строка. В S3 объект кладётся с retention через `s3AdvancedAdapter.putWithRetention`.
- `legal_hold` переключается эндпоинтом legal-hold (`legal-hold.sql` обновляет ключ
  `legal_hold` через `jsonb_set`).

Проверки WORM при удалении и legal hold читают этот JSON:

- Java-бин (`FileRouteSupport.checkWorm`) проверяет ключи `legal_hold` и `retain_until`;
- SQL-условие в `soft-delete.sql` проверяет ключ `retention_until` — имя не совпадает с
  фактически записываемым `retain_until`, поэтому SQL-уровень защиты не срабатывает
  (см. [known-issues.md](known-issues.md)).

## Сид-данные (V1)

Политики:

| id | worm_mode | retention | max_object_size | transition_to_cold | max_size |
|---|---|---|---|---|---|
| `worm-7y` | `compliance` | 2555 дней | 50 МиБ | 0 | 100 ГиБ |
| `hot-30d` | `''` | 0 | 50 МиБ | 30 | 100 ГиБ |
| `cold-archive` | `''` | 0 | 50 МиБ | 365 | 100 ГиБ |

Бакеты:

| id | name | alias | policy | priority |
|---|---|---|---|---|
| `b-worm-01` | `company-worm-prod-01` | `worm` | `worm-7y` | 100 |
| `b-hot-01` | `company-hot-prod-01` | `hot` | `hot-30d` | 0 (по умолчанию) |

## SQL-слой

Запросы вынесены в файлы `src/main/resources/sql/{file,bucket}/*.sql` и подключаются
маршрутами `camel/db/*.yaml` через компонент `sql` (`classpath:sql/...`). Параметры
подставляются из заголовков обмена через simple-выражения
(`:#${header.fileId}`) либо именованные параметры (`:#fileId` в `transition-state.sql`).

Особенности:

- `find-default.sql` выбирает единственный активный незаблокированный бакет
  с `priority=0` — иначе загрузка без `bucketName` даёт `400`.
- `decrement-source.sql`/`increment-target.sql` используют `greatest(..., 0)`, чтобы
  счётчики не уходили в минус.
- `rotation-plan.sql` отбирает бакеты, заполненные на ≥85% `max_size`, либо с
  наступившим `transition_to_cold_days`; Java-бин оставляет в ответе только первые
  (см. [known-issues.md](known-issues.md)).
