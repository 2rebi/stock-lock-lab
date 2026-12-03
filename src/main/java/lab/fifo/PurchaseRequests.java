package lab.fifo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class PurchaseRequests {
    private final JdbcTemplate jdbc;

    PurchaseRequests(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PurchaseReceipt submit(long stockId, long buyerId, UUID key) {
        // 같은 상품의 접수·처리가 이 행을 거친다. 잠금을 얻은 뒤 중복 키를 다시 본다.
        long lastIssued = jdbc.queryForList("""
                SELECT last_issued_no FROM stock_purchase_queues WHERE stock_id = ? FOR UPDATE
                """, Long.class, stockId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        Optional<PurchaseReceipt> existing = jdbc.query("""
                SELECT request_id, stock_id, ticket_no, status, completed_at
                FROM purchase_requests WHERE stock_id = ? AND buyer_id = ? AND idempotency_key = ?
                """, PurchaseRequests::receipt, stockId, buyerId, key).stream().findFirst();
        if (existing.isPresent()) {
            return existing.get();
        }

        long next = Math.incrementExact(lastIssued);
        jdbc.update("UPDATE stock_purchase_queues SET last_issued_no = ? WHERE stock_id = ?", next, stockId);
        return jdbc.queryForObject("""
                INSERT INTO purchase_requests (request_id, stock_id, ticket_no, buyer_id, idempotency_key, status)
                VALUES (?, ?, ?, ?, ?, 'PENDING')
                RETURNING request_id, stock_id, ticket_no, status, completed_at
                """, PurchaseRequests::receipt, UUID.randomUUID(), stockId, next, buyerId, key);
    }

    public Optional<PurchaseReceipt> find(UUID requestId, long buyerId) {
        return jdbc.query("""
                SELECT request_id, stock_id, ticket_no, status, completed_at
                FROM purchase_requests WHERE request_id = ? AND buyer_id = ?
                """, PurchaseRequests::receipt, requestId, buyerId).stream().findFirst();
    }

    private static PurchaseReceipt receipt(ResultSet row, int index) throws SQLException {
        Timestamp completed = row.getTimestamp("completed_at");
        return new PurchaseReceipt(row.getObject("request_id", UUID.class), row.getLong("stock_id"),
                row.getLong("ticket_no"), PurchaseReceipt.Status.valueOf(row.getString("status")),
                completed == null ? null : completed.toInstant());
    }
}
