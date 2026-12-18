# E2E-отчёт: СМП

## 1. Summary

| Всего сценариев | Пройдено на обычной сборке | Упало на сборке с дефектами | Оформлено баг-репортов |
|:---:|:---:|:---:|:---:|
| 5 | **5 из 5** | **3 из 5** | 4 |

- Модуль `services/e2e-tests`, класс `SmpE2eTest.java`, запуск: `mvn -f services/pom.xml -Pe2e-tests -pl e2e-tests -am checkstyle:check test`.
- Каждый сценарий создаёт свою карту через `POST /api/cards` и использует уникальные stan, terminalId и merchantId; ожидания через Awaitility, `Thread.sleep` не используется.
- Джоб e2e-tests в `.github/workflows/practice-run.yml` настроен на ubuntu-latest и JDK 21: `docker compose up -d --wait --wait-timeout 180`, проверка готовности через `curl --retry` без `sleep`, затем запуск e2e-tests. Ссылки на Actions нет, так как коммит и push не выполнялись.
- После прогона против `docker-compose.practice-7-bugs.yml` обычная сборка восстановлена через `docker compose down -v` и `docker compose up -d`, полный модуль прошёл за 93.06 с с результатом **13 из 13** и 0 нарушений Checkstyle. После последующего упрощения `SmpE2eTest.java` на запущенном стеке practice-7-bugs подтверждены 0 нарушений Checkstyle и прохождение сценариев SC-001 и SC-005.

## 2. Сценарии

### SC-001: Покупка APPROVED - `sc001PurchaseApproved`
- Карта ACTIVE с балансом 100000 и дневным лимитом 50000, запрос `POST /api/transactions` на 15000 - **PASS**.
- Ответ: HTTP 200, статус APPROVED, код 00, rrn из 12 цифр, authCode из 6 символов, declineReason пустой.
- Данные: баланс по `GET /api/cards/{pan}` и в таблице cards равен 85000, в limit_usage сумма за день 15000.00, в reservations статус RESERVED.
- След: транзакция найдена в `GET /api/transactions/search?pan=...`, в notification-service доставлено событие `CardServiceReserveEvent`.

### SC-002: Отказ 51, недостаточно средств - `sc002DeclinedInsufficientFunds`
- Карта ACTIVE с балансом 10000 и дневным лимитом 50000, запрос `POST /api/transactions` на 25000 - **PASS**.
- Ответ: HTTP 200, статус DECLINED, код 51, причина `INSUFFICIENT_FUNDS`, rrn и authCode пустые.
- Данные: баланс по `GET /api/cards/{pan}` и в таблице cards равен 10000, записей в reservations и limit_usage нет.
- След: в `GET /api/transactions/search?pan=...` есть запись DECLINED с `INSUFFICIENT_FUNDS`, события `CardServiceReserveEvent` нет.

### SC-003: Отказ 61, превышен лимит - `sc003DeclinedLimitExceeded`
- Карта ACTIVE с балансом 100000 и дневным лимитом 20000, запрос `POST /api/transactions` на 30000 - **PASS**.
- Ответ: HTTP 200, статус DECLINED, код 61, причина `EXCEEDS_AMOUNT_LIMIT`, rrn и authCode пустые.
- Данные: баланс по `GET /api/cards/{pan}` и в таблице cards равен 100000, записей в limit_usage и reservations нет.
- След: в `GET /api/transactions/search?pan=...` есть запись DECLINED с `EXCEEDS_AMOUNT_LIMIT`, события `CardServiceReserveEvent` нет.

### SC-004: Возврат и защита от дубля - `sc004RollbackAndIdempotency`
- Карта ACTIVE с балансом 100000, покупка 20000, затем два вызова `POST /api/cards/{pan}/rollback` с тем же rrn - **PASS**.
- Ответ: первый возврат - HTTP 200 и баланс 100000, повторный с тем же rrn - HTTP 409.
- Данные: в cards баланс 100000, в reservations статус ROLLED_BACK, в reservation_rollbacks ровно 1 запись.
- След: покупка найдена в `GET /api/transactions/search?pan=...`, в notification-service доставлено событие `CardServiceRollbackEvent`.

### SC-005: Отказ публикации в RabbitMQ - `sc005PublishFailureRollback96`
- Карта ACTIVE с балансом 100000, остановка `docker stop smp-rabbitmq`, покупка на 15000, затем `docker start smp-rabbitmq` и ожидание готовности брокера, консьюмеров и `/health` - **PASS**.
- Ответ: HTTP 200, статус DECLINED, код 96, rrn и authCode пустые.
- Данные: баланс по `GET /api/cards/{pan}` и в таблице cards равен 100000, в reservations статус ROLLED_BACK, в reservation_rollbacks 1 запись.
- След: `GET /api/transactions/search?pan=...` вернул 0 записей, в таблице transactions строк нет.

