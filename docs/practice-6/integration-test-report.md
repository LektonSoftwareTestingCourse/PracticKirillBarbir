## 1. Граница уровней

| Проверка | Unit, модуль 4 | Интеграционные `*IT`, модуль 6 | Почему так |
|---|---|---|---|
| Логика авторизации: статус, срок, баланс, откат | `AuthServiceImplTest` | — | Чистая бизнес-логика, БД не нужна |
| Атомарный апсерт `upsertLimitUsage` | Мок возвращает `0` или `1` | `LimitUsageRepositoryIT` | Мок не проверяет `INSERT ... ON CONFLICT ... WHERE` и ограничения `limit_usage` |
| Сохранение карт и индекс `uk_cards_pan` | Моки `CardRepository` | `CardRepositoryIT` | Нужен реальный PostgreSQL 16 для Flyway `V5.1`–`V5.8` и частичного индекса |
| Очереди и DLQ для битых сообщений | — | `TransactionLogDlqIT` | Нужен реальный RabbitMQ, сериализация и связка с DLX и DLQ |
| Цепочка `Switch → Authorization → CMS / Logger` | Моки клиентов в `switch` | `TransactionChainIT` | Проверяем реальные HTTP, SQL и AMQP вызовы между сервисами |

Схема `authorization`: таблицу `limit_usage` создаёт Hibernate через `ddl-auto: update`, а через Flyway в сервисе идёт только `V3.1__create_rrn_seq.sql`. Поэтому `LimitUsageRepositoryIT` проверяет совпадение сущности `LimitUsage` и нативного SQL с PostgreSQL, а не табличные миграции.

Почему H2 это не поймал бы: миграция `V5.8__optimize_indexes_by_ignoring_unused_data.sql` создаёт частичный индекс `CREATE UNIQUE INDEX uk_cards_pan ON cards (pan) WHERE cards.status != 'DELETED';`. H2 не поддерживает индексы с условием `WHERE` и падает при запуске Flyway. Если отключить Flyway и создать схему через Hibernate с `ddl-auto=create-drop`, H2 сделает обычный уникальный индекс по `pan`:
- round-trip и проверка дубликата активного PAN на H2 пройдут и скроют проблему;
- повторное создание карты с PAN от удалённой карты со статусом `DELETED` на H2 упадёт с ошибкой уникальности, а реальный PostgreSQL 16 разрешит создать новую карту.

Локально H2 не запускался и в офлайн-кэше Maven отсутствует. Все прогоны шли только на `postgres:16-alpine` в Testcontainers.

## 2. Persistence-checklist

| Проверка | Класс | Что проверяется |
|---|---|---|
| Round-trip: Java → SQL → Java | `CardRepositoryIT`, `LimitUsageRepositoryIT` | Сохранение и чтение полей карты — `pan`, `bin`, `expiryDate`, `status`, лимитов и баланса, а также сумм в `limit_usage` |
| Ограничения целостности | `CardRepositoryIT`, `LimitUsageRepositoryIT` | `PanCollisionException` на дубликате активного PAN, повторное использование PAN после `DELETED`, уникальность по паре `pan` и `usage_date` |
| Миграции на чистой БД | `CardRepositoryIT`, `TransactionLogDlqIT`, `TransactionChainIT` | Накат `V5.1`–`V5.8` и `V1`–`V2` с нуля на пустом `postgres:16-alpine` при `ddl-auto: validate` |
| Диалектные запросы PostgreSQL | `LimitUsageRepositoryIT` | Нативный SQL: `gen_random_uuid()`, `DATE_TRUNC` и `INSERT ... ON CONFLICT ... WHERE` |
| Транзакционность | Все `*IT` | В `@DataJpaTest` авто-rollback отключён через `Propagation.NOT_SUPPORTED`, апсерты в `LimitUsageRepositoryIT` запускаются через `TransactionTemplate` |

## 3. Стратегия изоляции

- Контейнеры `postgres:16-alpine` и `rabbitmq:3.13-management` вынесены в `static`-поля `@Container` внутри каждого класса. Они стартуют один раз на класс, без общего singleton на весь набор тестов.
- Перед каждым тестом в `@BeforeEach` таблицы PostgreSQL очищаются через `TRUNCATE ... RESTART IDENTITY CASCADE`, при этом справочник `bin_issuers` из `V5.2` сохраняется. В RabbitMQ перед тестом очищаются очереди `transaction-log` и `transaction-log-dlq`.
- Для `PAN`, `STAN`, `RRN` и `UUID` используются счётчики `AtomicInteger` и генератор случайных UUID, поэтому тесты не пересекаются по ключам.
- Асинхронные проверки сделаны через `Awaitility` с ожиданием до 5 секунд и шагом 100 мс, без `Thread.sleep`. В `TransactionLogDlqIT` обменник DLX и очередь `transaction-log-dlq` создаются через `@TestConfiguration`, так как в приложении их объявляет `Switch`, а сообщение из DLQ забирается сразу до истечения TTL в 60 секунд.

## 4. Диаграмма цепочки задания 3

```mermaid
flowchart LR
    Test["TransactionChainIT"] -->|"POST /api/internal/route"| SW["Switch"]
    SW -->|"POST /api/internal/authorize"| AUTH["Authorization"]
    AUTH -->|"GET /api/cards/{pan}, POST /api/cards/{pan}/reserve"| CMS["Card Management"]
    AUTH -->|"GET /api/bin/400000 - unmanaged"| WM_BIN["WireMock: BIN-lookup"]
    SW -->|"POST /api/simulator/merchant/fee - unmanaged"| WM_MERCH["WireMock: Merchant Acquirer"]
    SW -->|"publish - managed"| RMQ[("RabbitMQ 3.13")]
    RMQ -->|"consume transaction-log"| TL["Transaction Logger"]
    CMS -->|"SQL - managed"| PG[("PostgreSQL 16")]
    AUTH -->|"SQL - managed"| PG
    TL -->|"SQL - managed"| PG
    Test -.->|"SQL-проверка следов"| PG
```

- Managed-зависимости: `PostgreSQL 16` на образе `postgres:16-alpine` и `RabbitMQ 3.13` на образе `rabbitmq:3.13-management` в Testcontainers.
- Unmanaged-зависимости: внешние HTTP-сервисы `BIN-lookup` и `Merchant Acquirer` заменены на заглушки WireMock.
- Сервисы цепочки: `Card Management`, `Authorization`, `Transaction Logger` и `Switch` запускаются в `@BeforeAll` из собранных JAR-файлов на свободных портах.

## 5. Запуск тестов

| Задание | Класс | Что проверяется |
|---|---|---|
| 1 | `CardRepositoryIT` | Round-trip, индекс `uk_cards_pan` для активной и удалённой карты, миграции `V5.1`–`V5.8` |
| 2 | `LimitUsageRepositoryIT` | Первая вставка, накопление сумм, отказ при превышении дневного лимита |
| 3 | `TransactionChainIT` | Полный проход `Switch → Authorization → Card Management / Logger` с PostgreSQL, RabbitMQ и WireMock |
| 4 | `TransactionLogDlqIT` | Уход битого JSON в `transaction-log-dlq` и продолжение обработки обычных сообщений |

Команда для запуска:

```bash
mvn -f services/pom.xml -Pintegration-tests verify
```
