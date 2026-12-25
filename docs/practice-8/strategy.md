# Финальная тестовая стратегия: СМП

## 1. Контекст и цель тестирования

Объект тестирования - СМП: 11 микросервисов на Spring Boot с React-интерфейсом, PostgreSQL и RabbitMQ, синхронная цепочка авторизации и асинхронный контур логирования и уведомлений. За семестр построена многоуровневая проверка: unit, API, интеграционные, E2E-тесты и нагрузочный smoke.

В отличие от стратегии практики 2, которая охватывала только два сервиса до написания тестов и исключала брокер и нагрузку, текущая стратегия опирается на фактические наборы тестов всех сервисов, баг-репорты BR-001 - BR-004, покрытие `jacoco.xml` и замер под нагрузкой 10 RPS.

## 2. Карта покрытия

Ветка practice-8 основана на practice-7; интеграционные тесты и их отчёт находятся на ветке practice-6.

| Требование или сервис | Unit | API | Интеграционные | E2E | Нагрузка |
|---|---|---|---|---|---|
| `gateway`: валидация, маскирование, rate limit | `services/gateway/src/test` | `HealthApiTest`, `ValidationApiTest`, `TransactionAuthorizationApiTest` | - | `SmpE2eTest`, `EndToEndChainApiTest` | `load-report.md` - p95 = 26,9 мс, 0% ошибок |
| `switch`: маршрутизация по BIN, публикация в RMQ, откат 0400 | `services/switch/src/test` | `InternalServicesApiTest` | `TransactionChainIT` | `SmpE2eTest`, `RabbitMQAsyncE2eTest`, `e2e-report.md` | `load-report.md` - p95 = 25,1 мс |
| `authorization`: статусы, срок, лимиты, баланс, откат | `AuthServiceImplTest` | `TransactionAuthorizationApiTest`, `InternalServicesApiTest` | `LimitUsageRepositoryIT`, `TransactionChainIT` | `SmpE2eTest`, `e2e-report.md` | `load-report.md` - p95 = 16,4 мс, БД avg 9,27 мс |
| `card-management`: карты, Luhn, бронь, откат, Outbox | `services/card-management/src/test` | `CardManagementApiTest` | `CardRepositoryIT`, `TransactionChainIT` | `SmpE2eTest`, `NotificationServiceE2eTest`, `e2e-report.md` | `load-report.md` - 50 карт, p95 = 5,6 мс, 4 333 `outbox_event` |
| `transaction-logger`: приём, поиск, CSV, DLQ | - | `TransactionSearchApiTest`, `DashboardApiTest`, `AsynchronousEffectsApiTest`, `InternalServicesApiTest` | `TransactionLogDlqIT`, `TransactionChainIT` | `SmpE2eTest`, `RabbitMQAsyncE2eTest`, `e2e-report.md` | `load-report.md` - Ready = 0, DLQ = 0, 3 378 tx |
| `bin-lookup` и `notification-service` | - | - | `TransactionChainIT` | `BinLookupE2eTest`, `NotificationServiceE2eTest` | `load-report.md` - `card-notifications` Ready = 0, 10/s |
| Симуляторы и `dashboard` | ESLint и Vite build в `ci.yml` | `SimulatorApiTest`, `DashboardApiTest` | - | - | Генератор `start-continuous` и `stop` в `load-report.md` |

## 3. Карта рисков

