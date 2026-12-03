package lab.fifo;

import java.time.Instant;
import java.util.UUID;

record PurchaseReceipt(UUID requestId, long stockId, long ticketNo, Status status, Instant completedAt) {
    enum Status { PENDING, SUCCESS, SOLD_OUT }
}
