# Эксплуатация

Процедуры для оператора сервиса. Предполагается, что приложение запущено по
[quickstart.md](quickstart.md) или развёрнуто аналогично.

## Проверка состояния

```bash
# живость приложения (доступно даже без зависимостей)
curl -s http://localhost:8190/actuator/health

# метрики JVM, Tomcat, Hikari
curl -s http://localhost:8190/actuator/metrics
```

Приложение стартует без доступных PostgreSQL, Redis и MinIO (49 маршрутов Camel
регистрируются, Tomcat поднимается), но все операции с данными при недоступных
зависимостях завершатся `500` с записью `Route <routeId> failed: …` в лог.

Остановка: `SIGTERM` — включён graceful shutdown (`server.shutdown=graceful`), таймаут
соединений Tomcat 30 с.

## Логи

Ключевые сообщения:

| Сообщение | Значение |
|---|---|
| `Route <routeId> failed: <message>` (ERROR) | Необработанный сбой маршрута; клиент получает 500 |
| `Failed to compensate S3 object <bucket>/<key>: …` (WARN) | Не удалось удалить объект из S3 после сбоя записи в БД — остался осиротевший объект |
| `Source S3 cleanup failed after migration for <bucket>/<key>: …` (WARN) | Не удалось удалить объект из исходного бакета после миграции — остался дубль |

Расшифровка идентификаторов `<routeId>` и шагов маршрутов — в [routing.md](routing.md).

## Применение схемы БД

По умолчанию Flyway выключен. Варианты:

1. Запуск с `SPRING_FLYWAY_ENABLED=true` — миграции применяются при старте
   (`V1__init.sql`, затем `V2__domain_constraints.sql`).
2. Ручное применение `psql -f src/main/resources/db/migration/V1__init.sql` и далее
   `V2__domain_constraints.sql`.

Для существующей непустой схемы используется `baseline-on-migrate=true` с
`baseline-version=1`: существующая схема фиксируется как версия 1, применяется только V2.

## Миграция содержимого бакета

Целевая процедура переноса файлов между бакетами:

1. Найдите идентификаторы бакетов:
   `curl -s http://localhost:8190/api/v1/buckets`
2. Оцените объём переноса без изменений:
   `curl -s -X POST http://localhost:8190/api/v1/buckets/<source-id>/migrate -H 'Content-Type: application/json' -d '{"targetBucketId":"<target-id>","dryRun":true}'`
   В отчёте поле `totalFiles` — количество кандидатов (файлы в статусе `READY`, максимум 1000).
3. Выполните перенос: тот же запрос с `"dryRun":false`.
4. Проверьте отчёт: `migratedFiles`, `failedFiles`, `errors`. Файлы с ошибками остаются
   в исходном бакете и могут быть перенесены повторным запуском.
5. Убедитесь, что счётчики бакетов сходятся:
   `current_size` и `object_count` исходного бакета уменьшились, целевого — выросли.

Ограничения: за один вызов переносится не более 1000 файлов; для остатка запустите
миграцию снова. Ошибки удаления из исходного S3-бакета не прерывают миграцию — они
фиксируются в логе как `WARN` (в S3 остаётся дубль объекта).

Откат: выполните обратную миграцию из целевого бакета в исходный тем же способом.

## Ротация при заполнении

```bash
curl -s http://localhost:8190/api/v1/rotation-plan
```

Ответ содержит рекомендации `migrate_to_new` для бакетов, заполненных выше 85% от
`max_size` их политики. Действие по рекомендации — создать новый бакет
(`POST /api/v1/buckets`) и перенести содержимое (см. предыдущий раздел).

## WORM-ограничения в эксплуатации

- Файлы бакета с политикой `worm-7y` защищены retention на 2555 дней в режиме
  `compliance`: удаление запрещено (`403`), legal hold недоступен (`403`).
- Legal hold включается и снимается только для файлов в режиме `governance`.
- Soft delete не удаляет объект из S3 — физическая очистка не автоматизирована;
  таблицы `cleanup_queue` и `file_access_log` приложением не заполняются.
- Object Lock работает только для бакетов, созданных с его поддержкой: `ensureBucket`
  включает Object Lock, если режим политики `compliance` или `governance`. Для бакетов,
  созданных вне приложения, retention-операции завершатся ошибкой S3.

## Диагностика типовых симптомов

| Симптом | Проверить |
|---|---|
| Все запросы дают `500` | Доступность PostgreSQL (`DB_HOST/DB_PORT`), запись `Route … failed` в логе |
| Загрузка даёт `400 routing failed: no default bucket configured` | Нет активного бакета с `priority=0` — проверьте `buckets` в БД (в сид-данных это `b-hot-01`) |
| Загрузка даёт `400 bucket … does not exist` | Имя `bucketName` не совпадает с `buckets.name` |
| Загрузка даёт `413` | Лимит 50 МиБ или `max_object_size` политики |
| Скачивание даёт `500 S3 download returned no stream` | Доступность MinIO (`S3_ENDPOINT`), существование объекта по `s3_key` |
| Миграция даёт `404 bucket not found` | Неверный `sourceBucketId` в пути или `targetBucketId` в теле |
| Flyway не выполняется | Проверьте `SPRING_FLYWAY_ENABLED=true` (по умолчанию выключен) |
| Ошибки подключения к Redis | Redis нужен только `RateLimiter`; при выключенной защитной цепочке сервис работает без него |

## Сборка

```bash
./gradlew compileJava   # успешна
./gradlew bootRun       # запуск приложения
./gradlew build         # падает на компиляции тестов (см. known-issues.md)
```
