package lab.stock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StockPurchaseService {

    public enum Result {
        SUCCESS, SOLD_OUT
    }

    private final StockRepository stocks;
    private final StockReadObserver observer;

    StockPurchaseService(StockRepository stocks, ObjectProvider<StockReadObserver> observers) {
        this.stocks = stocks;
        this.observer = observers.getIfAvailable(() -> new StockReadObserver() {});
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result purchaseOne(long stockId) {
        observer.beforeRead();
        Stock stock = stocks.findStockById(stockId).orElseThrow();
        observer.afterRead(stock.quantity());

        return stock.tryDecreaseOne() ? Result.SUCCESS : Result.SOLD_OUT;
    }
}
