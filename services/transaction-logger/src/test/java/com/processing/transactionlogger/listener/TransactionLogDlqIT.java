package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import com.processing.transactionlogger.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest
@Testcontainers
@Import(TransactionLogDlqIT.DlqTopologyConfig.class)
class TransactionLogDlqIT {

    static {
        System.setProperty("spring.amqp.deserialization.trust.all", "true");
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static GenericContainer<?> rabbitmq =
            new GenericContainer<>(DockerImageName.parse("rabbitmq:3.13-management"))
                    .withExposedPorts(5672)
                    .withEnv("RABBITMQ_DEFAULT_USER", "smp")
                    .withEnv("RABBITMQ_DEFAULT_PASS", "smp")
                    .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

    private static final AtomicInteger SEQ = new AtomicInteger(1);

    @DynamicPropertySource
    static void registerRabbitProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", rabbitmq::getHost);
        registry.add("spring.rabbitmq.port", () -> rabbitmq.getMappedPort(5672));
        registry.add("spring.rabbitmq.username", () -> "smp");
        registry.add("spring.rabbitmq.password", () -> "smp");
    }

    @TestConfiguration
    static class DlqTopologyConfig {

        @Bean
        DirectExchange smpTransactionsDlx() {
            return new DirectExchange(RabbitMQConfig.DLX_EXCHANGE, true, false);
        }

        @Bean
        Queue transactionLogDlq() {
            return QueueBuilder.durable(RabbitMQConfig.DLQ_QUEUE)
                    .ttl(60_000)
                    .build();
        }

        @Bean
        Binding dlqBinding(DirectExchange smpTransactionsDlx, Queue transactionLogDlq) {
            return BindingBuilder.bind(transactionLogDlq)
                    .to(smpTransactionsDlx)
                    .with(RabbitMQConfig.DLQ_ROUTING_KEY);
        }
    }

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanUp() {
        jdbcTemplate.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");
        amqpAdmin.purgeQueue(RabbitMQConfig.QUEUE, false);
        amqpAdmin.purgeQueue(RabbitMQConfig.DLQ_QUEUE, false);
    }

    @Test
    void shouldRoutePoisonMessageToDlqAndKeepConsumingValidMessages() {
        // Arrange
        String brokenJson = "{broken-json";
        Message poison = MessageBuilder
                .withBody(brokenJson.getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .build();

        // Act
        rabbitTemplate.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, poison);

        // Assert
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            QueueInformation dlqInfo = amqpAdmin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE);
            QueueInformation mainInfo = amqpAdmin.getQueueInfo(RabbitMQConfig.QUEUE);
            assertThat(dlqInfo).isNotNull();
            assertThat(dlqInfo.getMessageCount()).isEqualTo(1);
            assertThat(mainInfo).isNotNull();
            assertThat(mainInfo.getMessageCount()).isZero();
        });

        Message dlqMessage = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE);
        assertThat(dlqMessage).isNotNull();
        assertThat(new String(dlqMessage.getBody(), StandardCharsets.UTF_8)).isEqualTo(brokenJson);

        // Act
        TransactionRequest validRequest = validRequest();
        rabbitTemplate.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, validRequest);

        // Assert
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(transactionRepository.findById(validRequest.id())).isPresent()
        );
    }

    private static TransactionRequest validRequest() {
        int id = SEQ.getAndIncrement();
        String stan = String.format("%06d", id);
        String rrn = String.format("600100%06d", id);
        String pan = String.format("400000%010d", id);
        return new TransactionRequest(
                UUID.randomUUID(),
                "0100",
                stan,
                rrn,
                pan,
                "000000",
                new BigDecimal("1500"),
                "643",
                "TERM0001",
                "POS",
                "MERCH0000000001",
                "5411",
                "ACQ001",
                "ISS001",
                new BigDecimal("25"),
                TransactionStatus.APPROVED,
                null,
                "AUTH01",
                12,
                Instant.now(),
                Instant.now()
        );
    }
}
