package lab.fifo;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;

import com.rabbitmq.client.Connection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RabbitTicketTransportTest {
    private final String queue = "fifo_test_" + UUID.randomUUID();
    private final JsonMapper json = JsonMapper.builder().build();
    private RabbitTicketTransport transport;
    private Connection inspector;

    @BeforeEach
    void open() throws Exception {
        var settings = new StandardEnvironment();
        settings.getPropertySources().addFirst(new MapPropertySource("isolated RabbitMQ queue",
                Map.of("purchase.queue.name", queue, "purchase.queue.expires-ms", 600000)));
        transport = new RabbitTicketTransport(settings, json);
        inspector = RabbitTicketTransport.connectionFactory(settings).newConnection("fifo-test-inspector");
    }

    @AfterEach
    void cleanUp() throws Exception {
        transport.close();
        if (inspector != null) {
            try (var channel = inspector.createChannel()) {
                channel.queueDelete(queue);
            } finally {
                inspector.abort(5000);
            }
        }
    }

    @Test
    void publishesPersistentJsonToADurableQueue() throws Exception {
        var ticket = new Ticket(7, 1, UUID.randomUUID());
        transport.publish(ticket);
        try (var channel = inspector.createChannel()) {
            assertThat(channel.queueDeclarePassive(queue).getMessageCount()).isEqualTo(1);
            // Redeclaration fails on the broker if durable/exclusive/auto-delete flags differ.
            channel.queueDeclare(queue, true, false, false,
                    Map.of("x-queue-type", "classic", "x-expires", 600000L));
            var delivery = channel.basicGet(queue, true);
            assertThat(delivery.getProps().getDeliveryMode()).isEqualTo(2);
            assertThat(delivery.getProps().getContentType()).isEqualTo("application/json");
            assertThat(json.readValue(delivery.getBody(), Ticket.class)).isEqualTo(ticket);
        }
    }

    @Test
    void processesOneTicketAtATimeAndAcksOnlyCompletedCallbacks() {
        var first = new Ticket(3, 1, UUID.randomUUID());
        var second = new Ticket(3, 2, UUID.randomUUID());
        transport.publish(first);
        transport.publish(second);
        var processed = new ArrayList<Ticket>();

        assertThat(transport.receive(processed::add)).isTrue();
        assertThat(processed).containsExactly(first);
        assertThat(transport.receive(processed::add)).isTrue();
        assertThat(transport.receive(processed::add)).isFalse();
        assertThat(processed).containsExactly(first, second);
    }

    @Test
    void failedCallbackLeavesTheSameTicketForRedelivery() {
        var ticket = new Ticket(7, 9, UUID.randomUUID());
        transport.publish(ticket);
        var attempts = new ArrayList<Ticket>();
        var failure = new IllegalStateException("simulated rollback");

        assertThatThrownBy(() -> transport.receive(received -> {
            attempts.add(received);
            throw failure;
        })).isSameAs(failure);

        assertThat(transport.receive(attempts::add)).isTrue();
        assertThat(attempts).containsExactly(ticket, ticket);
        assertThat(transport.receive(attempts::add)).isFalse();
    }
}