| ID | Событие и последствие | Вероятность | Влияние | Обоснование | Чем закрыт |
|---|---|:---:|:---:|---|---|
| R-1 | Повторный `rollback` по одному `rrn` зачисляет возврат повторно и ведёт к финансовым потерям | сред. | **крит.** | Дефект подтверждён в сборке с багами как BR-004 | `SmpE2eTest` - `sc004RollbackAndIdempotency` |
| R-2 | Отказ авторизации 51 или 61 меняет баланс, создаёт бронь или увеличивает `limit_usage` | сред. | выс. | Стык `authorization` и `card-management` проявил баги BR-001 и BR-002 при корректном HTTP 200 | `SmpE2eTest` и `AsynchronousEffectsApiTest` |
| R-3 | Потеря записи в `transaction-logger` при сбое брокера или отказе 61 лишает аудита спорных операций | сред. | выс. | Асинхронная очередь и ветка отказов уже дали дефект BR-003 | `SmpE2eTest`, `RabbitMQAsyncE2eTest`, `TransactionLogDlqIT`, `load-report.md` |
| R-4 | Гонка при параллельных списаниях по одной карте даёт превышение баланса или лимита | сред. | **крит.** | В `architecture.md` описана неатомарность чтения и резерва, а E2E последовательны | **Не закрыт** - нагрузка шла по пулу из 50 карт с запасом |
| R-5 | Рост задержки p95 и очереди `transaction-log` при пиках нагрузки или нехватке пулов БД `HikariCP` | сред. | выс. | Сервисы цепочки и консьюмер `transaction-logger` работают с PostgreSQL через пулы `HikariCP`, поэтому перегрузка БД замедляет ответы и разбор очереди | Частично: `load-report.md` на 10 RPS и `TransactionAuthorizationApiTest` на 429 |
| R-6 | Дефекты отображения транзакций и графиков в `dashboard` | выс. | низк. | UI-тесты отсутствуют, в CI есть только ESLint и сборка, но данные расчётов не затрагиваются | **Не закрыт** - ручная проверка и статический линтинг |

## 4. Сводка дефектов

По итогам прогона `SmpE2eTest` против сборки `docker-compose.practice-7-bugs.yml` и отчёта `e2e-report.md` зафиксированы 4 дефекта:

| BR-NNN | Заголовок | Severity | Звено проявления | Статус |
|---|---|---|---|---|
| BR-004 | Повторный `rollback` по тому же `rrn` возвращает 200 вместо 409 и дважды зачисляет возврат | **Blocker** | Ответ, данные и асинхронный след - 2 `CardServiceRollbackEvent` | Открыт в бажной сборке, SC-004 зелёный на основной сборке |
| BR-001 | При отказе 51 баланс уходит в минус, создаётся бронь `RESERVED` и начисляется `limit_usage` | **Blocker** | Данные и асинхронный след | Открыт в бажной сборке, SC-002 зелёный на основной сборке |
| BR-002 | При отказе 61 в `limit_usage` записывается сумма, блокирующая последующие покупки | Major | Данные - таблица `limit_usage` | Открыт в бажной сборке, SC-003 зелёный на основной сборке |
| BR-003 | Сервис `switch` не публикует отклонённые транзакции с кодом 61 в очередь `transaction-log` | Major | Асинхронный след | Открыт в бажной сборке, SC-003 зелёный на основной сборке |

Три из четырёх дефектов не видны по ответу `gateway`: ответ 200 `DECLINED` был корректным, а ошибки вскрылись только при проверке таблиц БД и асинхронного следа.

## 5. Метрики

### Allure-отчётность

Allure настроен для сервисов, `api-tests` и `e2e-tests` с сохранением истории между запусками и выгрузкой артефактов отчёта:

- CI Pipeline - 3 успешных прогона с историей Trend: https://github.com/LektonSoftwareTestingCourse/PracticKirillBarbir/actions/runs/51740910802, https://github.com/LektonSoftwareTestingCourse/PracticKirillBarbir/actions/runs/51741322965, https://github.com/LektonSoftwareTestingCourse/PracticKirillBarbir/actions/runs/51742689691 - артефакты `allure-report-gateway`, `allure-report-switch`, `allure-report-authorization`, `allure-report-card-management`, `allure-report-api-tests`.
- Practice Run - 2 успешных E2E-прогона с историей Trend: https://github.com/LektonSoftwareTestingCourse/PracticKirillBarbir/actions/runs/51744333311, https://github.com/LektonSoftwareTestingCourse/PracticKirillBarbir/actions/runs/51745448340 - артефакт `allure-report-e2e`.

### Тренд покрытия по jacoco.xml

Значения branch coverage по 3 запускам CI Pipeline в ветке practice-8, артефакты `jacoco-report-*`:

