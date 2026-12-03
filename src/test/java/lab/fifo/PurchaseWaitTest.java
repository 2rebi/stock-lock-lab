package lab.fifo;

import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "purchase.worker.delay-ms=50", "purchase.wait.poll-ms=50", "purchase.wait.timeout-ms=4000",
        "purchase.wait.max-connections=1"})
@Timeout(30)
class PurchaseWaitTest {
    private static final PostgresTestSchema DATABASE = new PostgresTestSchema();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) throws Exception {
        DATABASE.configureDatabase(properties);
    }

    @AfterAll
    static void cleanUp(@Autowired ThreadPoolTaskScheduler scheduler) throws Exception {
        scheduler.shutdown();
        DATABASE.remove();
    }

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private DataSource dataSource;
    @LocalServerPort
    private int port;

    @Test
    void commitsTheTicketBeforeReplyingWithTheWorkersResult() throws Exception {
        createStock(51);
        UUID key = UUID.randomUUID();
        try (var client = Executors.newVirtualThreadPerTaskExecutor(); Connection held = dataSource.getConnection()) {
            held.setAutoCommit(false);
            try (var statement = held.createStatement()) {
                statement.execute("SELECT id FROM stocks WHERE id = 51 FOR NO KEY UPDATE");
            }
            var pendingPost = client.submit(() -> submit(51, key));
            UUID requestId = awaitCommittedTicket(key);
            String location = "/purchase-requests/" + requestId;
            assertThat(poll(location).jsonPath().getString("status")).isEqualTo("PENDING");
            assertThat(pendingPost.isDone()).isFalse();
            held.rollback();
            Response completed = pendingPost.get(8, TimeUnit.SECONDS);
            assertThat(completed.statusCode()).isEqualTo(200);
            assertThat(completed.getHeader("Location")).isEqualTo(location);
            assertThat(completed.jsonPath().getString("status")).isEqualTo("SUCCESS");
            assertThat(completed.jsonPath().getString("completedAt")).isNotBlank();
            Response replay = submit(51, key);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(replay.jsonPath().getMap("$")).isEqualTo(completed.jsonPath().getMap("$"));
        }
    }

    @Test
    void timesOutWithALocationAndKeepsTheSameTicketThroughPollingAndRetry() throws Exception {
        createStock(52);
        UUID key = UUID.randomUUID();
        String location;
        try (Connection held = dataSource.getConnection()) {
            held.setAutoCommit(false);
            try (var statement = held.createStatement()) {
                statement.executeUpdate("UPDATE stocks SET quantity = 0 WHERE id = 52");
            }
            Response accepted = submit(52, key);
            assertThat(accepted.statusCode()).isEqualTo(202);
            assertThat(accepted.jsonPath().getString("status")).isEqualTo("PENDING");
            location = accepted.getHeader("Location");
            assertThat(location).isEqualTo("/purchase-requests/" + accepted.jsonPath().getString("requestId"));
            assertThat(accepted.getHeader("Cache-Control")).contains("no-store");
            assertThat(poll(location).jsonPath().getString("status")).isEqualTo("PENDING");
            held.commit();
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        Response latest = poll(location);
        while ("PENDING".equals(latest.jsonPath().getString("status")) && System.nanoTime() < deadline) {
            Thread.sleep(50);
            latest = poll(location);
        }
        assertThat(latest.jsonPath().getString("status")).isEqualTo("SOLD_OUT");
        Response replay = submit(52, key);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.getHeader("Location")).isEqualTo(location);
        assertThat(replay.jsonPath().getMap("$")).isEqualTo(latest.jsonPath().getMap("$"));
    }

    @Test
    void aFullWaitSlotReturnsAnAcceptedReceiptForTheOtherBuyer() throws Exception {
        createStock(53);
        createStock(54);
        try (var clients = Executors.newVirtualThreadPerTaskExecutor(); Connection held = dataSource.getConnection()) {
            held.setAutoCommit(false);
            try (var lock = held.createStatement()) {
                lock.execute("SELECT id FROM stocks WHERE id IN (53, 54) FOR NO KEY UPDATE");
            }
            CompletionService<Response> replies = new ExecutorCompletionService<>(clients);
            replies.submit(() -> submit(53, UUID.randomUUID()));
            replies.submit(() -> submit(54, UUID.randomUUID()));

            // 두 재고를 모두 잠갔으므로 먼저 돌아온 202는 대기 자리 부족으로 인한 응답이다.
            var quickReply = replies.poll(3, TimeUnit.SECONDS);
            assertThat(quickReply).isNotNull();
            Response accepted = quickReply.get();
            assertThat(accepted.statusCode()).isEqualTo(202);
            assertThat(accepted.jsonPath().getString("status")).isEqualTo("PENDING");
            assertThat(poll(accepted.getHeader("Location")).jsonPath().getString("status")).isEqualTo("PENDING");
            held.rollback();

            var heldReply = replies.poll(6, TimeUnit.SECONDS);
            assertThat(heldReply).isNotNull();
            Response completed = heldReply.get();
            assertThat(completed.statusCode()).isEqualTo(200);
            assertThat(completed.jsonPath().getString("status")).isEqualTo("SUCCESS");
        }
    }

    @Test
    void rejectsInvalidPurchasesBeforeWaiting() {
        String path = "/stocks/1/purchase-requests/wait";
        assertThat(given().port(port).header("X-Buyer-Id", 7).post(path).statusCode()).isEqualTo(400);
        assertThat(given().port(port).header("Idempotency-Key", UUID.randomUUID().toString())
                .post(path).statusCode()).isEqualTo(400);
        assertThat(given().port(port).header("X-Buyer-Id", 0).header("Idempotency-Key", UUID.randomUUID().toString())
                .post(path).statusCode()).isEqualTo(400);
        assertThat(given().port(port).header("X-Buyer-Id", 7).header("Idempotency-Key", "1-1-1-1-1")
                .post(path).statusCode()).isEqualTo(400);
        assertThat(submit(999, UUID.randomUUID()).statusCode()).isEqualTo(404);
    }

    private UUID awaitCommittedTicket(UUID key) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (System.nanoTime() < deadline) {
            List<UUID> rows = jdbc.queryForList("SELECT request_id FROM purchase_requests WHERE idempotency_key = ?",
                    UUID.class, key);
            if (!rows.isEmpty()) {
                return rows.getFirst();
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Purchase ticket did not commit while the POST was open");
    }

    private void createStock(long id) {
        jdbc.update("INSERT INTO stocks (id, quantity) VALUES (?, 1)", id);
        jdbc.update("INSERT INTO stock_purchase_queues (stock_id) VALUES (?)", id);
    }

    private Response submit(long stock, UUID key) {
        return given().port(port).header("X-Buyer-Id", 7).header("Idempotency-Key", key.toString())
                .post("/stocks/{id}/purchase-requests/wait", stock);
    }

    private Response poll(String location) {
        Response response = given().port(port).header("X-Buyer-Id", 7).get(location);
        assertThat(response.statusCode()).isEqualTo(200);
        return response;
    }
}
