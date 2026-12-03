package lab.fifo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.util.Iterator;
import java.util.UUID;
import java.util.stream.Stream;
import javax.sql.DataSource;

import io.restassured.path.json.JsonPath;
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
        "purchase.worker.delay-ms=50", "purchase.sse.poll-ms=50",
        "purchase.sse.timeout-ms=4000", "purchase.sse.max-connections=1"})
@Timeout(30)
class PurchaseEventsTest {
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
    void streamsPendingThenSuccessAndReplaysTheFinalSnapshotOnReconnect() throws Exception {
        createStock(41, 1);
        try (HttpClient client = HttpClient.newHttpClient(); Connection held = dataSource.getConnection()) {
            lockInventory(held, 41);
            String location = submit(41);
            HttpResponse<Stream<String>> response = connect(client, location);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/event-stream");
            assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            try (Stream<String> body = response.body()) {
                var lines = body.iterator();
                JsonPath pending = nextEvent(lines);
                assertThat(pending.getString("status")).isEqualTo("PENDING");
                held.rollback();
                JsonPath completed = nextEvent(lines);
                assertThat(completed.getString("requestId")).isEqualTo(pending.getString("requestId"));
                assertThat(completed.getString("status")).isEqualTo("SUCCESS");
                assertThat(completed.getString("completedAt")).isNotBlank();
                assertThat(lines.hasNext()).isFalse();
            }
            try (Stream<String> body = connect(client, location).body()) {
                var replay = body.iterator();
                assertThat(nextEvent(replay).getString("status")).isEqualTo("SUCCESS");
                assertThat(replay.hasNext()).isFalse();
            }
        }
    }

    @Test
    void closesAPendingStreamAtTimeoutAndReleasesItsSlot() throws Exception {
        createStock(42, 1);
        try (HttpClient client = HttpClient.newHttpClient(); Connection held = dataSource.getConnection()) {
            held.setAutoCommit(false);
            try (var statement = held.createStatement()) {
                statement.executeUpdate("UPDATE stocks SET quantity = 0 WHERE id = 42");
            }
            String location = submit(42);
            try (Stream<String> body = connect(client, location).body()) {
                var lines = body.iterator();
                assertThat(nextEvent(lines).getString("status")).isEqualTo("PENDING");
                Response busy = given().port(port).header("X-Buyer-Id", 7).get(location + "/events");
                assertThat(busy.statusCode()).isEqualTo(503);
                assertThat(busy.getHeader("Retry-After")).isEqualTo("1");
                assertThat(lines.hasNext()).isFalse();
            }
            try (Stream<String> body = connect(client, location).body()) {
                var lines = body.iterator();
                assertThat(nextEvent(lines).getString("status")).isEqualTo("PENDING");
                held.commit();
                assertThat(nextEvent(lines).getString("status")).isEqualTo("SOLD_OUT");
                assertThat(lines.hasNext()).isFalse();
            }
        }
    }

    @Test
    void validatesTheBuyerAndRequestBeforeOpeningTheStream() {
        String path = submit(1) + "/events";
        assertThat(given().port(port).get(path).statusCode()).isEqualTo(400);
        assertThat(given().port(port).header("X-Buyer-Id", 0).get(path).statusCode()).isEqualTo(400);
        assertThat(given().port(port).header("X-Buyer-Id", 8).get(path).statusCode()).isEqualTo(404);
        assertThat(given().port(port).header("X-Buyer-Id", 7)
                .get("/purchase-requests/1-1-1-1-1/events").statusCode()).isEqualTo(400);
        assertThat(given().port(port).header("X-Buyer-Id", 7)
                .get("/purchase-requests/" + UUID.randomUUID() + "/events").statusCode()).isEqualTo(404);
    }

    private void createStock(long id, int quantity) {
        jdbc.update("INSERT INTO stocks (id, quantity) VALUES (?, ?)", id, quantity);
        jdbc.update("INSERT INTO stock_purchase_queues (stock_id) VALUES (?)", id);
    }

    private void lockInventory(Connection connection, long stock) throws Exception {
        connection.setAutoCommit(false);
        try (var statement = connection.prepareStatement("SELECT id FROM stocks WHERE id = ? FOR NO KEY UPDATE")) {
            statement.setLong(1, stock);
            statement.execute();
        }
    }

    private String submit(long stock) {
        Response response = given().port(port).header("X-Buyer-Id", 7)
                .header("Idempotency-Key", UUID.randomUUID().toString()).post("/stocks/{id}/purchase-requests", stock);
        assertThat(response.statusCode()).isEqualTo(202);
        return response.getHeader("Location");
    }

    private HttpResponse<Stream<String>> connect(HttpClient client, String location) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + location + "/events"))
                .header("X-Buyer-Id", "7").header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(10)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofLines());
    }

    private static JsonPath nextEvent(Iterator<String> lines) {
        assertThat(lines.next()).isEqualTo("event:purchase");
        String data = lines.next();
        assertThat(data).startsWith("data:");
        assertThat(lines.next()).isEmpty();
        return JsonPath.from(data.substring("data:".length()));
    }
}
