package com.processing.integration;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.cardmanagement.CreateCardRequest;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static java.util.Map.entry;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TransactionChainIT {

    @Container
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static GenericContainer<?> rabbitmq =
            new GenericContainer<>(DockerImageName.parse("rabbitmq:3.13-management"))
                    .withExposedPorts(5672)
                    .withEnv("RABBITMQ_DEFAULT_USER", "smp")
                    .withEnv("RABBITMQ_DEFAULT_PASS", "smp")
                    .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

    private static final AtomicInteger STAN_SEQ = new AtomicInteger(1);
    private static final List<Process> SERVICE_PROCESSES = new ArrayList<>();

    private static WireMockServer binLookupMock;
    private static WireMockServer merchantAcquirerMock;

    private static int cmsPort;
    private static int authPort;
    private static int loggerPort;
    private static int switchPort;

    @BeforeAll
    static void startEnvironment() throws Exception {
        binLookupMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        merchantAcquirerMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        binLookupMock.start();
        merchantAcquirerMock.start();
        registerWireMockStubs();

        cmsPort = findFreePort();
        authPort = findFreePort();
        loggerPort = findFreePort();
        switchPort = findFreePort();

        startService("card-management", Map.ofEntries(
                entry("SERVER_PORT", String.valueOf(cmsPort)),
                entry("POSTGRES_HOST", postgres.getHost()),
                entry("POSTGRES_PORT", String.valueOf(postgres.getMappedPort(5432))),
                entry("POSTGRES_DB", postgres.getDatabaseName()),
                entry("POSTGRES_USER", postgres.getUsername()),
                entry("POSTGRES_PASSWORD", postgres.getPassword()),
                entry("SPRING_RABBITMQ_HOST", rabbitmq.getHost()),
                entry("SPRING_RABBITMQ_PORT", String.valueOf(rabbitmq.getMappedPort(5672))),
                entry("SPRING_RABBITMQ_USERNAME", "smp"),
                entry("SPRING_RABBITMQ_PASSWORD", "smp"),
                entry("METRICS_SCHEDULER_ENABLED", "false")
        ));
        waitForHealth(cmsPort);

        startService("authorization", Map.ofEntries(
                entry("PORT", String.valueOf(authPort)),
                entry("POSTGRES_HOST", postgres.getHost()),
                entry("POSTGRES_PORT", String.valueOf(postgres.getMappedPort(5432))),
                entry("POSTGRES_DB", postgres.getDatabaseName()),
                entry("POSTGRES_USER", postgres.getUsername()),
                entry("POSTGRES_PASSWORD", postgres.getPassword()),
                entry("CARD_MGMT_URL", "http://localhost:" + cmsPort),
                entry("BIN_LOOKUP_URL", "http://localhost:" + binLookupMock.port())
        ));

        startService("transaction-logger", Map.ofEntries(
                entry("SERVER_PORT", String.valueOf(loggerPort)),
                entry("POSTGRES_HOST", postgres.getHost()),
                entry("POSTGRES_PORT", String.valueOf(postgres.getMappedPort(5432))),
                entry("POSTGRES_DB", postgres.getDatabaseName()),
                entry("POSTGRES_USER", postgres.getUsername()),
                entry("POSTGRES_PASSWORD", postgres.getPassword()),
                entry("SPRING_RABBITMQ_HOST", rabbitmq.getHost()),
                entry("SPRING_RABBITMQ_PORT", String.valueOf(rabbitmq.getMappedPort(5672))),
                entry("SPRING_RABBITMQ_USERNAME", "smp"),
                entry("SPRING_RABBITMQ_PASSWORD", "smp"),
                entry("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true")
        ));

        startService("switch", Map.ofEntries(
                entry("PORT", String.valueOf(switchPort)),
                entry("AUTH_URL", "http://localhost:" + authPort),
                entry("MERCHANT_URL", "http://localhost:" + merchantAcquirerMock.port()),
                entry("LOGGER_URL", "http://localhost:" + loggerPort),
                entry("SPRING_RABBITMQ_HOST", rabbitmq.getHost()),
                entry("SPRING_RABBITMQ_PORT", String.valueOf(rabbitmq.getMappedPort(5672))),
                entry("SPRING_RABBITMQ_USERNAME", "smp"),
                entry("SPRING_RABBITMQ_PASSWORD", "smp")
        ));

        waitForHealth(authPort);
        waitForHealth(loggerPort);
        waitForHealth(switchPort);
    }

    @AfterAll
    static void stopEnvironment() {
        for (Process process : SERVICE_PROCESSES) {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        SERVICE_PROCESSES.clear();
        if (binLookupMock != null) {
            binLookupMock.stop();
        }
        if (merchantAcquirerMock != null) {
            merchantAcquirerMock.stop();
        }
    }

    @BeforeEach
    void cleanUp() throws Exception {
        try (java.sql.Connection conn = openDbConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute(
                    "TRUNCATE cards, reservations, reservation_rollbacks, outbox_event, "
                            + "limit_usage, transactions RESTART IDENTITY CASCADE"
            );
        }

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(rabbitmq.getHost());
        factory.setPort(rabbitmq.getMappedPort(5672));
        factory.setUsername("smp");
        factory.setPassword("smp");
        try (Connection connection = factory.newConnection()) {
            purgeIfExists(connection, "transaction-log");
            purgeIfExists(connection, "transaction-log-dlq");
        }

        binLookupMock.resetAll();
        merchantAcquirerMock.resetAll();
        registerWireMockStubs();
    }

    @Test
    void shouldProcessApprovedTransactionThroughFullChainAndPersistState() throws Exception {
        // Arrange
        BigDecimal initialBalance = new BigDecimal("100000");
        BigDecimal dailyLimit = new BigDecimal("50000");
        BigDecimal monthlyLimit = new BigDecimal("200000");
        BigDecimal txAmount = new BigDecimal("12500");

        CreateCardRequest createCard = new CreateCardRequest(
                "400000",
                "CHAIN TESTER",
                "643",
                dailyLimit,
                monthlyLimit,
                initialBalance
        );
        String pan = RestAssured.given()
                .baseUri("http://localhost:" + cmsPort)
                .contentType(ContentType.JSON)
                .body(createCard)
                .when()
                .post("/api/cards")
                .then()
                .statusCode(201)
                .extract()
                .path("pan");

        String stan = String.format("%06d", STAN_SEQ.getAndIncrement());
        Instant txTime = Instant.now();
        LocalDate txDate = txTime.atZone(ZoneOffset.UTC).toLocalDate();

        AuthorizationRequest authRequest = new AuthorizationRequest(
                "0100",
                stan,
                pan,
                "000000",
                txAmount,
                "643",
                txTime,
                "TERM0001",
                "POS",
                "MERCH0000000001",
                "5411",
                "ACQ001",
                "ISS001"
        );

        // Act
        AuthorizationResponse response = RestAssured.given()
                .baseUri("http://localhost:" + switchPort)
                .contentType(ContentType.JSON)
                .body(authRequest)
                .when()
                .post("/api/internal/route")
                .then()
                .statusCode(200)
                .extract()
                .as(AuthorizationResponse.class);

        // Assert
        assertThat(response.status()).isEqualTo(AuthorizationResponse.STATUS_APPROVED);
        assertThat(response.responseCode()).isEqualTo(AuthorizationResponse.CODE_APPROVED);
        assertThat(response.rrn()).matches("^\\d{12}$");
        assertThat(response.authCode()).isNotBlank();

        binLookupMock.verify(getRequestedFor(urlEqualTo("/api/bin/400000")));
        merchantAcquirerMock.verify(postRequestedFor(urlEqualTo("/api/simulator/merchant/fee")));

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            try (java.sql.Connection conn = openDbConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT status, amount, acquiring_fee, pan, stan FROM transactions WHERE rrn = ?")) {
                ps.setString(1, response.rrn());
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("status")).isEqualTo("APPROVED");
                    assertThat(rs.getBigDecimal("amount")).isEqualByComparingTo(txAmount);
                    assertThat(rs.getBigDecimal("acquiring_fee")).isEqualByComparingTo("150");
                    assertThat(rs.getString("pan")).isEqualTo(pan);
                    assertThat(rs.getString("stan")).isEqualTo(stan);
                }
            }
        });

        try (java.sql.Connection conn = openDbConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT daily_amount, monthly_amount FROM limit_usage WHERE pan = ? AND usage_date = ?")) {
            ps.setString(1, pan);
            ps.setObject(2, txDate);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBigDecimal("daily_amount")).isEqualByComparingTo(txAmount);
                assertThat(rs.getBigDecimal("monthly_amount")).isEqualByComparingTo(txAmount);
            }
        }

        try (java.sql.Connection conn = openDbConnection();
             PreparedStatement resPs = conn.prepareStatement(
                     "SELECT reservation_amount, status FROM reservations WHERE rrn = ? AND pan = ?");
             PreparedStatement cardPs = conn.prepareStatement(
                     "SELECT available_balance FROM cards WHERE pan = ?")) {
            resPs.setString(1, response.rrn());
            resPs.setString(2, pan);
            try (ResultSet rs = resPs.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBigDecimal("reservation_amount")).isEqualByComparingTo(txAmount);
                assertThat(rs.getString("status")).isEqualTo("RESERVED");
            }

            cardPs.setString(1, pan);
            try (ResultSet rs = cardPs.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBigDecimal("available_balance"))
                        .isEqualByComparingTo(initialBalance.subtract(txAmount));
            }
        }
    }

    private static void purgeIfExists(Connection connection, String queueName) {
        try (Channel channel = connection.createChannel()) {
            channel.queueDeclarePassive(queueName);
            channel.queuePurge(queueName);
        } catch (Exception ignored) {
        }
    }

    private static void registerWireMockStubs() {
        binLookupMock.stubFor(get(urlEqualTo("/api/bin/400000"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"bin\":\"400000\",\"issuerId\":\"ISS001\",\"issuerName\":\"Test Bank 1\"}")));

        merchantAcquirerMock.stubFor(post(urlEqualTo("/api/simulator/merchant/fee"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"acquirerFee\":150}")));
    }

    private static java.sql.Connection openDbConnection() throws Exception {
        return DriverManager.getConnection(
                postgres.getJdbcUrl(),
                postgres.getUsername(),
                postgres.getPassword()
        );
    }

    private static void startService(String serviceName, Map<String, String> env) throws IOException {
        Path jar = resolveServiceJar(serviceName);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(javaBin, "-jar", jar.toAbsolutePath().toString());
        pb.environment().putAll(env);
        pb.redirectErrorStream(true);
        Path logDir = Path.of("target");
        Files.createDirectories(logDir);
        pb.redirectOutput(logDir.resolve(serviceName + "-it.log").toFile());
        SERVICE_PROCESSES.add(pb.start());
    }

    private static Path resolveServiceJar(String serviceName) {
        String jarFile = serviceName + "-1.0.0.jar";
        List<Path> candidates = List.of(
                Path.of("..", serviceName, "target", jarFile),
                Path.of("services", serviceName, "target", jarFile),
                Path.of(serviceName, "target", jarFile)
        );
        return candidates.stream()
                .filter(Files::exists)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Service jar not found for " + serviceName));
    }

    private static void waitForHealth(int port) {
        URI uri = URI.create("http://localhost:" + port + "/health");
        await().atMost(30, SECONDS).pollInterval(200, MILLISECONDS).until(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
                conn.setConnectTimeout(1000);
                conn.setReadTimeout(1000);
                conn.setRequestMethod("GET");
                return conn.getResponseCode() == 200;
            } catch (IOException e) {
                return false;
            }
        });
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