| Модуль | Запуск 15 - 51740910802 | Запуск 16 - 51741322965 | Запуск 17 - 51742689691 | Ветки и основные пробелы |
|---|---:|---:|---:|---|
| `switch` | **86,11%** | **86,11%** | **86,11%** | 62 / 72; проходит порог 70%, не покрыт `RetryFactory` 0/4 |
| `gateway` | 20,48% | 20,48% | 20,48% | 34 / 166; WebFlux-фильтры `CircuitBreakerFilter` и `TransactionRateLimitFilter` без unit-тестов |
| `authorization` | 16,67% | 16,67% | 16,67% | 18 / 108; ядро `AuthServiceImpl` 18/20, HTTP-клиенты и контроллер без unit-тестов |
| `card-management` | 6,85% | 6,85% | 6,85% | 15 / 219; покрыты `LuhnValidator` 13/14 и `OutboxEventProcessorImpl` 2/2, `CardServiceImpl` 0/32 без unit-проверок |
| Прочие 5 сервисов | 0% | 0% | 0% | В `transaction-logger`, `bin-lookup`, `terminal-simulator`, `merchant-acquirer` и `notification-service` unit-тесты в CI не заданы |

Покрытие между прогонами 15, 16 и 17 на ветке practice-8 остаётся стабильным, так как состав unit-тестов не менялся: высокий процент сфокусирован в ядре маршрутизации `switch` 86,11% и в `AuthServiceImpl` 90%, тогда как фильтры, контроллеры, мапперы и `CardServiceImpl` остаются красной зоной на unit-уровне. По закону Гудхарта низкий unit-процент в `card-management` и `transaction-logger` не компенсируется, а защита от ошибок состояния вроде BR-004 обеспечивается API- и E2E-проверками.

### Нагрузочный smoke

| Метрика | Порог | Факт на 10 RPS за 338 с и 3 378 tx | Статус |
|---|---|---|---|
| Latency p95 | < 2 с | **26,9 мс** на `gateway`, p50 = 20,1 мс, p99 = 32,1 мс | **Пройден** |
| Error rate | < 1% | **0,00%**, все 3 378 операций `APPROVED` | **Пройден** |
| Throughput | = 10 RPS | **9,98 RPS** по метрикам `gateway` | **Пройден** |
| Лаг асинхронного следа | Без роста backlog | Ready = 0, Unacked = 0, DLQ = 0, дренаж мгновенный | **Пройден** |

Под штатным потоком 10 RPS система работает с запасом более 60x по задержке и без накопления очередей, подробности в `load-report.md`.

## 6. Что осталось непроверенным

1. Гонка при одновременных запросах на одну карту не проверялась в последовательных E2E-тестах и при пуле из 50 карт в нагрузке; остаточный риск R-4 - возможно двойное списание или выход за дневной лимит.
2. Браузерный интерфейс в `services/dashboard` проверяется только через ESLint и сборку без автотестов UI и WebSocket; остаточный риск R-6 - ошибки отображения статистики.
3. Порог насыщения и длительная нагрузка не измерялись, проверены только 10 RPS за 5,6 мин; остаточный риск - неизвестен запас до насыщения пула `HikariCP` и деградации индексов БД.
4. Отказоустойчивость PostgreSQL и `bin-lookup` под потоком не тестировалась, проверялся только сбой RabbitMQ; остаточный риск - каскадные таймауты при сбое БД.
5. В быстром пайплайне `ci.yml` тесты `api-tests` запускаются против заглушки `SmpMockServer` без поднятых PostgreSQL и RabbitMQ; остаточный риск - расхождение поведения мока и реальных контрактов БД или брокера до запуска полного стенда.
6. В четырёх вспомогательных сервисах нет unit-тестов; остаточный риск - позднее обнаружение регрессий на E2E-уровне.

## 7. Рекомендации

1. По риску R-4 добавить многопоточный тест с 5-10 параллельными запросами на один `pan` и проверить пессимистическую блокировку при резервировании в `card-management` - это закроет риск двойного списания.
2. Настроить запуск `practice-run.yml` с живыми PostgreSQL и RabbitMQ перед слиянием или по расписанию - расхождения реальных контрактов, незаметные на `SmpMockServer`, будут выявляться автоматически.
3. Добавить сбор метрик RabbitMQ на порту 15692 в `prometheus.yml` и периодический baseline-прогон нагрузки в Actions - оживут панели брокера в Grafana и появится контроль регрессии задержек.
4. Покрыть unit-тестами `CardServiceImpl`, включая идемпотентность `rollback`, и `TransactionMapper` - дефекты логики возвратов и сериализации будут выявляться за секунды до запуска E2E.
