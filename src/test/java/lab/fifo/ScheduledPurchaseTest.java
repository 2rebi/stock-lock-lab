package lab.fifo;

import java.time.Duration;
import java.util.UUID;

import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "purchase.worker.delay-ms=50")
class ScheduledPurchaseTest {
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

    @LocalServerPort
    private int port;

    @Test
    void pollingSeesTheAutomaticWorkerCompleteAnAcceptedRequest() throws Exception {
        Response accepted = given().port(port).header("X-Buyer-Id", 7)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .post("/stocks/1/purchase-requests");
        assertThat(accepted.statusCode()).isEqualTo(202);
        String url = accepted.getHeader("Location");
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        Response result;
        do {
            result = given().port(port).header("X-Buyer-Id", 7).get(url);
            assertThat(result.statusCode()).isEqualTo(200);
            if (!result.jsonPath().getString("status").equals("PENDING")) {
                break;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        assertThat(result.jsonPath().getString("status")).isEqualTo("SUCCESS");
        assertThat(result.jsonPath().getString("completedAt")).isNotBlank();
    }
}
