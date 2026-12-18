package com.processing.e2e.tests;

import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.*;

public class SmpE2eTest {

    private static final String GATEWAY_URL = config("gateway.url", "GATEWAY_URL", "http://localhost:8080");
    private static final String NOTIFICATION_URL =
            config("notification.url", "NOTIFICATION_URL", "http://localhost:8097");
    private static final String RABBITMQ_MGMT_URL =
            config("rabbitmq.mgmt.url", "RABBITMQ_MGMT_URL", "http://localhost:15673");
    private static final String RABBITMQ_USER = config("rabbitmq.user", "RABBITMQ_USER", "smp");
    private static final String RABBITMQ_PASSWORD = config("rabbitmq.password", "RABBITMQ_PASSWORD", "smp");
    private static final String RABBITMQ_CONTAINER =
            config("rabbitmq.container", "RABBITMQ_CONTAINER", "smp-rabbitmq");
    private static final String DB_URL =
            config("db.url", "DB_URL", "jdbc:postgresql://localhost:5432/smp_db");
    private static final String DB_USER = config("db.user", "DB_USER", "smp_user");
    private static final String DB_PASSWORD = config("db.password", "DB_PASSWORD", "smp_password");

    private static final Duration STACK_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration ASYNC_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    private static final HttpClient PROBE_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final AtomicInteger STAN_COUNTER =
            new AtomicInteger(ThreadLocalRandom.current().nextInt(100_000, 900_000));

    @BeforeClass
    public void waitForStack() {
        await().atMost(STACK_TIMEOUT)
                .pollInterval(Duration.ofSeconds(2))
                .until(this::isGatewayHealthy);
    }

    @Test(description = "SC-001: Purchase APPROVED -> 00, balance/limits/reservation updated, logged and notified")
    public void sc001PurchaseApproved() {
        String pan = createCard(100_000L, 50_000L, 500_000L);
        String stan = nextStan();

        Response txResponse = postTransaction(pan, stan, 15_000L);

        assertEquals(txResponse.getStatusCode(), 200);
        assertEquals(txResponse.jsonPath().getString("status"), "APPROVED");
        assertEquals(txResponse.jsonPath().getString("responseCode"), "00");
        assertNull(txResponse.jsonPath().getString("declineReason"));
        String rrn = txResponse.jsonPath().getString("rrn");
        String authCode = txResponse.jsonPath().getString("authCode");
        assertNotNull(rrn);
        assertTrue(rrn.matches("\\d{12}"), "Expected 12-digit RRN, got: " + rrn);
        assertNotNull(authCode);
        assertTrue(authCode.matches("[A-Z0-9]{6}"), "Expected 6-char authCode, got: " + authCode);

        assertGatewayBalance(pan, 85_000L);
        assertEquals(queryBalance(pan), new BigDecimal("85000"));
        assertEquals(queryDailyLimitUsage(pan), new BigDecimal("15000.00"));
        assertEquals(queryReservationStatus(pan, rrn), "RESERVED");

        awaitTransactionInLogger(pan, stan, rrn, "APPROVED", null);
        awaitNotification(pan, rrn, "CardServiceReserveEvent");
    }

    @Test(description = "SC-002: Insufficient funds -> 51, balance/limits unchanged, no reservation, logged DECLINED")
    public void sc002DeclinedInsufficientFunds() {
        String pan = createCard(10_000L, 50_000L, 500_000L);
        String stan = nextStan();

        Response txResponse = postTransaction(pan, stan, 25_000L);

        assertEquals(txResponse.getStatusCode(), 200);
        assertEquals(txResponse.jsonPath().getString("status"), "DECLINED");
        assertEquals(txResponse.jsonPath().getString("responseCode"), "51");
        assertEquals(txResponse.jsonPath().getString("declineReason"), "INSUFFICIENT_FUNDS");
        assertNull(txResponse.jsonPath().getString("rrn"));
        assertNull(txResponse.jsonPath().getString("authCode"));

        assertGatewayBalance(pan, 10_000L);
        assertEquals(queryBalance(pan), new BigDecimal("10000"));
        assertEquals(countRows("SELECT COUNT(*) FROM reservations WHERE pan = ?", pan), 0);
        assertEquals(countRows("SELECT COUNT(*) FROM limit_usage WHERE pan = ?", pan), 0);

        awaitTransactionInLogger(pan, stan, null, "DECLINED", "INSUFFICIENT_FUNDS");
        assertFalse(hasNotification(pan, "CardServiceReserveEvent"));
    }

