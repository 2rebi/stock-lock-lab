package lab.stock;

import java.util.NoSuchElementException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StockPurchaseService {

    public enum Result {
        SUCCESS, SOLD_OUT
    }

    private final StockRepository stocks;

    StockPurchaseService(StockRepository stocks) {
        this.stocks = stocks;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result purchaseOne(long stockId) {
        Stock stock = stocks.findStockById(stockId)
                .orElseThrow(() -> new StockNotFoundException(stockId));
        return stock.tryDecreaseOne() ? Result.SUCCESS : Result.SOLD_OUT;
    }

    static final class StockNotFoundException extends NoSuchElementException {
        StockNotFoundException(long stockId) {
            super("Stock not found: " + stockId);
        }
    }
}
