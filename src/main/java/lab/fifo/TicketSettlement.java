package lab.fifo;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class TicketSettlement {
    private final JdbcTemplate jdbc;

    TicketSettlement(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void settle(Ticket ticket) {
        var cursors = jdbc.query("SELECT last_processed_no FROM stock_purchase_queues WHERE stock_id = ? FOR UPDATE",
                (rs, row) -> rs.getLong(1), ticket.stockId());
        if (cursors.isEmpty() || cursors.getFirst() + 1 != ticket.ticketNo()) {
            return;
        }
        var pending = jdbc.query("""
                SELECT request_id FROM purchase_requests
                WHERE stock_id = ? AND ticket_no = ? AND status = 'PENDING'
                """, (rs, row) -> rs.getObject(1, UUID.class), ticket.stockId(), ticket.ticketNo());
        if (pending.isEmpty() || !pending.getFirst().equals(ticket.requestId())) {
            return;
        }

        int decreased = jdbc.update("UPDATE stocks SET quantity = quantity - 1 WHERE id = ? AND quantity > 0",
                ticket.stockId());
        var status = decreased == 1 ? PurchaseReceipt.Status.SUCCESS : PurchaseReceipt.Status.SOLD_OUT;
        jdbc.update("UPDATE purchase_requests SET status = ?, completed_at = clock_timestamp() WHERE request_id = ?",
                status.name(), ticket.requestId());
        jdbc.update("UPDATE stock_purchase_queues SET last_processed_no = ? WHERE stock_id = ?",
                ticket.ticketNo(), ticket.stockId());
    }
}