## 3. Прогон против сборки с дефектами

Стек `docker-compose.practice-7-bugs.yml` запускался после `docker compose down -v`. Прогон `SmpE2eTest` за 99.83 с дал 5 тестов и 3 падения.

| Проверка | Сценарий | Звено | Ожидали | Получили |
|---|---|---|---|---|
| Покупка 00 | SC-001 | Ответ, данные, след | Списание, бронь, лог, уведомление | **PASS** - баланс 85000, запись и уведомление есть |
| Отказ 51 | SC-002 | Данные и след | Баланс 10000, без брони, лимитов и уведомления | **FAIL** - BR-001: баланс -15000, бронь RESERVED, limit_usage 25000.00, есть `CardServiceReserveEvent` |
| Отказ 61 | SC-003 | Данные - limit_usage | Записей в limit_usage нет | **FAIL** - BR-002: в limit_usage записано 30000.00 |
| Отказ 61 | SC-003 | След - switch и logger | Запись DECLINED в transactions | **FAIL** - BR-003 (найдено вручную, тест упал раньше на limit_usage): switch не публикует в очередь, в transactions 0 строк |
| Повторный rollback | SC-004 | Ответ, данные, след | HTTP 409, баланс 100000, 1 возврат | **FAIL** - BR-004: HTTP 200, баланс 120000, 2 строки в reservation_rollbacks, 2 `CardServiceRollbackEvent` |
| Сбой RabbitMQ 96 | SC-005 | Ответ, данные, след | Код 96, откат брони, 0 записей в logger | **PASS** - баланс 100000, статус ROLLED_BACK, 0 строк в transactions |

## 4. Баг-репорты

### BR-001: При отказе 51 по нехватке средств баланс уходит в минус, создаётся бронь и начисляется лимит
- Шаги: 1. Создать карту `POST /api/cards` с балансом 10000 и дневным лимитом 50000. 2. Отправить покупку `POST /api/transactions` на 25000. 3. Проверить ответ Gateway, `GET /api/cards/{pan}`, БД и `GET http://localhost:8097/api/notifications`.
- Ожидалось: по `tz/04-authorization.md` при сумме больше баланса возвращается DECLINED с кодом 51, а резервирование выполняется только при одобрении; баланс 10000, записей в reservations и limit_usage нет, `CardServiceReserveEvent` нет.
- Получено: транзакция отклонена с кодом 51, но средства зарезервированы и ушли в овердрафт до -15000, также обновлены счётчики limit_usage и отправлено уведомление о резерве.
- Доказательства: ответ `{"mti":"0100","stan":"704406","rrn":null,"authCode":null,"responseCode":"51","status":"DECLINED","declineReason":"INSUFFICIENT_FUNDS","processingTimeMs":27}`, далее `GET /api/cards/4000004836025225` вернул `{"availableBalance":-15000}`; в БД для PAN 4000004836025225 и 4000003485709337 available_balance равен -15000, в reservations брони rrn 635100000004 и 635100000005 на 25000 со статусом RESERVED, в limit_usage 25000.00; в логе smp-authorization `AUTHORIZATION DECLINED WITH INSUFFICIENT FUNDS for pan 4000********5225`, в notification-service событие `{"pan": "4000004836025225", "rrn": "635100000004", "amount": 25000}`; автопрогон PAN 4000009052750612, stan 120567, rrn 635100000001; контрольные прогоны stan 704406 в 2026-12-17T20:25:34Z и stan 770452 в 2026-12-17T20:25:37Z.
- Severity: **Blocker** - отклонённая операция блокирует деньги и уводит баланс в минус. Priority: High - критический дефект целостности счёта блокирует релиз.
- Связи: требование проверки баланса `tz/04-authorization.md`, сценарий SC-002.
- Воспроизводимость: **3 раза из 3**.

