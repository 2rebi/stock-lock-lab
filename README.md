# PostgreSQL 접수번호로 선착순 구매하기

재고가 두 개 남았을 때 1번과 2번 고객이 구매하고 3번 고객이 품절 안내를 받아야 합니다. 세 사람 중 아무나 두 사람만 성공해도 재고는 0이 됩니다. 이 예제에서는 누가 성공했는지까지 확인합니다.

`example/postgres-fifo-polling`은 완성된 독립 예제입니다. 같은 상품에서 서버가 접수 트랜잭션을 커밋한 순서로 번호를 확정합니다. 두 사람이 동시에 눌렀다면 먼저 번호를 확정한 쪽이 앞섭니다. HTTP 응답이 화면에 도착하는 차례는 서로 바뀔 수 있습니다.

## 시작하기

Java 21과 Docker Compose가 필요합니다. Spring Boot 4.0.10, Gradle Wrapper 8.14.3, PostgreSQL 19.0을 사용합니다.

~~~sh
git switch example/postgres-fifo-polling
docker compose up -d --wait
./gradlew test
./gradlew bootRun
~~~

서버는 기본 `http://localhost:8080`에서 요청을 받습니다. DB는 `127.0.0.1:55439/stock_fifo`에 열리며 실습용 사용자 이름과 비밀번호는 모두 `stock_fifo`입니다. 포트가 겹치면 같은 터미널에서 `export FIFO_DB_PORT=55440` 후 Compose와 Gradle을 실행하세요. API 포트는 `SERVER_PORT`로 바꿀 수 있습니다.

새 DB에는 상품 1과 재고 2개가 있습니다. 요청과 결과는 Compose 볼륨에 저장되므로 앱이나 DB를 재시작해도 이어집니다. 마치면 `docker compose down`으로 종료하세요. `docker compose down -v`는 이 예제 DB의 접수 기록과 재고까지 지웁니다.

## 구매 접수와 결과 조회

다른 터미널에서 구매를 접수합니다. 아래는 고객 7이 상품 1을 하나 구매하는 예입니다.

~~~sh
curl -i -X POST http://localhost:8080/stocks/1/purchase-requests \
  -H 'X-Buyer-Id: 7' \
  -H 'Idempotency-Key: f22d7ef2-03df-4cb8-9ed7-76ba72c6c740'
~~~

첫 응답은 `202 Accepted`입니다. 본문에는 `requestId`, `stockId`, `ticketNo`, `status`, `completedAt`이 들어갑니다. 예를 들어 다음처럼 응답하면 접수번호는 1번입니다.

~~~json
{"requestId":"9cb4e166-b805-4f54-a043-4c07e29159aa","stockId":1,"ticketNo":1,"status":"PENDING","completedAt":null}
~~~

응답의 `Location` 경로를 복사해 **같은 고객 번호**로 조회하세요. 아래 예시 UUID를 실제 응답의 값으로 바꿉니다.

~~~sh
curl -i http://localhost:8080/purchase-requests/9cb4e166-b805-4f54-a043-4c07e29159aa \
  -H 'X-Buyer-Id: 7'
~~~

| 요청 | 결과 |
|---|---|
| 새 구매를 접수 | `202 PENDING`. 이미 재고가 없어도 번호를 발급하고 워커가 해당 차례에 품절을 확정합니다. |
| 같은 상품·고객·키로 다시 접수 | 같은 번호와 조회 주소를 반환합니다. 대기 중이면 `202`, 완료됐으면 `200`입니다. 새로운 구매에만 새 UUID를 사용하세요. |
| 내 요청의 결과 조회 | `200`. `PENDING`이면 1초 뒤 다시 조회합니다. `SUCCESS` 또는 `SOLD_OUT`이면 폴링을 끝냅니다. 두 최종 상태에는 완료 시각도 들어 있습니다. |
| 없는 상품에 접수하거나 다른 고객·없는 요청을 조회 | `404` |
| 필수 헤더 누락, 잘못된 UUID, 잘못된 고객 번호 | `400` |

