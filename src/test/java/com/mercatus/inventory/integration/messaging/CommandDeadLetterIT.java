package com.mercatus.inventory.integration.messaging;

import com.mercatus.inventory.infrastructure.messaging.contract.ContractReader;
import com.mercatus.inventory.infrastructure.messaging.contract.ContractViolationException;
import com.mercatus.inventory.infrastructure.messaging.contract.MessageEnvelope;
import com.mercatus.inventory.support.InventoryFixture;
import com.mercatus.inventory.support.KafkaProbe;
import com.mercatus.inventory.support.TestTokens;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "inventory.messaging.outbox.poll-interval-ms=200",
        "spring.datasource.hikari.connection-init-sql=SET lock_timeout = '1s'"})
@DirtiesContext
class CommandDeadLetterIT {

    private static final String COMMANDS = "inventory.commands.v1";
    private static final String DEAD_LETTERS = "inventory.commands.v1-dlt";
    private static final String EVENTS = "inventory.events.v1";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    @Container
    @ServiceConnection
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.9.1");

    @DynamicPropertySource
    static void security(DynamicPropertyRegistry registry) {
        TestTokens.register(registry);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ContractReader reader;

    private InventoryFixture fixture;
    private KafkaProbe events;
    private KafkaProbe deadLetters;

    @BeforeAll
    static void createTopics() {
        KafkaProbe.createTopics(kafka.getBootstrapServers(), COMMANDS, DEAD_LETTERS, EVENTS);
    }

    @BeforeEach
    void setUp() {
        fixture = new InventoryFixture(port, jdbc);
        events = new KafkaProbe(kafka.getBootstrapServers(), EVENTS);
        deadLetters = new KafkaProbe(kafka.getBootstrapServers(), DEAD_LETTERS);
    }

    @AfterEach
    void tearDown() {
        events.close();
        deadLetters.close();
    }

    @Test
    void contractViolationGoesStraightToTheDeadLetterTopicAndTheNextMessageIsProcessed() {
        String key = UUID.randomUUID().toString();
        UUID next = UUID.randomUUID();

        String sku = stockedSku();
        long sentAt = System.nanoTime();
        KafkaProbe.send(kafka.getBootstrapServers(), COMMANDS, key, "{ not json");
        send(command(next, UUID.randomUUID(), sku, 1));

        var deadLetter = awaitDeadLetter(key);
        assertThat(secondsSince(sentAt)).isLessThan(2.0);
        assertThat(deadLetter.value()).isEqualTo("{ not json");
        assertThat(header(deadLetter, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(COMMANDS);
        assertThat(header(deadLetter, KafkaHeaders.DLT_ORIGINAL_OFFSET)).isNotNull();
        assertThat(header(deadLetter, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN))
                .isEqualTo(ContractViolationException.class.getName());
        assertThat(awaitReply(next).type()).isEqualTo("inventory.InventoryReserved");
        await().atMost(Duration.ofSeconds(10)).until(() ->
                KafkaProbe.groupCaughtUp(kafka.getBootstrapServers(), "inventory-service", COMMANDS));
    }

    @Test
    void defectIsTriedThreeTimesThenGoesToTheDeadLetterTopicAndTheNextMessageIsProcessed() {
        UUID orderId = UUID.randomUUID();
        UUID failing = UUID.randomUUID();
        UUID next = UUID.randomUUID();
        String failingCommand = command(failing, orderId, stockedSku(), 1);
        String nextCommand = command(next, UUID.randomUUID(), stockedSku(), 1);

        jdbc.execute("ALTER TABLE inbox_message ADD CONSTRAINT dead_letter_probe CHECK (message_id <> '"
                + failing + "')");
        try {
            long sentAt = System.nanoTime();
            send(failingCommand);
            send(nextCommand);

            var deadLetter = awaitDeadLetter(orderId.toString());
            assertThat(secondsSince(sentAt)).isBetween(3.0, 10.0);
            assertThat(deadLetter.value()).isEqualTo(failingCommand);
            assertThat(header(deadLetter, KafkaHeaders.DLT_EXCEPTION_MESSAGE)).contains("dead_letter_probe");
            assertThat(awaitReply(next).type()).isEqualTo("inventory.InventoryReserved");
            assertThat(replies(failing)).isEmpty();
            assertThat(reservations(orderId)).isZero();
        } finally {
            jdbc.execute("ALTER TABLE inbox_message DROP CONSTRAINT dead_letter_probe");
        }
    }

    @Test
    void unavailableDatabaseKeepsTheMessageUntilItRecovers() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        String sku = stockedSku();

        try (Connection lock = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword())) {
            lock.setAutoCommit(false);
            lock.createStatement().execute("LOCK TABLE inbox_message IN ACCESS EXCLUSIVE MODE");

            send(command(commandId, orderId, sku, 2));

            await().during(Duration.ofSeconds(6)).atMost(Duration.ofSeconds(8))
                    .until(() -> deadLetters(orderId.toString()) == 0 && replies(commandId).isEmpty());
            lock.rollback();
        }

        assertThat(awaitReply(commandId).type()).isEqualTo("inventory.InventoryReserved");
        assertThat(reservations(orderId)).isEqualTo(1);
        assertThat(deadLetters(orderId.toString())).isZero();
    }

    private String stockedSku() {
        String sku = fixture.uniqueSkuCode();
        fixture.receive(sku, 5);
        return sku;
    }

    private void send(String command) {
        String key = command.substring(command.indexOf("\"aggregateId\": \"") + 16).split("\"")[0];
        KafkaProbe.send(kafka.getBootstrapServers(), COMMANDS, key, command);
    }

    private String command(UUID messageId, UUID orderId, String sku, long quantity) {
        return """
                {
                  "messageId": "%s",
                  "type": "inventory.ReserveInventory",
                  "schemaVersion": 1,
                  "occurredAt": "2026-12-03T20:00:00Z",
                  "aggregateId": "%s",
                  "correlationId": "corr-%s",
                  "causationId": null,
                  "payload": { "orderId": "%s", "lines": [ { "skuCode": "%s", "quantity": %d } ] }
                }
                """.formatted(messageId, orderId, orderId, orderId, sku, quantity);
    }

    private ConsumerRecord<String, String> awaitDeadLetter(String key) {
        var found = deadLetters.await(record -> key.equals(record.key()), 1, Duration.ofSeconds(30));
        assertThat(found).as("dead letter with key %s", key).hasSize(1);
        return found.getFirst();
    }

    private long deadLetters(String key) {
        return deadLetters.await(record -> key.equals(record.key()), Integer.MAX_VALUE, Duration.ofMillis(300))
                .size();
    }

    private String header(ConsumerRecord<String, String> record, String name) {
        var header = record.headers().lastHeader(name);
        assertThat(header).as("header %s", name).isNotNull();
        return new String(header.value(), StandardCharsets.UTF_8);
    }

    private double secondsSince(long nanoTime) {
        return (System.nanoTime() - nanoTime) / 1_000_000_000.0;
    }

    private MessageEnvelope awaitReply(UUID commandId) {
        var found = events.await(record -> repliesTo(record, commandId), 1, Duration.ofSeconds(60));
        assertThat(found).as("reply to command %s", commandId).isNotEmpty();
        return reader.readEnvelope(found.getFirst().value());
    }

    private List<ConsumerRecord<String, String>> replies(UUID commandId) {
        return events.await(record -> repliesTo(record, commandId), Integer.MAX_VALUE, Duration.ofMillis(300));
    }

    private boolean repliesTo(ConsumerRecord<String, String> record, UUID commandId) {
        return commandId.toString().equals(reader.readEnvelope(record.value()).causationId());
    }

    private long reservations(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM reservation WHERE order_id = ?", Long.class, orderId);
    }
}
