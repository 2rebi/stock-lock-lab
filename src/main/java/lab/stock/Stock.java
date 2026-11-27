package lab.stock;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "stocks")
public class Stock {

    @Id
    private Long id;
    private int quantity;

    // TODO: 낙관적 잠금 실습에서 버전 필드를 추가하세요.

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
