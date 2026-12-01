package lab.stock;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

@Entity
@Table(name = "stocks")
public class Stock {

    @Id
    private Long id;
    private int quantity;

    @Version
    private Long version;

    protected Stock() {
    }

    Stock(long id, int quantity) {
        this.id = id;
        this.quantity = quantity;
    }

    int quantity() {
        return quantity;
    }

    boolean tryDecreaseOne() {
        if (quantity <= 0) {
            return false;
        }
        quantity--;
        return true;
    }
}