    @Test(description = "SC-003: Daily limit exceeded -> 61, balance/limit_usage unchanged, logged DECLINED")
    public void sc003DeclinedLimitExceeded() {
        String pan = createCard(100_000L, 20_000L, 500_000L);
        String stan = nextStan();

        Response txResponse = postTransaction(pan, stan, 30_000L);

        assertEquals(txResponse.getStatusCode(), 200);
        assertEquals(txResponse.jsonPath().getString("status"), "DECLINED");
        assertEquals(txResponse.jsonPath().getString("responseCode"), "61");
        assertEquals(txResponse.jsonPath().getString("declineReason"), "EXCEEDS_AMOUNT_LIMIT");
        assertNull(txResponse.jsonPath().getString("rrn"));
        assertNull(txResponse.jsonPath().getString("authCode"));

        assertGatewayBalance(pan, 100_000L);
        assertEquals(queryBalance(pan), new BigDecimal("100000"));
        assertEquals(countRows("SELECT COUNT(*) FROM limit_usage WHERE pan = ?", pan), 0);
        assertEquals(countRows("SELECT COUNT(*) FROM reservations WHERE pan = ?", pan), 0);

        awaitTransactionInLogger(pan, stan, null, "DECLINED", "EXCEEDS_AMOUNT_LIMIT");
        assertFalse(hasNotification(pan, "CardServiceReserveEvent"));
    }

    @Test(description = "SC-004: Rollback restores balance once; duplicate rollback by same RRN returns 409")
    public void sc004RollbackAndIdempotency() {
        String pan = createCard(100_000L, 50_000L, 500_000L);
        String stan = nextStan();
        Response txResponse = postTransaction(pan, stan, 20_000L);
        assertEquals(txResponse.getStatusCode(), 200);
        assertEquals(txResponse.jsonPath().getString("status"), "APPROVED");
        String rrn = txResponse.jsonPath().getString("rrn");
        assertEquals(queryBalance(pan), new BigDecimal("80000"));

        Response rollbackResponse = postRollback(pan, rrn, 20_000L);
        assertEquals(rollbackResponse.getStatusCode(), 200);
        assertEquals(rollbackResponse.jsonPath().getLong("availableBalance"), 100_000L);

        assertEquals(queryBalance(pan), new BigDecimal("100000"));
        assertEquals(queryReservationStatus(pan, rrn), "ROLLED_BACK");
        assertEquals(countRows("SELECT COUNT(*) FROM reservation_rollbacks WHERE rrn = ?", rrn), 1);

        awaitTransactionInLogger(pan, stan, rrn, "APPROVED", null);
        awaitNotification(pan, rrn, "CardServiceRollbackEvent");

        Response duplicateRollback = postRollback(pan, rrn, 20_000L);
        assertEquals(duplicateRollback.getStatusCode(), 409);
        assertGatewayBalance(pan, 100_000L);
        assertEquals(queryBalance(pan), new BigDecimal("100000"));
        assertEquals(countRows("SELECT COUNT(*) FROM reservation_rollbacks WHERE rrn = ?", rrn), 1);
    }

    @Test(description = "SC-005: Technical failure (RabbitMQ outage) -> 96, reservation rolled back, no log record")
    public void sc005PublishFailureRollback96() {
        String pan = createCard(100_000L, 50_000L, 500_000L);
        String stan = nextStan();

        runDocker("stop", RABBITMQ_CONTAINER);
        try {
            Response txResponse = postTransaction(pan, stan, 15_000L);

            assertEquals(txResponse.getStatusCode(), 200);
            assertEquals(txResponse.jsonPath().getString("status"), "DECLINED");
            assertEquals(txResponse.jsonPath().getString("responseCode"), "96");
            assertNull(txResponse.jsonPath().getString("rrn"));
            assertNull(txResponse.jsonPath().getString("authCode"));

            assertGatewayBalance(pan, 100_000L);
            assertEquals(queryBalance(pan), new BigDecimal("100000"));
            assertEquals(countRows(
                    "SELECT COUNT(*) FROM reservations WHERE pan = ? AND status = 'ROLLED_BACK'", pan), 1);
            assertEquals(countRows("SELECT COUNT(*) FROM reservation_rollbacks WHERE pan = ?", pan), 1);

            Response search = given().baseUri(GATEWAY_URL).queryParam("pan", pan).get("/api/transactions/search");
            assertEquals(search.getStatusCode(), 200);
            assertEquals(search.jsonPath().getInt("total"), 0);
            assertEquals(countRows("SELECT COUNT(*) FROM transactions WHERE pan = ?", pan), 0);
        } finally {
            runDocker("start", RABBITMQ_CONTAINER);
            awaitRabbitMqAndStackRecovery();
        }
    }

