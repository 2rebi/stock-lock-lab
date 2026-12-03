package lab.fifo;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "purchase.worker.enabled=false")
class PurchaseFlowTest {
    private static final PostgresTestSchema DATABASE = new PostgresTestSchema();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) throws Exception {
        DATABASE.configureDatabase(properties);
    }

    @AfterAll
    static void cleanUp() throws Exception {
        DATABASE.remove();
    }

    @Autowired
    private PurchaseWorker worker;
    @Autowired
    private PurchaseRequests requests;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private DataSource dataSource;

    // 스케줄러의 발행 주기와 소비 주기를 테스트에서 한 번씩 진행한다.
    private boolean step() {
        worker.publishNext();
        return worker.consumeNext();
    }

    @Autowired
    private TicketTransport transport;

    @BeforeEach
    void resetFixtures() {
        while (transport.receive(ignored -> {})) {
            // 이전 테스트에서 재전송한 메시지까지 현재 큐에서 비운다.
        }
        jdbc.execute("TRUNCATE purchase_requests, stock_purchase_queues, stocks");
        jdbc.update("INSERT INTO stocks (id, quantity) VALUES (1, 2), (2, 1)");
        jdbc.update("INSERT INTO stock_purchase_queues (stock_id) VALUES (1), (2)");
    }

    @LocalServerPort
    private int port;

    @Test
    void acceptsAndPollsTheSamePendingTicket() {
        UUID key = UUID.randomUUID();
        Response first = submit(1, 7, key);
        assertThat(first.statusCode()).isEqualTo(202);
        String location = first.getHeader("Location");
        assertThat(location).isEqualTo("/purchase-requests/" + first.jsonPath().getString("requestId"));
        assertThat(first.jsonPath().getString("status")).isEqualTo("PENDING");
        assertThat(first.jsonPath().getLong("ticketNo")).isEqualTo(1);
        Response pending = poll(location, 7);
        assertThat(pending.statusCode()).isEqualTo(200);
        assertThat(pending.jsonPath().getString("status")).isEqualTo("PENDING");
        assertThat(pending.jsonPath().getMap("$")).containsEntry("completedAt", null);
        assertThat(pending.getHeader("Cache-Control")).contains("no-store");
        assertThat(submit(1, 7, key).getHeader("Location")).isEqualTo(location);
    }

    @Test
    void processesTicketsInOrderAndReplaysFinalResults() {
        UUID keyB = UUID.randomUUID();
        String a = submit(1, 1, UUID.randomUUID()).getHeader("Location");
        String b = submit(1, 2, keyB).getHeader("Location");
        String c = submit(1, 3, UUID.randomUUID()).getHeader("Location");
        assertThat(submit(1, 2, keyB).getHeader("Location")).isEqualTo(b);
        assertThat(poll(b, 2).jsonPath().getLong("ticketNo")).isEqualTo(2);
        assertThat(poll(c, 3).jsonPath().getLong("ticketNo")).isEqualTo(3);

        assertThat(step()).isTrue();
        assertThat(status(a, 1)).isEqualTo("SUCCESS");
        assertThat(status(b, 2)).isEqualTo("PENDING");
        assertThat(step()).isTrue();
        Response replay = submit(1, 2, keyB);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.getHeader("Location")).isEqualTo(b);
        assertThat(replay.jsonPath().getString("completedAt")).isNotBlank();
        assertThat(status(b, 2)).isEqualTo("SUCCESS");
        assertThat(status(c, 3)).isEqualTo("PENDING");
        assertThat(step()).isTrue();
        assertThat(status(c, 3)).isEqualTo("SOLD_OUT");
        assertThat(step()).isFalse();
        assertThat(queueState()).containsExactly(0L, 3L, 3L, 3L);
    }

    @Test
    void concurrentDuplicateSubmissionsShareOneTicket() throws Exception {
        UUID sameKey = UUID.randomUUID();
        List<Response> responses = simultaneously(8, () -> submit(1, 11, sameKey));
        assertThat(responses).allMatch(response -> response.statusCode() == 202);
        assertThat(responses).extracting(response -> response.getHeader("Location"))
                .containsOnly(responses.getFirst().getHeader("Location"));
        assertThat(queueState()).containsExactly(2L, 1L, 1L, 0L);
    }

    @Test
    void concurrentBuyersReceiveConsecutiveTicketsAndOnlyTheFirstTwoWin() throws Exception {
        List<Response> receipts = simultaneously(8, () -> submit(1, 11, UUID.randomUUID()));
        assertThat(receipts).allMatch(response -> response.statusCode() == 202);
        assertThat(receipts).extracting(r -> r.jsonPath().getInt("ticketNo"))
                .containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8);
        simultaneously(4, () -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (queueState().getLast() < 8 && System.nanoTime() < deadline) {
                if (!step()) {
                    Thread.sleep(10);
                }
            }
            return true;
        });
        for (Response receipt : receipts) {
            String expected = receipt.jsonPath().getInt("ticketNo") <= 2 ? "SUCCESS" : "SOLD_OUT";
            assertThat(status(receipt.getHeader("Location"), 11)).isEqualTo(expected);
        }
        assertThat(queueState()).containsExactly(0L, 8L, 8L, 8L);
    }

    @Test
    void retriesTheSameTicketAfterAWorkerTransactionRollsBack() {
        String a = submit(1, 1, UUID.randomUUID()).getHeader("Location");
        String b = submit(1, 2, UUID.randomUUID()).getHeader("Location");
        // Fail the last SQL of the worker transaction, after inventory and status updates.
        jdbc.execute("ALTER TABLE stock_purchase_queues ADD CONSTRAINT simulated_failure CHECK (last_processed_no = 0)");
        try {
            assertThatThrownBy(this::step).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(queueState()).containsExactly(2L, 2L, 2L, 0L);
            assertThat(status(a, 1)).isEqualTo("PENDING");
            assertThat(status(b, 2)).isEqualTo("PENDING");
        } finally {
            jdbc.execute("ALTER TABLE stock_purchase_queues DROP CONSTRAINT simulated_failure");
        }
        jdbc.update("UPDATE purchase_requests SET next_delivery_at = '-infinity' WHERE stock_id = 1 AND ticket_no = 1");
        assertThat(step()).isTrue();
        assertThat(status(a, 1)).isEqualTo("SUCCESS");
        assertThat(status(b, 2)).isEqualTo("PENDING");
        assertThat(queueState()).containsExactly(1L, 2L, 2L, 1L);
    }

    @Test
    void aLockedProductDoesNotBlockAnotherProduct() throws Exception {
        UUID key = UUID.randomUUID();
        String one = submit(1, 7, key).getHeader("Location");
        Response two = submit(2, 7, key);
        assertThat(two.jsonPath().getInt("ticketNo")).isEqualTo(1);
        try (var executor = Executors.newSingleThreadExecutor();
                Connection held = dataSource.getConnection()) {
            held.setAutoCommit(false);
            try (var statement = held.createStatement()) {
                statement.execute("SELECT stock_id FROM stock_purchase_queues WHERE stock_id = 1 FOR UPDATE");
                assertThat(executor.submit(this::step).get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(status(one, 7)).isEqualTo("PENDING");
                assertThat(status(two.getHeader("Location"), 7)).isEqualTo("SUCCESS");
            } finally {
                held.rollback();
            }
        }
        assertThat(step()).isTrue();
        assertThat(status(one, 7)).isEqualTo("SUCCESS");
    }

    @Test
    void scopesKeysByBuyerAndKeepsReceiptsPrivateToTheBuyerHeader() {
        UUID key = UUID.randomUUID();
        Response first = submit(1, 7, key);
        Response second = submit(1, 8, key);
        assertThat(second.jsonPath().getInt("ticketNo")).isEqualTo(2);
        assertThat(poll(first.getHeader("Location"), 8).statusCode()).isEqualTo(404);
        assertThat(poll("/purchase-requests/" + UUID.randomUUID(), 7).statusCode()).isEqualTo(404);
        assertThat(submit(99, 7, key).statusCode()).isEqualTo(404);
        assertThat(submit(1, 0, key).statusCode()).isEqualTo(400);
        assertThat(given().port(port).header("X-Buyer-Id", "oops").header("Idempotency-Key", key.toString())
                .post("/stocks/1/purchase-requests").statusCode()).isEqualTo(400);
        assertThat(given().port(port).header("X-Buyer-Id", 7)
                .post("/stocks/1/purchase-requests").statusCode()).isEqualTo(400);
        assertThat(given().port(port).header("X-Buyer-Id", 7).header("Idempotency-Key", "oops")
                .post("/stocks/1/purchase-requests").statusCode()).isEqualTo(400);
        assertThat(given().port(port).get(first.getHeader("Location")).statusCode()).isEqualTo(400);
    }

    // quantity, request row count, last issued ticket, last processed ticket
    private List<Long> queueState() {
        return jdbc.queryForObject("""
                SELECT s.quantity, (SELECT count(*) FROM purchase_requests r WHERE r.stock_id = s.id),
                       q.last_issued_no, q.last_processed_no
                FROM stocks s JOIN stock_purchase_queues q ON s.id = q.stock_id WHERE s.id = 1
                """, (rs, row) -> List.of(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)));
    }

    private String status(String location, long buyer) {
        Response response = poll(location, buyer);
        assertThat(response.statusCode()).isEqualTo(200);
        return response.jsonPath().getString("status");
    }

    private static <T> List<T> simultaneously(int clients, Callable<T> action) throws Exception {
        var start = new CyclicBarrier(clients);
        try (var threads = Executors.newFixedThreadPool(clients)) {
            List<Future<T>> tasks = new ArrayList<>();
            for (int i = 0; i < clients; i++) {
                tasks.add(threads.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return action.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (var task : tasks) {
                results.add(task.get(15, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    @Test
    void invalidUuidSpellingIsRejected() {
        assertThat(given().port(port).header("X-Buyer-Id", 7).header("Idempotency-Key", "1-1-1-1-1")
                .post("/stocks/1/purchase-requests").statusCode()).isEqualTo(400);
        assertThat(poll("/purchase-requests/1-1-1-1-1", 7).statusCode()).isEqualTo(400);
    }

    @Test
    void acceptsEmptyStockAndReturnsTheSameSoldOutResultOnReplay() {
        jdbc.update("UPDATE stocks SET quantity = 0 WHERE id = 1");
        UUID key = UUID.randomUUID();
        Response accepted = submit(1, 7, key);
        assertThat(accepted.statusCode()).isEqualTo(202);
        assertThat(step()).isTrue();
        Response replay = submit(1, 7, key);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.getHeader("Location")).isEqualTo(accepted.getHeader("Location"));
        assertThat(replay.jsonPath().getString("status")).isEqualTo("SOLD_OUT");
        assertThat(replay.jsonPath().getString("completedAt")).isNotBlank();
        assertThat(queueState()).containsExactly(0L, 1L, 1L, 1L);
    }

    @Test
    void aFailedInsertRollsBackTheTicketCounter() {
        jdbc.execute("ALTER TABLE purchase_requests ADD CONSTRAINT reject_test_buyer CHECK (buyer_id <> 7)");
        try {
            assertThatThrownBy(() -> requests.submit(1, 7, UUID.randomUUID()))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(queueState()).containsExactly(2L, 0L, 0L, 0L);
        } finally {
            jdbc.execute("ALTER TABLE purchase_requests DROP CONSTRAINT reject_test_buyer");
        }
        assertThat(submit(1, 7, UUID.randomUUID()).jsonPath().getLong("ticketNo")).isEqualTo(1);
    }

    private Response submit(long stock, long buyer, UUID key) {
        return given().port(port).header("X-Buyer-Id", buyer).header("Idempotency-Key", key.toString())
                .post("/stocks/{id}/purchase-requests", stock);
    }

    private Response poll(String location, long buyer) {
        return given().port(port).header("X-Buyer-Id", buyer).get(location);
    }
}
