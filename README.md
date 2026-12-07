# File Storage — Java 21 / Spring Boot / Apache Camel YAML

WORM-хранилище файлов: метаданные в PostgreSQL, объекты в MinIO/S3, оркестрация целиком на
Camel YAML DSL. Spring MVC-контроллеров нет — HTTP принимают маршруты `platform-http`.

## Стек

| Компонент | Версия / реализация |
|---|---|
| Java | 21 (Gradle toolchain) |
| Spring Boot | 3.5.5 |
| Apache Camel | 4.18.0: `yaml-dsl`, `platform-http`, `sql`, `minio`, `jackson`, `resilience4j`, `rest-openapi` |
| PostgreSQL | 17 в `compose.yaml`; Camel SQL + JDBC, Hikari (max 25) |
| Объектное хранилище | MinIO (`camel-minio`) + прямой `MinioClient` для Object Lock |
| Redis | 7-alpine, скользящее окно лимита |
| Flyway | версия из BOM Spring Boot; по умолчанию `spring.flyway.enabled=false` |
| Сборка | Gradle (обёртка `./gradlew`) |

## Как устроен роутинг

HTTP принимают маршруты `platform-http`; каждый сценарий — отдельный маршрут YAML DSL,
который вызывает адаптеры через `direct:db-*` и `direct:s3-*`. Данные между маршрутами
передаются заголовками обмена, SQL-тексты лежат в `src/main/resources/sql/`, операции с
S3 — только в `camel/storage/s3.yaml`. Подробно —
[docs/routing.md](docs/routing.md).

## Документация

| Документ | Для чего |
|---|---|
| [docs/quickstart.md](docs/quickstart.md) | Поднять локально и выполнить первую загрузку файла |
| [docs/api.md](docs/api.md) | Контракты эндпоинтов, заголовки, коды ответов |
| [docs/architecture.md](docs/architecture.md) | Слои, распределение маршрутов, потоки данных |
| [docs/routing.md](docs/routing.md) | Подход к роутингу на Camel, контракт обмена, справочник всех 49 маршрутов |
| [docs/configuration.md](docs/configuration.md) | `application.yml`, переменные окружения |
| [docs/data-model.md](docs/data-model.md) | Таблицы, статусы, WORM-метаданные, сид-данные |
| [docs/operations.md](docs/operations.md) | Эксплуатация, миграция бакетов, диагностика |
| [docs/known-issues.md](docs/known-issues.md) | Что объявлено в коде, но не подключено |

## Что работает сейчас

Загрузка и выдача файлов с SHA-256, выбор бакета по имени или по умолчанию (`priority=0`),
S3 Object Lock retention по политике бакета, legal hold в режиме `governance`, soft delete с
проверкой WORM, создание и листинг бакетов, миграция до 1000 файлов с `dryRun`, план ротации при
заполнении выше 85%, OpenAPI-контракт и Swagger UI из Camel-маршрутов. Детали и границы —
в [архитектуре](docs/architecture.md) и [API](docs/api.md).

## Что не работает, хотя описано в коде

- Аутентификации нет: `storage.api-key` не читается ни одним классом, `X-API-Key` нигде не сверяется.
- Rate limiting и backpressure не применяются: REST-маршруты загрузки идут напрямую в `direct:upload-file`,
  а не в `direct:protected-upload`.
- Circuit breaker'и S3/Postgres/Redis объявлены, но не вызываются, а их внутренние эндпоинты
  (`direct:s3-call`, `direct:postgres-call`, `direct:redis-call`) не определены.
- `direct:api-error` определён, но ни один маршрут в него не заходит.
- Проверка SHA-256 при скачивании не работает: ожидаемая сумма не передаётся в
  `file-verify-checksum`, и `verifyChecksum: true` даёт `500`.
- `./gradlew build` падает на компиляции `ApiKeyFilterTest` (класс `api.SecurityFilter` отсутствует).

Полный список с доказательствами и способом закрытия — [docs/known-issues.md](docs/known-issues.md).

## Быстрый запуск

```bash
docker compose up -d
./gradlew bootRun
```

Полная последовательность со схемой БД и переменными окружения — в [docs/quickstart.md](docs/quickstart.md).
Значения по умолчанию в `application.yml` указывают на хосты `172.18.0.1`/`172.19.0.1`/`172.22.0.1`,
поэтому для `docker compose` их нужно переопределить.

## Проверено и не проверено

Проверено статически и по логам старта: `./gradlew compileJava` успешен; приложение стартует
(49 маршрутов Camel, Tomcat на 8190) даже без доступных PostgreSQL, Redis и MinIO.

Не проверено: выполнение запросов к живому хранилищу (контейнеры не поднимались), а также
поведение неподключённых маршрутов. `./gradlew build` и `./gradlew test` сейчас падают на
компиляции тестов.

## Исторические документы

[README-CAMEL-ARCHITECTURE.md](README-CAMEL-ARCHITECTURE.md), [RESTORATION-AUDIT.md](RESTORATION-AUDIT.md),
[FINAL-BUSINESS-LOGIC-AUDIT.md](FINAL-BUSINESS-LOGIC-AUDIT.md), [PRODUCTION-HARDENING-AUDIT.md](PRODUCTION-HARDENING-AUDIT.md),
[MIGRATION-API-CAMEL-NATIVE.md](MIGRATION-API-CAMEL-NATIVE.md), [MIGRATION-NEXT-STAGE.md](MIGRATION-NEXT-STAGE.md) —
карта переноса логики из исходного Go-сервиса и чек-листы миграции. Часть утверждений в них
не соответствует текущему коду; актуальное состояние описано в `docs/`.
