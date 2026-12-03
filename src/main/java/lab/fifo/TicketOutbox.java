package lab.fifo;

import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class TicketOutbox {
    private final JdbcTemplate jdbc;
    private final long redeliveryMs;

    TicketOutbox(JdbcTemplate jdbc, @Value("${purchase.queue.redelivery-ms:2000}") long redeliveryMs) {
        if (redeliveryMs <= 0) {
            throw new IllegalArgumentException("purchase.queue.redelivery-ms must be positive");
        }
        this.jdbc = jdbc;
        this.redeliveryMs = redeliveryMs;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<Ticket> claimHead() {
        var heads = jdbc.query("""
                SELECT q.stock_id, r.ticket_no, r.request_id
                FROM stock_purchase_queues q
                JOIN purchase_requests r
                  ON r.stock_id = q.stock_id AND r.ticket_no = q.last_processed_no + 1
                WHERE r.status = 'PENDING' AND r.next_delivery_at <= clock_timestamp()
                ORDER BY r.next_delivery_at, r.created_at, q.stock_id
                LIMIT 1 FOR UPDATE OF q SKIP LOCKED
                """, (rs, row) -> new Ticket(rs.getLong("stock_id"), rs.getLong("ticket_no"),
                        rs.getObject("request_id", UUID.class)));
        if (heads.isEmpty()) {
            return Optional.empty();
        }
        Ticket ticket = heads.getFirst();
        // 다음 전송 시각만 예약한다. 브로커 연결은 이 트랜잭션이 끝난 뒤에 연다.
        jdbc.update("""
                UPDATE purchase_requests
                SET next_delivery_at = clock_timestamp() + ? * interval '1 millisecond'
                WHERE request_id = ?
                """, redeliveryMs, ticket.requestId());
        return Optional.of(ticket);
    }
}
