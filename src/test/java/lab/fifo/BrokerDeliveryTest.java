package lab.fifo;

import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "purchase.worker.enabled=false")
class BrokerDeliveryTest {
    private static final PostgresTestSchema DATABASE = new PostgresTestSchema();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) throws Exception {
        DATABASE.configureDatabase(properties);
    }

    @AfterAll
    static void cleanUp() throws Exception {
        DATABASE.remove();
    }

    @Autowired PurchaseRequests requests;
    @Autowired PurchaseWorker worker;
    @Autowired TicketTransport transport;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void resetFixtures() {
        jdbc.execute("TRUNCATE purchase_requests, stock_purchase_queues, stocks");
        jdbc.update("INSERT INTO stocks (id, quantity) VALUES (1, 2)");
        jdbc.update("INSERT INTO stock_purchase_queues (stock_id) VALUES (1)");
    }

    @Test
    void aLostDeliveryIsRepublishedBeforeTheNextTicketCanBeSent() {
        Ticket first = submit();
        Ticket second = submit();
        assertThat(worker.consumeNext()).isFalse();
        worker.publishNext();
        worker.publishNext();
        // 메시지를 꺼내 버린 뒤 DB에는 두 건이 그대로 대기 중이다.
        assertThat(transport.receive(ticket -> assertThat(ticket).isEqualTo(first))).isTrue();
        assertThat(worker.consumeNext()).isFalse();
        assertThat(result(first)).isEqualTo("PENDING");
        assertThat(result(second)).isEqualTo("PENDING");
        assertThat(stock()).isEqualTo(2);

        jdbc.update("UPDATE purchase_requests SET next_delivery_at = '-infinity' WHERE request_id = ?", first.requestId());
        worker.publishNext();
        assertThat(worker.consumeNext()).isTrue();
        assertThat(result(first)).isEqualTo("SUCCESS");
        assertThat(result(second)).isEqualTo("PENDING");
        assertThat(stock()).isEqualTo(1);
        worker.publishNext();
        assertThat(worker.consumeNext()).isTrue();
        assertThat(result(second)).isEqualTo("SUCCESS");
        assertThat(stock()).isZero();
    }

    @Test
    void lateDuplicatesAndOutOfOrderDeliveriesCannotChargeAnotherTicket() {
        Ticket first = submit();
        Ticket second = submit();
        deliver(second);
        deliver(new Ticket(first.stockId(), first.ticketNo(), UUID.randomUUID()));
        assertThat(result(second)).isEqualTo("PENDING");
        assertThat(stock()).isEqualTo(2);
        deliver(first);
        deliver(first);
        assertThat(result(first)).isEqualTo("SUCCESS");
        assertThat(result(second)).isEqualTo("PENDING");
        assertThat(stock()).isEqualTo(1);
        worker.publishNext();
        assertThat(worker.consumeNext()).isTrue();
        assertThat(result(second)).isEqualTo("SUCCESS");
        assertThat(stock()).isZero();
    }

    private Ticket submit() {
        PurchaseReceipt receipt = requests.submit(1, 1, UUID.randomUUID());
        return new Ticket(receipt.stockId(), receipt.ticketNo(), receipt.requestId());
    }

    private void deliver(Ticket ticket) {
        transport.publish(ticket);
        assertThat(worker.consumeNext()).isTrue();
    }

    private String result(Ticket ticket) {
        return requests.find(ticket.requestId(), 1).orElseThrow().status().name();
    }

    private int stock() {
        return jdbc.queryForObject("SELECT quantity FROM stocks WHERE id = 1", Integer.class);
    }
}