    private String createCard(long initialBalance, long dailyLimit, long monthlyLimit) {
        Map<String, Object> body = Map.of(
                "bin", "400000",
                "cardholderName", "E E TEST " + randomLetters(6),
                "currencyCode", "643",
                "dailyLimit", dailyLimit,
                "monthlyLimit", monthlyLimit,
                "initialBalance", initialBalance
        );
        Response response = given().baseUri(GATEWAY_URL)
                .contentType("application/json")
                .body(body)
                .post("/api/cards");
        assertEquals(response.getStatusCode(), 201, "Card creation failed: " + response.asString());
        return response.jsonPath().getString("pan");
    }

    private Response postTransaction(String pan, String stan, long amount) {
        Map<String, Object> body = Map.ofEntries(
                Map.entry("mti", "0100"),
                Map.entry("stan", stan),
                Map.entry("pan", pan),
                Map.entry("processingCode", "000000"),
                Map.entry("amount", amount),
                Map.entry("currencyCode", "643"),
                Map.entry("transmissionDateTime", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()),
                Map.entry("terminalId", "T" + randomDigits(7)),
                Map.entry("terminalType", "POS"),
                Map.entry("merchantId", "M" + randomDigits(14)),
                Map.entry("mcc", "5411"),
                Map.entry("acquirerId", "ACQ001")
        );
        return given().baseUri(GATEWAY_URL)
                .contentType("application/json")
                .body(body)
                .post("/api/transactions");
    }

    private Response postRollback(String pan, String rrn, long amount) {
        Map<String, Object> body = Map.of("rrn", rrn, "pan", pan, "amount", amount);
        return given().baseUri(GATEWAY_URL)
                .contentType("application/json")
                .body(body)
                .post("/api/cards/" + pan + "/rollback");
    }

    private void assertGatewayBalance(String pan, long expectedBalance) {
        Response cardResponse = given().baseUri(GATEWAY_URL).get("/api/cards/" + pan);
        assertEquals(cardResponse.getStatusCode(), 200);
        assertEquals(cardResponse.jsonPath().getLong("availableBalance"), expectedBalance);
    }

    private void awaitTransactionInLogger(
            String pan, String stan, String expectedRrn, String expectedStatus, String expectedDeclineReason) {
        await().atMost(ASYNC_TIMEOUT)
                .pollInterval(POLL_INTERVAL)
                .untilAsserted(() -> {
                    Response search = given().baseUri(GATEWAY_URL)
                            .queryParam("pan", pan)
                            .get("/api/transactions/search");
                    assertEquals(search.getStatusCode(), 200);
                    List<Map<String, Object>> matches = search.jsonPath()
                            .getList("transactions.findAll { it.stan == '" + stan + "' }");
                    assertNotNull(matches);
                    assertEquals(matches.size(), 1, "Expected 1 logged tx for stan=" + stan);
                    Map<String, Object> tx = matches.get(0);
                    assertEquals(tx.get("status"), expectedStatus);
                    assertEquals(tx.get("rrn"), expectedRrn);
                    assertEquals(tx.get("declineReason"), expectedDeclineReason);
                });
    }

    private void awaitNotification(String pan, String rrn, String eventType) {
        await().atMost(ASYNC_TIMEOUT)
                .pollInterval(POLL_INTERVAL)
                .until(() -> hasNotification(pan, rrn, eventType));
    }

    private boolean hasNotification(String pan, String eventType) {
        return hasNotification(pan, null, eventType);
    }

