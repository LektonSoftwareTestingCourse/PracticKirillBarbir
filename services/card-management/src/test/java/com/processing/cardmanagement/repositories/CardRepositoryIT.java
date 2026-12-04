package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
        CardRepositoryPersistenceAdapter.class,
        CardExpiryDateMapper.class,
        CardPersistenceMapperImpl.class
})
class CardRepositoryIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine");

    private static final AtomicInteger PAN_SEQ = new AtomicInteger(1);

    @Autowired
    private CardRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanUp() {
        jdbcTemplate.execute(
                "TRUNCATE cards, reservations, reservation_rollbacks, outbox_event RESTART IDENTITY CASCADE"
        );
    }

    @Test
    void shouldCreateAndFindCard() {
        // Arrange
        Card card = newCard(uniquePan());

        // Act
        repository.create(card);

        // Assert
        Optional<Card> found = repository.findByPan(card.pan());
        assertThat(found).isPresent();
        Card actual = found.get();
        assertThat(actual.id()).isEqualTo(card.id());
        assertThat(actual.pan()).isEqualTo(card.pan());
        assertThat(actual.bin()).isEqualTo(card.bin());
        assertThat(actual.cardholderName()).isEqualTo(card.cardholderName());
        assertThat(actual.expiryDate()).isEqualTo(card.expiryDate());
        assertThat(actual.status()).isEqualTo(CardStatus.ACTIVE);
        assertThat(actual.currencyCode()).isEqualTo("643");
        assertThat(actual.dailyLimit()).isEqualByComparingTo("15000000");
        assertThat(actual.monthlyLimit()).isEqualByComparingTo("300000000");
        assertThat(actual.availableBalance()).isEqualByComparingTo("1000000");
        assertThat(actual.issuerId()).isEqualTo("ISS001");
    }

    @Test
    void shouldThrowPanCollisionOnDuplicateActiveCard() {
        // Arrange
        String pan = uniquePan();
        repository.create(newCard(pan));

        // Act & Assert
        assertThatThrownBy(() -> repository.create(newCard(pan)))
                .isInstanceOf(PanCollisionException.class);
    }

    @Test
    void shouldAllowReusingPanOfDeletedCard() {
        // Arrange
        String pan = uniquePan();
        Card saved = repository.create(newCard(pan));
        repository.update(saved.deleted());

        // Act
        Card recreated = repository.create(newCard(pan));

        // Assert
        Optional<Card> found = repository.findByPan(pan);
        assertThat(found).isPresent();
        assertThat(found.get().id()).isEqualTo(recreated.id());
        assertThat(found.get().status()).isEqualTo(CardStatus.ACTIVE);
    }

    private static String uniquePan() {
        return String.format("400000%010d", PAN_SEQ.getAndIncrement());
    }

    private static Card newCard(String pan) {
        return new Card(
                UUID.randomUUID(),
                pan,
                pan.substring(0, 6),
                "IVAN IVANOV",
                YearMonth.now().plusYears(3),
                CardStatus.ACTIVE,
                "643",
                new BigDecimal("15000000"),
                new BigDecimal("300000000"),
                new BigDecimal("1000000"),
                "ISS001",
                Instant.now()
        );
    }
}