`X-Buyer-Id`는 수강생이 여러 고객을 직접 재현하기 위한 양의 정수입니다. 운영 서비스에서는 인증된 사용자 ID를 사용하세요.

## 번호와 재고가 함께 맞는 이유

| 테이블 | 기록하는 값 |
|---|---|
| `stocks` | 상품 ID와 현재 재고 |
| `stock_purchase_queues` | 각 상품의 마지막 발급 번호와 마지막 처리 번호. 둘 다 0부터 시작합니다. |
| `purchase_requests` | 접수 UUID, 상품과 고객, 재시도 키, 상품별 접수번호, 상태와 시각 |

1. **접수** — API가 상품의 대기열 행에 `FOR UPDATE` 잠금을 잡고 중복 키를 확인합니다. 새 요청이면 번호 발급과 `PENDING` 저장을 한 트랜잭션에 커밋하고 `202`를 응답합니다. 발급 번호가 늘어난 뒤 요청 저장에 실패하면 둘 다 롤백됩니다.
2. **처리** — 워커는 각 상품에서 `last_processed_no + 1`번만 후보로 삼습니다. 다른 워커가 처리 중인 **상품 행**은 `FOR UPDATE OF q SKIP LOCKED`로 건너뛸 수 있습니다. 같은 상품의 다음 고객이 앞 고객을 추월할 수는 없습니다.
3. **확정** — 한 트랜잭션에서 재고가 있을 때만 한 개를 차감하고, 요청 결과와 처리 번호를 기록합니다. 커밋 전에 실패하면 같은 번호가 대기 상태로 남습니다. 커밋 후 재시작하면 다음 번호부터 처리합니다.

[테이블 제약](src/main/resources/schema.sql) · [접수와 중복 확인](src/main/java/lab/fifo/PurchaseRequests.java) · [다음 번호 처리](src/main/java/lab/fifo/PurchaseWorker.java)

## 눈으로 확인하기

새 DB에서 `PURCHASE_WORKER_ENABLED=false ./gradlew bootRun`으로 시작합니다. 고객 1·2·3이 각자 한 번 구매하도록 접수하고, 고객 2는 같은 키로 한 번 더 접수해 보세요. 세 고객은 각각 1·2·3번을 받고, 고객 2의 재요청에도 2번이 돌아옵니다. 서버를 Ctrl+C로 종료한 다음 `./gradlew bootRun`으로 다시 시작하세요. 기본 워커가 대기 중인 요청을 처리합니다.

세 고객의 조회 주소에서 각각 `SUCCESS`, `SUCCESS`, `SOLD_OUT`이 나오는지 확인하세요. 아래 쿼리로 최종 재고 0개, 발급 번호 3, 처리 번호 3도 확인할 수 있습니다.

~~~sh
docker compose exec db psql -U stock_fifo -d stock_fifo -c \
  'SELECT s.quantity, q.last_issued_no, q.last_processed_no FROM stocks s JOIN stock_purchase_queues q ON q.stock_id = s.id WHERE s.id = 1'
~~~

## 자동 테스트

`./gradlew test`는 실제 PostgreSQL과 HTTP 서버를 사용합니다. 테스트마다 실습 데이터를 덮어쓰지 않도록 테스트 클래스별 임시 스키마를 만들고 종료 시 삭제합니다. 같은 DB에서 앱을 사용 중이어도 구매 기록은 보존됩니다.

- [구매 흐름 테스트](src/test/java/lab/fifo/PurchaseFlowTest.java)에서 동시 중복 접수, 8건 동시 접수와 여러 워커의 선착순, 품절 후 재전송, 다른 고객의 조회, 다른 상품의 독립 처리를 검증합니다. 워커의 마지막 SQL을 강제로 실패시켜 재고와 요청 상태가 함께 롤백되는지도 확인합니다.
- [자동 워커 테스트](src/test/java/lab/fifo/ScheduledPurchaseTest.java)는 기본 스케줄러를 켠 상태에서 API에 요청을 보내고, 결과가 `SUCCESS`가 될 때까지 HTTP로 폴링합니다.
