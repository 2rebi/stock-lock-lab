package lab.fifo;

import java.util.UUID;

record Ticket(long stockId, long ticketNo, UUID requestId) {}
