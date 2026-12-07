package com.rbdip.bookstore;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.rbdip.bookstore.order.CreateOrderRequest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.flyway.target=3",
    "spring.jpa.properties.hibernate.generate_statistics=false"
})
class OrderApiDuringBackfillTest {

    private static final String EXISTING_NAME = "Иванов Иван";
    private static final String LEGACY_NAME = "Сидорова Анна";
    private static final int REQUESTS_PER_WORKER = 10;
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TestRestTemplate api;

    @BeforeEach
    void setHttpTimeouts() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(TIMEOUT);
        factory.setReadTimeout(TIMEOUT);
        api.getRestTemplate().setRequestFactory(factory);
    }

    @Test
    void servesOrderReadsDuringBackfillAndAcceptsNewOrdersAfterwards() throws Exception {
        long customerId = jdbc.queryForObject("""
                INSERT INTO customers (full_name, first_name, last_name)
                VALUES (?, 'Иван', 'Иванов') RETURNING id
                """, Long.class, EXISTING_NAME);
        long existingOrder = jdbc.queryForObject(
                "INSERT INTO orders (customer_id) VALUES (?) RETURNING id", Long.class, customerId);
        jdbc.update("INSERT INTO customers (full_name, phone) VALUES (?, ?)", LEGACY_NAME, "legacy");
        assertOrderName(existingOrder, EXISTING_NAME);

        assertThat(migrateDuringReads(customerId, existingOrder).migrationsExecuted).isEqualTo(1);

        long productId = createProduct();
        long legacyOrder = createOrder(productId, "legacy", LEGACY_NAME);
        long newOrder = createOrder(productId, "new-customer", "Петров Пётр");
        assertOrderName(existingOrder, EXISTING_NAME);
        assertOrderName(legacyOrder, LEGACY_NAME);
        assertOrderName(newOrder, "Петров Пётр");
        assertThat(jdbc.queryForMap(
                "SELECT full_name, first_name, last_name FROM customers WHERE phone = ?", "new-customer"))
                .containsEntry("full_name", null)
                .containsEntry("first_name", "Пётр")
                .containsEntry("last_name", "Петров");
    }

    private MigrateResult migrateDuringReads(long customerId, long orderId) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(3);
        try {
            Future<MigrateResult> migration;
            try (Connection blocker = dataSource.getConnection()) {
                blocker.setAutoCommit(false);
                try {
                    // V4 waits at UPDATE while ordinary SELECTs can still read this row.
                    lockCustomer(blocker, customerId);
                    int blockerPid = backendPid(blocker);
                    migration = workers.submit(() -> Flyway.configure().dataSource(dataSource).target("4")
                            .load().migrate());
                    awaitBlockedBackfill(blockerPid, migration);

                    Future<?> firstReader = workers.submit(() -> readOrders(orderId));
                    Future<?> secondReader = workers.submit(() -> readOrders(orderId));
                    firstReader.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                    secondReader.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                    assertThat(migration.isDone()).as("V4 still running after both HTTP workers").isFalse();
                } finally {
                    blocker.rollback();
                }
            }
            return migration.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
    }

    private static void lockCustomer(Connection connection, long customerId) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT id FROM customers WHERE id = ? FOR UPDATE")) {
            statement.setLong(1, customerId);
            statement.executeQuery().close();
        }
    }

    private static int backendPid(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT pg_backend_pid()")) {
            result.next();
            return result.getInt(1);
        }
    }

    private void awaitBlockedBackfill(int blockerPid, Future<MigrateResult> migration)
            throws InterruptedException, ExecutionException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (migration.isDone()) {
                migration.get();
                throw new AssertionError("V4 finished without waiting for the locked customer");
            }
            boolean blocked = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_stat_activity AS activity
                        WHERE ? = ANY(pg_blocking_pids(activity.pid))
                          AND activity.query ILIKE '%UPDATE customers%'
                    )
                    """, Boolean.class, blockerPid));
            if (blocked) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("V4 did not start updating customers while the test held the row lock");
    }

    private void readOrders(long orderId) {
        for (int request = 0; request < REQUESTS_PER_WORKER; request++) {
            assertOrderName(orderId, EXISTING_NAME);
        }
    }

    private void assertOrderName(long orderId, String expectedName) {
        ResponseEntity<JsonNode> response = api.getForEntity("/orders", JsonNode.class);
        assertThat(response.getStatusCode()).as("GET /orders").isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull()
                .filteredOn(order -> order.path("id").asLong() == orderId)
                .singleElement()
                .satisfies(order -> assertThat(order.path("customerFullName").asText())
                        .as("GET /orders, customerFullName for order %d", orderId)
                        .isEqualTo(expectedName));
    }

    private long createProduct() {
        return createdId("/products", Map.of("name", "Refactoring", "price", 40));
    }

    private long createOrder(long productId, String phone, String name) {
        return createdId("/orders", new CreateOrderRequest(name, "Казань", phone, "regular", null,
                List.of(new CreateOrderRequest.Item(productId, 1))));
    }

    private long createdId(String path, Object body) {
        ResponseEntity<JsonNode> response = api.postForEntity(path, body, JsonNode.class);
        assertThat(response.getStatusCode()).as("POST %s, body %s", path, response.getBody())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isNotNull();
        long id = response.getBody().path("id").asLong();
        assertThat(id).isPositive();
        return id;
    }
}
