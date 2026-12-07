# Конфигурация

Все параметры заданы в `src/main/resources/application.yml`; секреты и адреса выносятся
в переменные окружения.

## Переменные окружения

### Приложение

| Переменная | По умолчанию | Описание |
|---|---|---|
| `SERVER_PORT` | `8190` | Порт Tomcat; graceful shutdown включён |
| `API_KEY` | `dev-key-change-in-production` | Значение `storage.api-key`. **Нигде не проверяется** (см. [known-issues.md](known-issues.md)) |

### PostgreSQL

| Переменная | По умолчанию | Описание |
|---|---|---|
| `DB_HOST` | `172.18.0.1` | Хост БД |
| `DB_PORT` | `7678` | Порт БД (для `docker compose` нужен `5432`) |
| `DB_NAME` | `file_stor_v1` | Имя базы (в `compose.yaml` — `filestorage`) |
| `DB_USER` | `postgres` | Пользователь |
| `DB_PASSWORD` | `postgres` | Пароль |
| `DB_SSLMODE` | `disable` | Режим SSL в JDBC URL |

Пул Hikari: `maximum-pool-size=25`, `minimum-idle=5`.

### Flyway

| Параметр | Значение | Описание |
|---|---|---|
| `spring.flyway.enabled` | `false` (переопределяется `SPRING_FLYWAY_ENABLED=true`) | Применение миграций при старте |
| `baseline-on-migrate` | `true` | Разрешает миграцию непустой схемы |
| `baseline-version` | `1` | Существующая схема базируется как V1 |

### Redis

| Переменная | По умолчанию | Описание |
|---|---|---|
| `REDIS_HOST` | `172.19.0.1` | Хост Redis (используется только `RateLimiter`) |
| `REDIS_PORT` | `6379` | Порт |

### S3 / MinIO

Один и тот же набор переменных подставляется и в `storage.s3.*` (для `MinioClient` из
`Config`), и в `camel.component.minio.*` (для компонента `camel-minio`).

| Переменная | По умолчанию | Описание |
|---|---|---|
| `S3_ENDPOINT` | `http://172.22.0.1:9000` | Endpoint S3/MinIO |
| `S3_REGION` | `us-east-1` | Регион |
| `S3_ACCESS_KEY` | `minioadmin` | Access key |
| `S3_SECRET_KEY` | `minioadmin` | Secret key |
| `S3_USE_SSL` | `false` | HTTPS. Для `MinioClient` схема пересобирается из этого флага даже если endpoint уже содержит схему |

### Rate limiting (`storage.rate-limit`)

| Переменная | По умолчанию | Описание |
|---|---|---|
| `RL_RPS` | `10` | Скорость токенного ведра, запросов/с |
| `RL_BURST` | `20` | Ёмкость ведра |
| `RL_WINDOW_SEC` | `60` | Окно скользящего лимита в Redis |
| `RL_MAX_REQUESTS` | `100` | Максимум запросов за окно |

Применяется только в цепочке `direct:protected-upload`, которая сейчас не подключена
к REST-маршрутам (см. [known-issues.md](known-issues.md)).

### Backpressure (`storage.backpressure`)

| Переменная | По умолчанию | Описание |
|---|---|---|
| `BP_MAX_CONCURRENT` | `20` | Ёмкость семафора одновременных обработок |
| `BP_QUEUE_SIZE` | `100` | Объявлено, но бином не используется |
| `BP_MAX_WAIT_SEC` | `5` | Ожидание семафора до ошибки 503 |

Также применяется только в `direct:protected-upload`.

### Multipart

`spring.servlet.multipart.max-file-size=max-request-size=50MB`. Дополнительный
абсолютный лимит 50 МиБ проверяется в `FileRouteSupport.prepareUpload`, а также лимит
`max_object_size` политики бакета.

Параметр `storage.max-file-size` присутствует в `application.yml` и в
`StorageProperties`, но не используется: предел 50 МиБ задан константой
`FileRouteSupport.ABSOLUTE_MAX`.

## Конфигурация Camel

Полное описание загрузки маршрутов, контракта обмена и справочник маршрутов — в
[routing.md](routing.md).

```yaml
camel:
  main:
    routes-include-pattern: classpath:camel/bucket/*.yaml,classpath:camel/checksum/*.yaml,...
  dataformat:
    jackson:
      module-class-names: com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
      disable-features: WRITE_DATES_AS_TIMESTAMPS
```

- `routes-include-pattern` — загружаются YAML-маршруты из `src/main/resources/camel/`,
  по одному шаблону `classpath:camel/<каталог>/*.yaml` на каждый каталог. Рекурсивная
  маска `camel/**/*.yaml` в Spring Boot fat jar не работает: из-за CAMEL-23370 вложенные
  URL теряют подкаталог, и старт падает с
  `No input stream for: nested:...!/camel/<файл>.yaml`. При добавлении нового каталога
  с маршрутами шаблон нужно дописать; список должен оставаться в одну строку, потому что
  Camel не удаляет пробелы после запятых.
- Глобальные опции `CamelJacksonEnableTypeConverter` и `CamelJacksonTypeConverterToPojo`
  включают конвертацию JSON-тел в record'ы (`CreateBucket`, `MigrationRequest`).
- `JavaTimeModule` нужен для сериализации `Instant`; даты отдаются строками ISO-8601.

## Circuit breaker'ы (Resilience4j)

Объявлены три конфигурации, все с одинаковыми параметрами
(`failure-rate-threshold: 50`, `sliding-window-size: 20`,
`wait-duration-in-open-state: 10000` мс):

| Конфигурация | Маршрут |
|---|---|
| `s3CB` | `s3-circuit-breaker` (`direct:s3-protected`) |
| `postgresCB` | `postgres-circuit-breaker` (`direct:postgres-protected`) |
| `redisCB` | `redis-circuit-breaker` (`direct:redis-protected`) |

Маршруты объявлены, но не вызываются, а их внутренние конечные точки
(`direct:s3-call`, `direct:postgres-call`, `direct:redis-call`) не определены
(см. [known-issues.md](known-issues.md)).

## Actuator

Открыты эндпоинты: `health`, `info`, `metrics` (`management.endpoints.web.exposure.include`).
