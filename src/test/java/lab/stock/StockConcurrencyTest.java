package lab.stock;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static io.restassured.RestAssured.config;
import static io.restassured.RestAssured.given;
import static io.restassured.config.HttpClientConfig.httpClientConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.hamcrest.Matchers.equalTo;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class StockConcurrencyTest {

    private static final long STOCK_ID = 1L;
    private static final int INITIAL_QUANTITY = 1;
    private static final long WAIT_SECONDS = 10;
    private static final String SCHEMA = "stock_lock_lab_" + UUID.randomUUID().toString().replace("-", "");
    private static final String STOCKS = SCHEMA + ".stocks";

    @Autowired
    private StockRepository stocks;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbc;

    @LocalServerPort
    private int port;

    // 재고 1개에 구매 요청 두 건을 보내고, 시나리오별 SQL 대기와 구매 결과를 비교한다.
    @Test
    void comparesConcurrentPurchasesOverHttp() throws Exception {
        // given
        resetStock();
        String scenario = System.getProperty("stock.scenario", "baseline").toUpperCase(Locale.ROOT);
        ExpectedPurchase expected = switch (scenario) {
            case "BASELINE" -> new ExpectedPurchase("update ", 200, "SUCCESS");
            case "OPTIMISTIC" -> new ExpectedPurchase("update ", 409, "STOCK_CONFLICT");
            case "PESSIMISTIC" -> new ExpectedPurchase("select ", 409, "SOLD_OUT");
            default -> throw new IllegalArgumentException("Unknown stock scenario: " + scenario);
        };

        CyclicBarrier barrier = new CyclicBarrier(2);
        Callable<Response> purchase = () -> {
            barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
            return purchaseOverHttp();
        };

        try (ExecutorService workers = Executors.newFixedThreadPool(2);
                Connection fixture = dataSource.getConnection()) {
            // when
            fixture.setAutoCommit(false);
            Future<Response> purchaseA;
            Future<Response> purchaseB;

            // The test holds the row until both requests reach their first locking statement.
            try {
                int fixturePid = lockStockRow(fixture);
                System.out.printf("[TEST] PostgreSQL backend %d temporarily holds the stock row%n", fixturePid);
                purchaseA = workers.submit(purchase);
                purchaseB = workers.submit(purchase);

                int firstWaiterPid = awaitWaitingQuery(fixturePid, expected.waitingSqlPrefix());
                awaitWaitingQuery(firstWaiterPid, expected.waitingSqlPrefix());
            } finally {
                fixture.rollback();
            }

            Response responseA = purchaseA.get(WAIT_SECONDS * 2, TimeUnit.SECONDS);
            Response responseB = purchaseB.get(WAIT_SECONDS * 2, TimeUnit.SECONDS);

            // then
            assertPurchases(scenario, List.of(responseA, responseB), expected.status(), expected.code());
        }
    }

    // 구매 한 건이 성공하고 남은 재고가 0인지 확인한다.
    @Test
    void purchasesOneWhenStockIsAvailable() {
        resetStock();
        purchaseOverHttp().then().statusCode(200).body("code", equalTo("SUCCESS"));
        assertThat(finalQuantity()).isZero();
    }

    // 마지막 재고를 구매한 뒤 다음 요청은 품절로 처리되고 재고가 0인지 확인한다.
    @Test
    void rejectsAnEmptyStockWithoutDecreasingIt() {
        resetStock();
        purchaseOverHttp().then().statusCode(200).body("code", equalTo("SUCCESS"));
        purchaseOverHttp().then().statusCode(409).body("code", equalTo("SOLD_OUT"));
        assertThat(finalQuantity()).isZero();
    }

    // 각 테스트가 같은 상품과 재고 1개에서 시작하도록 초기화한다.
    private void resetStock() {
        stocks.deleteAllInBatch();
        stocks.saveAndFlush(new Stock(STOCK_ID, INITIAL_QUANTITY));
    }

    // 테스트가 재고 행을 잠시 잠가 두 구매 요청이 겹치게 하고, 잠금을 잡은 DB 세션의 PID를 반환한다.
    private static int lockStockRow(Connection fixture) throws SQLException {
        try (var statement = fixture.prepareStatement(
                "SELECT pg_backend_pid() FROM " + STOCKS + " WHERE id = ? FOR UPDATE")) {
            statement.setLong(1, STOCK_ID);
            statement.setQueryTimeout((int) WAIT_SECONDS);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).as("Test stock exists").isTrue();
                return rows.getInt(1);
            }
        }
    }

    // 지정한 세션에 막힌 구매 요청이 예상한 SQL에서 대기하는지 확인하고, 대기 세션의 PID를 반환한다.
    private int awaitWaitingQuery(int blockerPid, String waitingSqlPrefix) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        do {
            List<WaitingQuery> waiting = jdbc.query("""
                    SELECT pid, query
                    FROM pg_stat_activity
                    WHERE datname = current_database()
                      AND wait_event_type = 'Lock'
                      AND strpos(query, ?) > 0
                      AND ? = ANY(pg_blocking_pids(pid))
                    """, (row, index) -> new WaitingQuery(row.getInt("pid"), row.getString("query")), STOCKS, blockerPid);

            if (!waiting.isEmpty()) {
                assertThat(waiting).hasSize(1);
                WaitingQuery query = waiting.getFirst();
                System.out.printf("[DB] PostgreSQL backend %d waits for %d: %s%n",
                        query.pid(), blockerPid, query.sql());
                assertThat(query.sql()).as("SQL waiting for the stock row")
                        .startsWith(waitingSqlPrefix);
                return query.pid();
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("PostgreSQL did not report a purchase waiting for backend " + blockerPid);
    }

    // HTTP 응답을 검증하고, 실제 재고를 초기 재고에서 성공 건수를 뺀 값과 비교한다.
    private void assertPurchases(String scenario, List<Response> purchases, int secondStatus, String secondCode) {
        Response purchaseA = purchases.get(0);
        Response purchaseB = purchases.get(1);
        System.out.printf("[A] HTTP %d %s%n", purchaseA.statusCode(), purchaseA.asString());
        System.out.printf("[B] HTTP %d %s%n", purchaseB.statusCode(), purchaseB.asString());

        int successes = (int) purchases.stream().filter(response -> response.statusCode() == 200).count();
        int finalStock = finalQuantity();
        int expectedStock = INITIAL_QUANTITY - successes;
        boolean consistent = finalStock == expectedStock && finalStock >= 0;
        System.out.printf("[%s] success=%d failure=%d final_stock=%d expected_stock=%d consistent=%s%n",
                scenario, successes, purchases.size() - successes, finalStock, expectedStock, consistent);

        assertThat(purchases)
                .extracting(Response::statusCode, response -> response.jsonPath().getString("code"))
                .containsExactlyInAnyOrder(tuple(200, "SUCCESS"), tuple(secondStatus, secondCode));
        assertThat(finalStock).isZero();
        assertThat(consistent).as("Stock matches successful purchases").isEqualTo(secondStatus == 409);
    }

    // 구매 처리 후 DB에 저장된 재고 수량을 조회한다.
    private int finalQuantity() {
        return stocks.findById(STOCK_ID).orElseThrow().quantity();
    }

    // 구매 API에 HTTP 요청을 보내 상태 코드와 응답 본문을 받는다.
    private Response purchaseOverHttp() {
        return given()
                .baseUri("http://127.0.0.1")
                .port(port)
                .config(config().httpClient(httpClientConfig()
                        .connectTimeout(Duration.ofSeconds(WAIT_SECONDS))
                        .readTimeout(Duration.ofSeconds(WAIT_SECONDS * 2))))
                .post("/stocks/{stockId}/purchases", STOCK_ID);
    }

    // 실행마다 별도 스키마를 사용해 다른 테스트 실행의 재고 데이터와 겹치지 않게 한다.
    @DynamicPropertySource
    static void useFreshSchema(DynamicPropertyRegistry properties) {
        properties.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    // 모든 테스트가 끝나면 이번 실행에서 만들었던 스키마를 삭제한다.
    @AfterAll
    static void dropRunSchema(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private record WaitingQuery(int pid, String sql) {
    }

    private record ExpectedPurchase(String waitingSqlPrefix, int status, String code) {
    }
}
