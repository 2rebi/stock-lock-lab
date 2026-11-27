package lab.stock;

// 통합 테스트가 두 요청의 조회 순서를 제어하는 지점입니다.
interface StockReadObserver {

    default void beforeRead() {
    }

    default void afterRead(int quantity) {
    }
}
