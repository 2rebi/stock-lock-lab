package lab.stock;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(StockConcurrencyTest.ObservationConfiguration.class)
class StockConcurrencyTest {

    private static final long STOCK_ID = 1L;
    private static final int INITIAL_QUANTITY = 1;
    private static final long WAIT_SECONDS = 10;
    private static final String SCHEMA = "stock_lock_lab_" + UUID.randomUUID().toString().replace("-", "");

    @Autowired
    private StockRepository stocks;

    @Autowired
    private StockPurchaseService purchases;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TestReadObserver observer;

    @DynamicPropertySource
    static void useFreshSchema(DynamicPropertyRegistry properties) {
        properties.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @AfterAll
    static void dropRunSchema(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @BeforeEach
    void resetStock() {
        stocks.deleteAllInBatch();
        stocks.saveAndFlush(new Stock(STOCK_ID, INITIAL_QUANTITY));
    }

    @Test
    void purchasesOneWhenStockIsAvailable() {
        assertThat(purchases.purchaseOne(STOCK_ID)).isEqualTo(StockPurchaseService.Result.SUCCESS);
        assertThat(finalQuantity()).isZero();
    }

    @Test
    void rejectsAnEmptyStockWithoutDecreasingIt() {
        assertThat(purchases.purchaseOne(STOCK_ID)).isEqualTo(StockPurchaseService.Result.SUCCESS);
        assertThat(purchases.purchaseOne(STOCK_ID)).isEqualTo(StockPurchaseService.Result.SOLD_OUT);
        assertThat(finalQuantity()).isZero();
    }

    @Test
    void comparesTwoConcurrentPurchases() throws Exception {
        Scenario scenario = Scenario.valueOf(System.getProperty("stock.scenario").toUpperCase(Locale.ROOT));
        ReadStage requestA = new ReadStage("A");
        ReadStage requestB = new ReadStage("B");
        ExecutorService workers = Executors.newFixedThreadPool(2);

        try {
            Future<Outcome> first = workers.submit(() -> purchase(requestA));
            assertThat(awaitRead(requestA)).isEqualTo(INITIAL_QUANTITY);

            Future<Outcome> second = workers.submit(() -> purchase(requestB));
            if (scenario == Scenario.PESSIMISTIC) {
                await(requestB.queryStarting, "B starts its stock query");
                awaitDatabaseLock(requestA, requestB);
            } else {
                assertThat(awaitRead(requestB)).isEqualTo(INITIAL_QUANTITY);
            }

            requestA.resume.countDown();
            Outcome firstResult = first.get(WAIT_SECONDS, TimeUnit.SECONDS);
            if (scenario == Scenario.PESSIMISTIC) {
                assertThat(awaitRead(requestB)).isZero();
            }
            requestB.resume.countDown();
            Outcome secondResult = second.get(WAIT_SECONDS, TimeUnit.SECONDS);

            verifyResults(scenario, firstResult, secondResult);
        } finally {
            requestA.resume.countDown();
            requestB.resume.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("Both request workers finish").isTrue();
        }
    }

    private Outcome purchase(ReadStage stage) {
        observer.watch(stage);
        try {
            Outcome outcome = switch (purchases.purchaseOne(STOCK_ID)) {
                case SUCCESS -> Outcome.SUCCESS;
                case SOLD_OUT -> Outcome.SOLD_OUT;
            };
            System.out.printf("[%s] committed: %s%n", stage.name, outcome);
            return outcome;
        } catch (OptimisticLockingFailureException conflict) {
            System.out.printf("[%s] rolled back: CONFLICT (%s)%n", stage.name, conflict.getClass().getSimpleName());
            return Outcome.CONFLICT;
        } finally {
            observer.stopWatching();
        }
    }

    private void awaitDatabaseLock(ReadStage holder, ReadStage waiter) throws InterruptedException {
        assertThat(waiter.pid).isNotEqualTo(holder.pid);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (waiter.read.getCount() > 0 && System.nanoTime() < deadline) {
            boolean blocked = Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, holder.pid, waiter.pid));
            if (blocked) {
                System.out.printf("[%s] PostgreSQL reports that backend %d is waiting for backend %d (%s)%n",
                        waiter.name, waiter.pid, holder.pid, holder.name);
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("B did not wait on A's row lock. Check the lock on the stock lookup.");
    }

    private void verifyResults(Scenario scenario, Outcome first, Outcome second) {
        int successes = (first == Outcome.SUCCESS ? 1 : 0) + (second == Outcome.SUCCESS ? 1 : 0);
        int failures = 2 - successes;
        int actualQuantity = finalQuantity();
        int expectedQuantity = INITIAL_QUANTITY - successes;
        boolean consistent = actualQuantity == expectedQuantity && actualQuantity >= 0;
        System.out.printf("[%s] success=%d failure=%d final_stock=%d expected_stock=%d consistent=%s%n",
                scenario, successes, failures, actualQuantity, expectedQuantity, consistent);

        assertThat(first).isEqualTo(Outcome.SUCCESS);
        assertThat(second).as("Outcome of request B").isEqualTo(scenario.secondOutcome);
        assertThat(successes).isEqualTo(scenario == Scenario.BASELINE ? 2 : 1);
        assertThat(failures).isEqualTo(scenario == Scenario.BASELINE ? 0 : 1);
        assertThat(actualQuantity).isZero();
        assertThat(consistent).as("Stock matches successful purchases").isEqualTo(scenario != Scenario.BASELINE);
    }

    private int finalQuantity() {
        return stocks.findById(STOCK_ID).orElseThrow().quantity();
    }

    private static int awaitRead(ReadStage stage) throws InterruptedException {
        await(stage.read, stage.name + " reads stock");
        System.out.printf("[%s] read stock=%d%n", stage.name, stage.quantity);
        return stage.quantity;
    }

    private static void await(CountDownLatch latch, String action) throws InterruptedException {
        assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)).as(action).isTrue();
    }

    private enum Outcome {
        SUCCESS, SOLD_OUT, CONFLICT
    }

    private enum Scenario {
        BASELINE(Outcome.SUCCESS),
        OPTIMISTIC(Outcome.CONFLICT),
        PESSIMISTIC(Outcome.SOLD_OUT);

        private final Outcome secondOutcome;

        Scenario(Outcome secondOutcome) {
            this.secondOutcome = secondOutcome;
        }
    }

    private static class ReadStage {
        private final String name;
        private final CountDownLatch queryStarting = new CountDownLatch(1);
        private final CountDownLatch read = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private int pid;
        private int quantity;

        ReadStage(String name) {
            this.name = name;
        }
    }

    @TestConfiguration
    static class ObservationConfiguration {

        @Bean
        TestReadObserver testReadObserver(JdbcTemplate jdbc) {
            return new TestReadObserver(jdbc);
        }
    }

    static class TestReadObserver implements StockReadObserver {
        private final ThreadLocal<ReadStage> request = new ThreadLocal<>();
        private final JdbcTemplate jdbc;

        TestReadObserver(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        void watch(ReadStage stage) {
            request.set(stage);
        }

        void stopWatching() {
            request.remove();
        }

        @Override
        public void beforeRead() {
            ReadStage stage = request.get();
            if (stage != null) {
                stage.pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                stage.queryStarting.countDown();
            }
        }

        @Override
        public void afterRead(int quantity) {
            ReadStage stage = request.get();
            if (stage == null) {
                return;
            }
            stage.quantity = quantity;
            stage.read.countDown();
            try {
                await(stage.resume, stage.name + " can continue after reading");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while coordinating " + stage.name, interrupted);
            }
        }
    }
}
