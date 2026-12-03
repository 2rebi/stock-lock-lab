package lab.fifo;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class PurchaseWorker {
    private final JdbcTemplate jdbc;

    PurchaseWorker(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean processNext() {
        // SKIP LOCKED는 상품에만 적용한다. 한 상품에서는 바로 다음 번호만 후보가 된다.
        List<Ticket> tickets = jdbc.query("""
                SELECT q.stock_id, r.ticket_no
                FROM stock_purchase_queues q
                JOIN purchase_requests r
                  ON r.stock_id = q.stock_id AND r.ticket_no = q.last_processed_no + 1
                WHERE q.last_processed_no < q.last_issued_no AND r.status = 'PENDING'
                ORDER BY r.created_at, q.stock_id
                LIMIT 1 FOR UPDATE OF q SKIP LOCKED
                """, (rs, row) -> new Ticket(rs.getLong("stock_id"), rs.getLong("ticket_no")));
        if (tickets.isEmpty()) {
            return false;
        }
        Ticket next = tickets.getFirst();
        int decreased = jdbc.update("""
                UPDATE stocks SET quantity = quantity - 1 WHERE id = ? AND quantity > 0
                """, next.stockId());
        PurchaseReceipt.Status status = decreased == 1 ? PurchaseReceipt.Status.SUCCESS : PurchaseReceipt.Status.SOLD_OUT;
        int finished = jdbc.update("""
                UPDATE purchase_requests SET status = ?, completed_at = clock_timestamp()
                WHERE stock_id = ? AND ticket_no = ? AND status = 'PENDING'
                """, status.name(), next.stockId(), next.number());
        if (finished != 1) {
            throw new IllegalStateException("Expected one pending request for " + next);
        }
        jdbc.update("UPDATE stock_purchase_queues SET last_processed_no = ? WHERE stock_id = ?",
                next.number(), next.stockId());
        return true;
    }

    private record Ticket(long stockId, long number) {}
}
