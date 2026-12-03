package lab.fifo;

import java.util.function.Consumer;

interface TicketTransport {
    void publish(Ticket ticket);
    boolean receive(Consumer<Ticket> handler);
}
