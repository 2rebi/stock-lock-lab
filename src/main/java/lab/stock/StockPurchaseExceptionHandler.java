package lab.stock;

import lab.stock.StockPurchaseController.PurchaseResponse;
import lab.stock.StockPurchaseService.StockNotFoundException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = StockPurchaseController.class)
class StockPurchaseExceptionHandler {

    @ExceptionHandler(OptimisticLockingFailureException.class)
    ResponseEntity<PurchaseResponse> stockConflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new PurchaseResponse("STOCK_CONFLICT"));
    }

    @ExceptionHandler(StockNotFoundException.class)
    ResponseEntity<PurchaseResponse> stockNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new PurchaseResponse("STOCK_NOT_FOUND"));
    }
}
