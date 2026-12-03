package lab.fifo;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringJUnitConfig(classes = DataRedisAutoConfiguration.class,
        initializers = ConfigDataApplicationContextInitializer.class)
class RedisTicketTransportTest {

    @Autowired
    StringRedisTemplate redis;

    private final String queueName = "test-" + UUID.randomUUID();
    private RedisTicketTransport transport;

    @BeforeEach
    void isolateQueue() {
        transport = new RedisTicketTransport(redis, queueName);
    }

    @AfterEach
    void deleteTestKeys() {
        redis.delete(List.of("{" + queueName + "}:ready", "{" + queueName + "}:queued"));
    }

    @Test
    void duplicatesKeepTheirOriginalQueuePosition() {
        Ticket first = new Ticket(7, 41, UUID.randomUUID());
        Ticket second = new Ticket(7, 42, UUID.randomUUID());
        transport.publish(first);
        transport.publish(second);
        transport.publish(first);

        List<Ticket> delivered = new ArrayList<>();
        assertThat(transport.receive(delivered::add)).isTrue();
        assertThat(transport.receive(delivered::add)).isTrue();
        assertThat(transport.receive(delivered::add)).isFalse();
        assertThat(delivered).containsExactly(first, second);
    }

    @Test
    void relayCanRepublishAfterConsumerFailure() {
        Ticket ticket = new Ticket(7, 41, UUID.randomUUID());
        transport.publish(ticket);
        assertThatThrownBy(() -> transport.receive(ignored -> {
            throw new IllegalStateException("worker failed");
        })).isInstanceOf(IllegalStateException.class);

        // 실제 실행 시 PostgreSQL 릴레이가 아직 확정되지 않은 같은 표를 다시 보낸다.
        transport.publish(ticket);
        List<Ticket> delivered = new ArrayList<>();
        assertThat(transport.receive(delivered::add)).isTrue();
        assertThat(transport.receive(delivered::add)).isFalse();
        assertThat(delivered).containsExactly(ticket);
    }
}
