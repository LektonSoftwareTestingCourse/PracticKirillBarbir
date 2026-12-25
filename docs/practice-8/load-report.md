# Нагрузочный smoke: СМП

## 1. Профиль прогона

| Интенсивность, RPS | Warmup | Измерительная фаза | Транзакции | Стенд |
|:---:|:---:|:---:|:---:|---|
| 10 RPS, режим `start-continuous`, тип `NORMAL` | 90 с, 905 транзакций вне статистики | 338 с, затем `stop` | 3 378 `APPROVED`, 4 283 с учётом warmup | Локальный Docker Compose на Windows, `docker compose down -v` и `docker compose --profile observability up -d` |

- Измерительная фаза выполнена через `POST /api/simulator/terminal/start-continuous` и `POST /api/simulator/terminal/stop` без пакетного `/run`.
- Стек запущен с профилем `observability`.

## 2. Данные

- Через `POST /api/cards` созданы 50 карт со статусом `ACTIVE` равномерно по BIN с 400000 по 400004: `initialBalance` = 1 000 000 000, `dailyLimit` = 500 000 000, `monthlyLimit` = 5 000 000 000 коп. После прогона остаток составил 972 472 743-984 492 203 коп. - израсходовано менее 2,8% баланса и около 5% дневного лимита, отказов не было.
- Генератор `StanGenerator` формирует последовательные 6-значные номера `stan` внутри `terminalId`. За измерительную фазу в таблице `transactions` зафиксированы 3 378 уникальных пар `terminal_id` и `stan` из 3 378 записей.

## 3. Метрики против порогов

| Метрика | Порог | Факт | Вывод |
|---|---|---|---|
| Latency p95 | < 2 с | **26,9 мс** на `gateway` за 5 мин; p50 = 20,1 мс, p99 = 32,1 мс, среднее 20,38 мс; глобальный p95 22,2 мс; БД avg 9,27 мс, max 52 мс | **Пройден** с запасом более 70x; после прогрева задержка стабильна на плато без роста хвоста. |
| Error rate | < 1% | **0,00%** - 3 378 из 3 378 `APPROVED`, код 00; 4 285 HTTP 200 на `gateway`; 0 отказов, 0 ошибок 5xx и 429 | **Пройден**; нехватки баланса и срабатываний rate limit свыше 100 RPS не было. |
| Throughput | = заданному RPS | **9,98 RPS** по метрикам `gateway` и по БД за 338,4 с | **Пройден**; провала нет, `terminal-simulator` загружен до 0,43% CPU. |
| Лаг асинхронного следа | Без монотонного роста backlog | Очереди `transaction-log` и `card-notifications`: Ready = 0, Unacked = 0, DLQ = 0; 4 333 `outbox_event` в `PROCESSED`; поиск по `GET /api/transactions/search` возвращает записи | **Пройден**; дренаж после `stop` мгновенный, консьюмеры успевают за публикацией. |

## 4. Наблюдения

- [grafana-system-overview.png](img/grafana-system-overview.png) - все 7 сервисов активны, общий поток 61,5 req/s, глобальный p95 21,5 мс, 5xx = 0%, ровное плато `card-management` 20,4 req/s и `gateway`, `authorization`, `merchant-acquirer` по 10,1-10,3 req/s; панель Error Logs от Loki работает без ошибок.
- [grafana-switch-observability.png](img/grafana-switch-observability.png) - на `switch` поток 10,2 req/s, пик прогрева сменяется ровным плато с p50 = 17,9 мс, p95 = 22,2 мс, p99 = 28,7 мс.
- [rabbitmq-queues.png](img/rabbitmq-queues.png) - очереди `transaction-log` и `card-notifications` при нагрузке 10/s держат Ready = 0 и Unacked = 0, обе DLQ пусты.
- Ресурсы в норме: пик CPU до 1,30% у `card-management` и 0,89% у `authorization`, активных соединений `HikariCP` после остановки 0.

## 5. Разбор отклонений

- Разница -0,02 RPS от заданных 10 RPS объясняется циклом `Thread.sleep` в `TerminalSimulatorService`: время постановки задачи добавляется к периоду 100 мс, деградации нет.
- Нулевой backlog при Ready = 0 и Unacked = 0 означает достаточный запас скорости консьюмеров - подтверждены все 4 283 сообщения в `transaction-log` и 4 333 в `card-notifications`, а цифра ack 8,6/s на снимке попала на границу 5-секундного окна UI.
- Синие столбцы 404 на диаграмме статусов и записи `WARN` в панели Error Logs от Loki не говорят об отказах: `MerchantAcquirerClient` запрашивает комиссию по новому `stan`, получает штатный ответ 404 и продолжает авторизацию, а слово `error` в теле ответа попадает под текстовый фильтр Loki.
- Надпись No data на карточке ошибок 5xx в Switch Observability штатна для Prometheus, пока в сервисе `switch` не было ни одного ответа 5xx.
