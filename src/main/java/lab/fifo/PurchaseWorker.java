package lab.fifo;

import org.springframework.stereotype.Service;

@Service
class PurchaseWorker {
    private final TicketOutbox outbox;
    private final TicketTransport transport;
    private final TicketSettlement settlement;

    PurchaseWorker(TicketOutbox outbox, TicketTransport transport, TicketSettlement settlement) {
        this.outbox = outbox;
        this.transport = transport;
        this.settlement = settlement;
    }

    public void publishNext() {
        outbox.claimHead().ifPresent(transport::publish);
    }

    public boolean consumeNext() {
        return transport.receive(settlement::settle);
    }
}
