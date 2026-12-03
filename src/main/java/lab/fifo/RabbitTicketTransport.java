package lab.fifo;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import jakarta.annotation.PreDestroy;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class RabbitTicketTransport implements TicketTransport {
    private static final int TIMEOUT_MS = 5000;
    private static final AMQP.BasicProperties PERSISTENT_JSON = new AMQP.BasicProperties.Builder()
            .contentType("application/json").deliveryMode(2).build();

    private final JsonMapper json;
    private final String queue;
    private final Map<String, Object> queueArguments;
    private final ConnectionFactory factory;
    private Connection connection;

    RabbitTicketTransport(Environment settings, JsonMapper json) {
        this.json = json;
        this.queue = settings.getProperty("purchase.queue.name", "stock.purchase.tickets");
        Long expiresMs = settings.getProperty("purchase.queue.expires-ms", Long.class);
        this.queueArguments = expiresMs == null ? Map.of("x-queue-type", "classic")
                : Map.of("x-queue-type", "classic", "x-expires", expiresMs);
        this.factory = connectionFactory(settings);
    }

    static ConnectionFactory connectionFactory(Environment settings) {
        var factory = new ConnectionFactory();
        factory.setHost(settings.getProperty("FIFO_RABBITMQ_HOST", "127.0.0.1"));
        factory.setPort(settings.getProperty("FIFO_RABBITMQ_PORT", Integer.class, 55672));
        factory.setUsername(settings.getProperty("FIFO_RABBITMQ_USER", "stock_fifo"));
        factory.setPassword(settings.getProperty("FIFO_RABBITMQ_PASSWORD", "stock_fifo"));
        factory.setConnectionTimeout(TIMEOUT_MS);
        factory.setHandshakeTimeout(TIMEOUT_MS);
        factory.setChannelRpcTimeout(TIMEOUT_MS);
        factory.setRequestedHeartbeat(10);
        factory.setAutomaticRecoveryEnabled(false);
        return factory;
    }

    // Share the TCP connection. Each in-flight delivery owns its own channel and delivery tag.
    private synchronized Connection connection() throws IOException, TimeoutException {
        if (connection == null || !connection.isOpen()) {
            connection = factory.newConnection("stock-fifo");
        }
        return connection;
    }

    private void declareQueue(Channel channel) throws IOException {
        channel.queueDeclare(queue, true, false, false, queueArguments);
    }

    @Override
    public void publish(Ticket ticket) {
        try (Channel channel = connection().createChannel()) {
            declareQueue(channel);
            channel.confirmSelect();
            var returned = new AtomicBoolean();
            channel.addReturnListener(message -> returned.set(true));
            channel.basicPublish("", queue, true, PERSISTENT_JSON, json.writeValueAsBytes(ticket));
            channel.waitForConfirmsOrDie(TIMEOUT_MS);
            // A mandatory publish can be returned AND confirmed when its queue has disappeared.
            if (returned.get()) {
                throw new IllegalStateException("RabbitMQ returned a ticket for queue " + queue);
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while confirming a ticket", failure);
        } catch (IOException | TimeoutException failure) {
            throw new IllegalStateException("Cannot confirm a ticket on queue " + queue, failure);
        }
    }

    @Override
    public boolean receive(Consumer<Ticket> handler) {
        try (Channel channel = connection().createChannel()) {
            declareQueue(channel);
            GetResponse delivery = channel.basicGet(queue, false);
            if (delivery == null) {
                return false;
            }
            // Closing this channel on a decoding or handler failure requeues the unacknowledged ticket.
            handler.accept(json.readValue(delivery.getBody(), Ticket.class));
            channel.basicAck(delivery.getEnvelope().getDeliveryTag(), false);
            return true;
        } catch (IOException | TimeoutException failure) {
            throw new IllegalStateException("Cannot receive or acknowledge a ticket on queue " + queue, failure);
        }
    }

    @PreDestroy
    synchronized void close() {
        if (connection != null) {
            connection.abort(TIMEOUT_MS);
        }
    }
}
