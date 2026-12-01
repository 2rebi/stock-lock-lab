package lab.stock;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class StockPurchaseController {

    private final StockPurchaseService purchases;

    StockPurchaseController(StockPurchaseService purchases) {
        this.purchases = purchases;
    }

    @PostMapping("/stocks/{stockId}/purchases")
    ResponseEntity<PurchaseResponse> purchaseOne(@PathVariable("stockId") long stockId) {
        StockPurchaseService.Result result = purchases.purchaseOne(stockId);
        HttpStatus status = switch (result) {
            case SUCCESS -> HttpStatus.OK;
            case SOLD_OUT -> HttpStatus.CONFLICT;
        };
        return ResponseEntity.status(status).body(new PurchaseResponse(result.name()));
    }

    record PurchaseResponse(String code) {
    }
}
