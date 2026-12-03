package lab.fifo;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

@Component
final class RedisTicketTransport implements TicketTransport {

    private static final RedisScript<Long> ENQUEUE = RedisScript.of("""
            if redis.call('SADD', KEYS[2], ARGV[1]) == 1 then
                return redis.call('RPUSH', KEYS[1], ARGV[1])
            end
            return 0
            """, Long.class);

    private static final RedisScript<String> DEQUEUE = RedisScript.of("""
            local ticket = redis.call('LPOP', KEYS[1])
            if ticket then
                redis.call('SREM', KEYS[2], ticket)
            end
            return ticket
            """, String.class);

    private final StringRedisTemplate redis;
    private final List<String> keys;

    RedisTicketTransport(StringRedisTemplate redis,
            @Value("${purchase.queue.name:stock-fifo}") String queueName) {
        this.redis = redis;
        String prefix = "{" + queueName + "}";
        this.keys = List.of(prefix + ":ready", prefix + ":queued");
    }

    @Override
    public void publish(Ticket ticket) {
        String payload = ticket.stockId() + ":" + ticket.ticketNo() + ":" + ticket.requestId();
        redis.execute(ENQUEUE, keys, payload);
    }

    @Override
    public boolean receive(Consumer<Ticket> handler) {
        String payload = redis.execute(DEQUEUE, keys);
        if (payload == null) {
            return false;
        }
        String[] fields = payload.split(":", 3);
        Ticket ticket = new Ticket(Long.parseLong(fields[0]), Long.parseLong(fields[1]),
                UUID.fromString(fields[2]));
        // 소비 직후 종료돼도 PostgreSQL에 남은 접수 건은 릴레이가 다시 발행한다.
        handler.accept(ticket);
        return true;
    }
}
