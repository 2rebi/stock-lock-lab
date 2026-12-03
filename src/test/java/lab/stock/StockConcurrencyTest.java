package lab.stock;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static io.restassured.RestAssured.config;
import static io.restassured.RestAssured.given;
import static io.restassured.config.HttpClientConfig.httpClientConfig;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@ActiveProfiles("test")
class StockConcurrencyTest {

    private static final long STOCK_ID = 1L;
    private static final int INITIAL_QUANTITY = 1;
    private static final long WAIT_SECONDS = 10;
    private static final String SCHEMA = "stock_lock_lab_" + UUID.randomUUID().toString().replace("-", "");

    private static final boolean MYSQL = "mysql".equals(System.getProperty("stock.db", System.getenv("LAB_DB")));

    @Autowired
    private StockRepository stocks;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void useFreshSchema(DynamicPropertyRegistry properties) {
        String namespace = MYSQL ? "default_catalog" : "default_schema";
        properties.add("spring.jpa.properties.hibernate." + namespace, () -> SCHEMA);
    }

    @AfterAll
    static void dropRunSchema(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP SCHEMA IF EXISTS " + SCHEMA + (MYSQL ? "" : " CASCADE"));
    }

    @Test
    void allowsOnlyOnePurchaseOverHttp() throws Exception {
        // given
        stocks.saveAndFlush(new Stock(STOCK_ID, INITIAL_QUANTITY));

        CyclicBarrier barrier = new CyclicBarrier(2);
        Callable<Integer> purchase = () -> {
            barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
            return purchaseOverHttp();
        };

        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            // when
            Future<Integer> purchaseA = workers.submit(purchase);
            Future<Integer> purchaseB = workers.submit(purchase);

            int statusA = purchaseA.get(WAIT_SECONDS * 2, TimeUnit.SECONDS);
            int statusB = purchaseB.get(WAIT_SECONDS * 2, TimeUnit.SECONDS);

            // then
            System.out.printf("[HTTP] A=%d B=%d%n", statusA, statusB);
            assertThat(List.of(statusA, statusB)).containsExactlyInAnyOrder(200, 409);
        }
    }

    private int purchaseOverHttp() {
        return given()
                .baseUri("http://127.0.0.1")
                .port(port)
                .config(config().httpClient(httpClientConfig()
                        .connectTimeout(Duration.ofSeconds(WAIT_SECONDS))
                        .readTimeout(Duration.ofSeconds(WAIT_SECONDS * 2))))
                .post("/stocks/{stockId}/purchases", STOCK_ID)
                .statusCode();
    }
}
