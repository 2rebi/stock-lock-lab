package lab.fifo;

import java.net.URI;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class PurchaseController {
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}");
    private final PurchaseRequests requests;

    PurchaseController(PurchaseRequests requests) {
        this.requests = requests;
    }

    @PostMapping("/stocks/{stockId}/purchase-requests")
    ResponseEntity<PurchaseReceipt> submit(@PathVariable("stockId") long stockId,
            @RequestHeader("X-Buyer-Id") long buyerId, @RequestHeader("Idempotency-Key") String key) {
        requireBuyer(buyerId);
        PurchaseReceipt receipt = requests.submit(stockId, buyerId, parseUuid(key));
        return submissionResponse(receipt);
    }

    static ResponseEntity<PurchaseReceipt> submissionResponse(PurchaseReceipt receipt) {
        HttpStatus status = receipt.status() == PurchaseReceipt.Status.PENDING ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).location(URI.create("/purchase-requests/" + receipt.requestId()))
                .cacheControl(CacheControl.noStore()).body(receipt);
    }

    @GetMapping("/purchase-requests/{requestId}")
    ResponseEntity<PurchaseReceipt> poll(@PathVariable("requestId") String requestId,
            @RequestHeader("X-Buyer-Id") long buyerId) {
        requireBuyer(buyerId);
        PurchaseReceipt receipt = requests.find(parseUuid(requestId), buyerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
    }

    static UUID parseUuid(String value) {
        if (!UUID_FORMAT.matcher(value).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return UUID.fromString(value);
    }

    static void requireBuyer(long buyerId) {
        if (buyerId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }
}
