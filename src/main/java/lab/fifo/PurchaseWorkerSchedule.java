package lab.fifo;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "purchase.worker.enabled", havingValue = "true", matchIfMissing = true)
class PurchaseWorkerSchedule {
    private final PurchaseWorker worker;

    PurchaseWorkerSchedule(PurchaseWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${purchase.worker.delay-ms:250}")
    public void publish() {
        worker.publishNext();
    }

    @Scheduled(fixedDelayString = "${purchase.worker.delay-ms:250}")
    public void consume() {
        worker.consumeNext();
    }
}