    private boolean hasNotification(String pan, String rrn, String eventType) {
        Response response = given().baseUri(NOTIFICATION_URL)
                .queryParam("page", 0)
                .queryParam("size", 50)
                .get("/api/notifications");
        if (response.getStatusCode() != 200) {
            return false;
        }
        List<Map<String, Object>> items = response.jsonPath().getList("content");
        if (items == null) {
            return false;
        }
        return items.stream().anyMatch(item -> {
            if (!eventType.equals(item.get("eventType"))) {
                return false;
            }
            String payload = String.valueOf(item.get("payload"));
            return payload.contains(pan) && (rrn == null || payload.contains(rrn));
        });
    }

    private void awaitRabbitMqAndStackRecovery() {
        await().atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> isRabbitMqHealthy()
                        && hasQueueConsumer("transaction-log")
                        && hasQueueConsumer("card-notifications")
                        && isGatewayHealthy());
    }

    private boolean isGatewayHealthy() {
        HttpResponse<String> r = probeGet(GATEWAY_URL + "/health", false);
        return r != null && r.statusCode() == 200;
    }

    private boolean isRabbitMqHealthy() {
        try {
            HttpResponse<String> r = probeGet(RABBITMQ_MGMT_URL + "/api/aliveness-test/%2F", true);
            return r != null && r.statusCode() == 200 && "ok".equals(JsonPath.from(r.body()).getString("status"));
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasQueueConsumer(String queueName) {
        try {
            HttpResponse<String> r = probeGet(RABBITMQ_MGMT_URL + "/api/queues/%2F/" + queueName, true);
            if (r == null || r.statusCode() != 200) {
                return false;
            }
            Integer consumers = JsonPath.from(r.body()).get("consumers");
            return consumers != null && consumers >= 1;
        } catch (Exception e) {
            return false;
        }
    }

    private HttpResponse<String> probeGet(String url, boolean rabbitAuth) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(2))
                    .GET();
            if (rabbitAuth) {
                String token = Base64.getEncoder().encodeToString(
                        (RABBITMQ_USER + ":" + RABBITMQ_PASSWORD).getBytes(StandardCharsets.UTF_8));
                builder.header("Authorization", "Basic " + token);
            }
            return PROBE_CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private BigDecimal queryBalance(String pan) {
        return new BigDecimal(queryValue("SELECT available_balance FROM cards WHERE pan = ?", pan));
    }

    private BigDecimal queryDailyLimitUsage(String pan) {
        return new BigDecimal(queryValue(
                "SELECT daily_amount FROM limit_usage WHERE pan = ? ORDER BY usage_date DESC LIMIT 1",
                pan));
    }

    private String queryReservationStatus(String pan, String rrn) {
        return queryValue("SELECT status FROM reservations WHERE pan = ? AND rrn = ?", pan, rrn);
    }

    private int countRows(String sql, String param) {
        return Integer.parseInt(queryValue(sql, param));
    }

    private String queryValue(String sql, String... params) {
        try (Connection conn = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "Expected row for query: " + sql);
                return rs.getString(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("DB query failed: " + sql, e);
        }
    }

    private static void runDocker(String action, String container) {
        try {
            Process process = new ProcessBuilder("docker", action, container)
                    .redirectErrorStream(true)
                    .start();
            String output = new String(process.getInputStream().readAllBytes());
            int exitCode = process.waitFor();
            assertEquals(exitCode, 0, "docker " + action + " " + container + " failed: " + output);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to execute docker " + action + " " + container, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while running docker " + action, e);
        }
    }

    private static String nextStan() {
        return String.format("%06d", STAN_COUNTER.incrementAndGet() % 1_000_000);
    }

    private static String randomLetters(int length) {
        return ThreadLocalRandom.current()
                .ints('A', 'Z' + 1)
                .limit(length)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    private static String randomDigits(int length) {
        return ThreadLocalRandom.current()
                .ints('0', '9' + 1)
                .limit(length)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    private static String config(String propKey, String envKey, String defaultValue) {
        String prop = System.getProperty(propKey);
        if (prop != null && !prop.isBlank()) {
            return prop;
        }
        String env = System.getenv(envKey);
        return env != null && !env.isBlank() ? env : defaultValue;
    }
}
