package lab.fifo;

import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
class PurchaseEventsController {
    private final PurchaseRequests requests;
    private final long timeoutMs;
    private final long pollNanos;
    private final Semaphore slots;

    PurchaseEventsController(PurchaseRequests requests,
            @Value("${purchase.sse.timeout-ms:30000}") long timeoutMs,
            @Value("${purchase.sse.poll-ms:250}") long pollMs,
            @Value("${purchase.sse.max-connections:64}") int maxConnections) {
        if (timeoutMs < 1 || pollMs < 1 || maxConnections < 1) {
            throw new IllegalArgumentException("SSE timeout, polling interval and capacity must be positive");
        }
        this.requests = requests;
        this.timeoutMs = timeoutMs;
        this.pollNanos = TimeUnit.MILLISECONDS.toNanos(pollMs);
        this.slots = new Semaphore(maxConnections);
    }

    @GetMapping(path = "/purchase-requests/{requestId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> events(@PathVariable("requestId") String requestId,
            @RequestHeader("X-Buyer-Id") long buyerId) throws IOException {
        PurchaseController.requireBuyer(buyerId);
        PurchaseReceipt current = requests.find(PurchaseController.parseUuid(requestId), buyerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        SseEmitter stream = new SseEmitter(timeoutMs);
        if (current.status() != PurchaseReceipt.Status.PENDING) {
            send(stream, current);
            stream.complete();
        } else {
            if (!slots.tryAcquire()) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
                        .cacheControl(CacheControl.noStore()).build();
            }
            Thread observer = Thread.ofVirtual().name("purchase-sse").unstarted(() -> observe(stream, current, buyerId));
            stream.onCompletion(observer::interrupt);
            stream.onError(error -> observer.interrupt());
            stream.onTimeout(() -> {
                observer.interrupt();
                stream.complete();
            });
            observer.start();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no")
                .contentType(MediaType.TEXT_EVENT_STREAM).body(stream);
    }

    private void observe(SseEmitter stream, PurchaseReceipt initial, long buyerId) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try {
            send(stream, initial);
            long remaining = deadline - System.nanoTime();
            while (remaining > 0) {
                TimeUnit.NANOSECONDS.sleep(Math.min(pollNanos, remaining));
                PurchaseReceipt current = requests.find(initial.requestId(), buyerId).orElseThrow();
                if (current.status() != PurchaseReceipt.Status.PENDING) {
                    send(stream, current);
                    break;
                }
                remaining = deadline - System.nanoTime();
            }
            stream.complete();
        } catch (IOException disconnected) {
            // A failed servlet write triggers the container's async error notification.
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            stream.completeWithError(failure);
        } finally {
            slots.release();
        }
    }

    private static void send(SseEmitter stream, PurchaseReceipt receipt) throws IOException {
        stream.send(SseEmitter.event().name("purchase").data(receipt, MediaType.APPLICATION_JSON));
    }
}