### BR-002: При отказе 61 по превышению дневного лимита обновляются счётчики limit_usage
- Шаги: 1. Создать карту `POST /api/cards` с балансом 100000 и дневным лимитом 20000. 2. Отправить покупку `POST /api/transactions` на 30000. 3. Проверить ответ Gateway и таблицу limit_usage.
- Ожидалось: по `tz/04-authorization.md` в дневной лимит входит сумма одобренных транзакций; при отказе 61 баланс, бронь и limit_usage не меняются.
- Получено: транзакция отклонена с кодом 61, баланс и резервы не изменились, но в limit_usage записана сумма отклонённой операции 30000.00, что блокирует дальнейшие покупки в пределах лимита 20000.
- Доказательства: ответ `{"mti":"0100","stan":"874967","rrn":null,"authCode":null,"responseCode":"61","status":"DECLINED","declineReason":"EXCEEDS_AMOUNT_LIMIT","processingTimeMs":14}`, баланс 100000, в reservations 0 строк, в limit_usage для PAN 4000009193592105 и 4000009214380712 записано 30000.00 за 2026-12-17; лог smp-authorization `AUTHORIZATION DECLINED WITH EXCEEDING DAILY OR MONTHLY LIMIT for pan 4000********2105`; автопрогон PAN 4000001541731618, stan 120568; контрольные прогоны stan 874967 в 2026-12-17T20:25:39Z и stan 869276 в 2026-12-17T20:25:41Z.
- Severity: Major - ложное начисление лимита блокирует карту после первой отклонённой попытки. Priority: High - влияет на основной сценарий оплаты.
- Связи: требование учёта лимитов `tz/04-authorization.md`, сценарий SC-003.
- Воспроизводимость: **3 раза из 3**.

### BR-003: Switch не публикует отклонённые транзакции с кодом 61 в очередь Transaction Logger
- Шаги: 1. Создать карту `POST /api/cards` с балансом 100000 и дневным лимитом 20000. 2. Отправить покупку `POST /api/transactions` на 30000 и получить отказ 61. 3. Проверить `GET /api/transactions/search?pan=...`, таблицу transactions и логи smp-switch.
- Ожидалось: по `tz/03-switch.md` после ответа Authorization сервис switch публикует транзакцию в очередь transaction-log, и запись DECLINED появляется в transactions.
- Получено: отклонённая по коду 61 транзакция не публикуется в очередь и отсутствует в Transaction Logger, хотя отказ 51 логируется.
- Доказательства: `GET /api/transactions/search?pan=4000009193592105` и для 4000009214380712 вернул `{"total":0,"transactions":[]}`, в таблице transactions 0 строк; в логе smp-switch есть `RouteService - TX 874967 | BIN=400000 → ISS001 | Status=DECLINED | 33ms` и для TX 869276, но отсутствует `LoggerClient - Published TX ... to queue`, в отличие от stan 704406 с кодом 51; автопрогон PAN 4000001541731618, stan 120568; контрольные прогоны stan 874967 в 2026-12-17T20:25:39Z и stan 869276 в 2026-12-17T20:25:41Z.
- Severity: Major - теряется аудит отказов по лимиту. Priority: Medium - клиент получает верный отказ, но страдает трассировка операций.
- Связи: требование отправки в transaction-log `tz/03-switch.md`, сценарий SC-003 (выявлено вручную после падения на limit_usage).
- Воспроизводимость: **3 раза из 3**.

### BR-004: Повторный rollback по тому же rrn возвращает 200 вместо 409 и дважды зачисляет возврат
- Шаги: 1. Создать карту `POST /api/cards` с балансом 100000 и лимитом 50000. 2. Провести покупку `POST /api/transactions` на 20000 и получить rrn. 3. Дважды вызвать `POST /api/cards/{pan}/rollback` с телом `{"rrn":"...","pan":"...","amount":20000}`. 4. Проверить ответы, баланс, reservation_rollbacks и `GET http://localhost:8097/api/notifications`.
- Ожидалось: по требованию сценария SC-004 первый rollback возвращает HTTP 200 и баланс 100000, повторный по тому же rrn возвращает HTTP 409 и не начисляет деньги повторно.
- Получено: оба вызова rollback возвращают HTTP 200, баланс увеличивается до 120000, в reservation_rollbacks и notification-service создаются дубликаты.
- Доказательства: на PAN 4000004747282980 первый rollback вернул `{"availableBalance":100000}`, второй `{"availableBalance":120000}`, на PAN 4000008881812841 баланс также 120000; в БД available_balance равен 120000, статус брони ROLLED_BACK, 2 записи в reservation_rollbacks по rrn 635100000006 - 8b6d294b-31b4-429a-b9b2-5b591a9e998e и 0f6928fe-8ad4-412d-8cbe-44130140d103; в notification-service 2 события `CardServiceRollbackEvent` - 9b0796c6-af76-449e-b829-f8765c4f8993 и 62b1296c-2181-4be7-9ebe-4715eca26749; автопрогон PAN 4000008263838679, stan 120569, rrn 635100000002; контрольные прогоны rrn 635100000006 в 2026-12-17T20:25:43Z и rrn 635100000007 в 2026-12-17T20:25:46Z.
- Severity: **Blocker** - двойной возврат создаёт прямую финансовую потерю. Priority: High - критично для корректности расчётов до выпуска.
- Связи: требование идемпотентности возврата SC-004 из `practice-07.md`, сценарий SC-004.
- Воспроизводимость: **3 раза из 3**.
