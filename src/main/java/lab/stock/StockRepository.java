package lab.stock;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface StockRepository extends JpaRepository<Stock, Long> {

    // TODO: 비관적 잠금 실습에서 차감용 조회에 쓰기 잠금을 적용하세요.
    Optional<Stock> findStockById(long id);
}
