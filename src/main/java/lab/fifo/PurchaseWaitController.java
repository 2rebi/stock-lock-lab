package lab.fifo;

import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

@RestController
class PurchaseWaitController {
    private final PurchaseRequests requests;
    private final long timeoutMs;
    private final long pollNanos;
    private final Semaphore slots;

    PurchaseWaitController(PurchaseRequests requests,
            @Value("${purchase.wait.timeout-ms:5000}") long timeoutMs,
            @Value("${purchase.wait.poll-ms:250}") long pollMs,
            @Value("${purchase.wait.max-connections:64}") int maxConnections) {
        if (timeoutMs < 1 || pollMs < 1 || maxConnections < 1) {
            throw new IllegalArgumentException("Wait timeout, polling interval and capacity must be positive");
        }
        this.requests = requests;
        this.timeoutMs = timeoutMs;
        this.pollNanos = TimeUnit.MILLISECONDS.toNanos(pollMs);
        this.slots = new Semaphore(maxConnections);
    }

    @PostMapping("/stocks/{stockId}/purchase-requests/wait")
    DeferredResult<ResponseEntity<PurchaseReceipt>> submitAndWait(@PathVariable("stockId") long stockId,
            @RequestHeader("X-Buyer-Id") long buyerId, @RequestHeader("Idempotency-Key") String key) {
        PurchaseController.requireBuyer(buyerId);
        PurchaseReceipt initial = requests.submit(stockId, buyerId, PurchaseController.parseUuid(key));
        ResponseEntity<PurchaseReceipt> initialResponse = PurchaseController.submissionResponse(initial);
        var result = new DeferredResult<ResponseEntity<PurchaseReceipt>>(timeoutMs, initialResponse);
        if (initial.status() != PurchaseReceipt.Status.PENDING || !slots.tryAcquire()) {
            result.setResult(initialResponse);
            return result;
        }

        Thread observer = Thread.ofVirtual().name("purchase-wait")
                .unstarted(() -> observe(result, initial.requestId(), buyerId, initialResponse));
        result.onCompletion(observer::interrupt);
        result.onError(error -> observer.interrupt());
        result.onTimeout(observer::interrupt);
        observer.start();
        return result;
    }

    private void observe(DeferredResult<ResponseEntity<PurchaseReceipt>> result, UUID requestId, long buyerId,
            ResponseEntity<PurchaseReceipt> initialResponse) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try {
            long remaining = deadline - System.nanoTime();
            while (remaining > 0) {
                TimeUnit.NANOSECONDS.sleep(Math.min(pollNanos, remaining));
                PurchaseReceipt latest = requests.find(requestId, buyerId).orElseThrow();
                if (latest.status() != PurchaseReceipt.Status.PENDING) {
                    result.setResult(PurchaseController.submissionResponse(latest));
                    return;
                }
                remaining = deadline - System.nanoTime();
            }
            result.setResult(initialResponse);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            result.setErrorResult(failure);
        } finally {
            slots.release();
        }
    }

}
