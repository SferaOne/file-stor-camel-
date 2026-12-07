# Quickstart

Локальный запуск WORM-хранилища и первая загрузка файла. Все команды выполняются из корня проекта.

## Предварительные требования

- Java 21 (Gradle toolchain подтянет её сам при наличии установленного JDK 21)
- Docker и Docker Compose
- Свободные порты: 5432, 6379, 9000, 9001, 8190

## 1. Поднять инфраструктуру

```bash
docker compose up -d
```

Поднимаются три сервиса:

| Сервис | Образ | Порты | Учётные данные |
|---|---|---|---|
| PostgreSQL 17 | `postgres:17` | 5432 | `postgres`/`postgres`, база `filestorage` |
| Redis 7 | `redis:7-alpine` | 6379 | без пароля |
| MinIO | `minio/minio:latest` | 9000 (API), 9001 (консоль) | `minioadmin`/`minioadmin` |

Дождитесь готовности PostgreSQL — у сервиса есть healthcheck (`pg_isready`).

## 2. Переопределить адреса зависимостей

Значения по умолчанию в `application.yml` указывают на docker-bridge-адреса
(`172.18.0.1:7678`, `172.19.0.1`, `172.22.0.1:9000`), которые не совпадают с портами из
`compose.yaml`. Для локального запуска задайте переменные окружения:

```bash
export DB_HOST=localhost
export DB_PORT=5432
export DB_NAME=filestorage
export DB_USER=postgres
export DB_PASSWORD=postgres
export REDIS_HOST=localhost
export S3_ENDPOINT=http://localhost:9000
```

## 3. Включить миграции схемы

По умолчанию `spring.flyway.enabled=false`. Чтобы Flyway создал таблицы из
`src/main/resources/db/migration/`, запустите приложение с переопределением:

```bash
export SPRING_FLYWAY_ENABLED=true
```

Flyway выполнит `V1__init.sql` (таблицы и сид-данные) и `V2__domain_constraints.sql`
(ограничения статусов и единственного бакета по умолчанию). Параметр
`baseline-on-migrate=true` позволяет применить миграции к уже непустой схеме: она
базируется на версии 1.

Альтернатива — применить SQL-файлы миграций в БД вручную любым клиентом `psql`.

## 4. Запустить приложение

```bash
./gradlew bootRun
```

Ожидаемый результат: в логах — старт Tomcat на порту `SERVER_PORT` (по умолчанию
`8190`) и загрузка 49 Camel-маршрутов из `src/main/resources/camel/` (по шаблону
`classpath:camel/<каталог>/*.yaml` на каждый каталог). Приложение стартует даже без
доступных PostgreSQL, Redis и MinIO, но запросы к данным без них завершатся ошибкой 500.

Проверка готовности:

```bash
curl http://localhost:8190/actuator/health
```

## 5. Загрузить файл

```bash
echo "hello worm" > /tmp/test.txt
curl -s -F "file=@/tmp/test.txt" http://localhost:8190/api/v1/files
```

Ответ — JSON-метаданные загруженного файла. Файл попадает в бакет по умолчанию
(`priority=0`, в сид-данных это `company-hot-prod-01`); SHA-256 считается на сервере.

Пример ответа (сокращён):

```json
{
  "uuid": "3f2b...-...",
  "filename": "test.txt",
  "contentType": "application/octet-stream",
  "size": 11,
  "checksum": "…64 hex-символа…",
  "status": "READY",
  "tags": [],
  "worm": {"mode": "", "retentionDays": 0, "retainUntil": null, "legalHold": false},
  "createdAt": "2026-09-11T12:00:00Z",
  "bucketId": "b-hot-01"
}
```

Чтобы загрузить в конкретный бакет или с тегами:

```bash
curl -s -F "file=@/tmp/test.txt" -F "bucketName=company-worm-prod-01" \
     -F "tags=invoice,2026" http://localhost:8190/api/v1/files
```

Загрузка в `company-worm-prod-01` применит политику `worm-7y`: retention 2555 дней в
режиме `compliance` (S3 Object Lock).

## 6. Получить метаданные и скачать файл

```bash
# метаданные
curl -s http://localhost:8190/api/v1/files/<uuid>

# содержимое
curl -s -o /tmp/out.bin http://localhost:8190/api/v1/files/<uuid>/download
```

## 7. Открыть Swagger UI

- OpenAPI-контракт: http://localhost:8190/openapi.yaml
- Swagger UI: http://localhost:8190/swagger/index.html

Swagger UI подгружает контракт с `/openapi.yaml`; для работы страницы нужен доступ к
`unpkg.com` (библиотека подключается с CDN).

## Что дальше

- Полные контракты эндпоинтов и коды ответов — [api.md](api.md)
- Подход к роутингу и справочник маршрутов — [routing.md](routing.md)
- Схема БД, статусы и WORM-метаданные — [data-model.md](data-model.md)
- Все переменные окружения — [configuration.md](configuration.md)
