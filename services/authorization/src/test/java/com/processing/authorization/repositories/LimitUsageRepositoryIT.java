package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitUsageRepositoryIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine");

    private static final AtomicInteger PAN_SEQ = new AtomicInteger(1);
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("10000");
    private static final BigDecimal MONTHLY_LIMIT = new BigDecimal("50000");

    @Autowired
    private LimitUsageRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void cleanUp() {
        jdbcTemplate.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldInsertLimitUsageOnFirstUpsert() {
        // Arrange
        String pan = uniquePan();
        LocalDate date = LocalDate.of(2026, 6, 1);

        // Act
        Integer updated = transactionTemplate.execute(status ->
                repository.upsertLimitUsage(pan, date, new BigDecimal("1000"), DAILY_LIMIT, MONTHLY_LIMIT)
        );

        // Assert
        assertThat(updated).isEqualTo(1);
        List<LimitUsage> records = findByPanAndDate(pan, date);
        assertThat(records).hasSize(1);
        assertThat(records.getFirst().getDailyAmount()).isEqualByComparingTo("1000");
        assertThat(records.getFirst().getMonthlyAmount()).isEqualByComparingTo("1000");
    }

    @Test
    void shouldAccumulateAmountsOnRepeatedUpsert() {
        // Arrange
        String pan = uniquePan();
        LocalDate date = LocalDate.of(2026, 6, 1);
        transactionTemplate.execute(status ->
                repository.upsertLimitUsage(pan, date, new BigDecimal("1000"), DAILY_LIMIT, MONTHLY_LIMIT)
        );

        // Act
        Integer updated = transactionTemplate.execute(status ->
                repository.upsertLimitUsage(pan, date, new BigDecimal("2500"), DAILY_LIMIT, MONTHLY_LIMIT)
        );

        // Assert
        assertThat(updated).isEqualTo(1);
        List<LimitUsage> records = findByPanAndDate(pan, date);
        assertThat(records).hasSize(1);
        assertThat(records.getFirst().getDailyAmount()).isEqualByComparingTo("3500");
        assertThat(records.getFirst().getMonthlyAmount()).isEqualByComparingTo("3500");
    }

    @Test
    void shouldRejectUpsertWhenDailyLimitExceeded() {
        // Arrange
        String pan = uniquePan();
        LocalDate date = LocalDate.of(2026, 6, 1);
        transactionTemplate.execute(status ->
                repository.upsertLimitUsage(pan, date, new BigDecimal("8000"), DAILY_LIMIT, MONTHLY_LIMIT)
        );

        // Act
        Integer updated = transactionTemplate.execute(status ->
                repository.upsertLimitUsage(pan, date, new BigDecimal("2001"), DAILY_LIMIT, MONTHLY_LIMIT)
        );

        // Assert
        assertThat(updated).isZero();
        List<LimitUsage> records = findByPanAndDate(pan, date);
        assertThat(records).hasSize(1);
        assertThat(records.getFirst().getDailyAmount()).isEqualByComparingTo("8000");
        assertThat(records.getFirst().getMonthlyAmount()).isEqualByComparingTo("8000");
    }

    private List<LimitUsage> findByPanAndDate(String pan, LocalDate date) {
        return repository.findAll().stream()
                .filter(usage -> usage.getPan().equals(pan) && usage.getUsageDate().equals(date))
                .toList();
    }

    private static String uniquePan() {
        return String.format("400001%010d", PAN_SEQ.getAndIncrement());
    }
}
