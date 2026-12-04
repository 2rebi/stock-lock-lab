# PostgreSQL 테이블 대기열로 선착순 구매하기 · HTTP 응답 대기

재고가 두 개 남았을 때 1번과 2번 고객이 구매하고 3번 고객이 품절 안내를 받아야 합니다. 세 사람 중 아무나 두 사람만 성공해도 재고는 0이 됩니다. 이 예제에서는 누가 성공했는지까지 확인합니다.

`example/postgres-fifo-wait`은 완성된 독립 예제입니다. 같은 상품에서 서버가 접수 트랜잭션을 커밋한 순서로 번호를 확정합니다. 두 사람이 동시에 눌렀다면 먼저 번호를 확정한 쪽이 앞섭니다. HTTP 응답이 화면에 도착하는 차례는 서로 바뀔 수 있습니다.

## 다른 답안 고르기

표에서 행을 바꾸면 요청을 전달하는 대기열이, 열을 바꾸면 고객이 결과를 받는 방법이 달라집니다. 각 브랜치에는 실행할 코드와 테스트가 모두 들어 있습니다.

| 대기열 | 주기적으로 결과 조회 | SSE로 상태 수신 | 구매 HTTP 응답을 열어 두기 |
|---|---|---|---|
| PostgreSQL 단독 | `example/postgres-fifo-polling` | `example/postgres-fifo-sse` | `example/postgres-fifo-wait` |
| PostgreSQL + Redis | `example/redis-fifo-polling` | `example/redis-fifo-sse` | `example/redis-fifo-wait` |
| PostgreSQL + RabbitMQ | `example/rabbitmq-fifo-polling` | `example/rabbitmq-fifo-sse` | `example/rabbitmq-fifo-wait` |

## 시작하기

Java 21과 Docker Compose가 필요합니다. Spring Boot 4.0.10, Gradle Wrapper 8.14.3, PostgreSQL 19.0을 사용합니다.

~~~sh
git switch example/postgres-fifo-wait
docker compose up -d --wait
./gradlew test
./gradlew bootRun
~~~

서버는 기본 `http://localhost:8080`에서 요청을 받습니다. DB는 `127.0.0.1:55439/stock_fifo`에 열리며 실습용 사용자 이름과 비밀번호는 모두 `stock_fifo`입니다. 포트가 겹치면 같은 터미널에서 `export FIFO_DB_PORT=55440` 후 Compose와 Gradle을 실행하세요. API 포트는 `SERVER_PORT`로 바꿀 수 있습니다.

새 DB에서 앱을 처음 실행하면 상품 1의 재고는 2개입니다.

### 브랜치를 바꿔 실습할 때

PostgreSQL 단독 예제에서 폴링·SSE·HTTP 응답 대기 브랜치의 기본 Compose 프로젝트 이름은 모두 `stock-fifo-example`입니다. 세 브랜치가 같은 DB 볼륨(`fifo-data`)을 쓰기 때문에 남은 재고와 접수번호, 구매 결과가 그대로 이어집니다. 다른 대기열 구성으로 옮기면 그 구성의 볼륨을 사용합니다.

1. 현재 앱을 Ctrl+C로 멈추고 **브랜치를 바꾸기 전에** `docker compose down`으로 포트를 비우세요. 데이터는 볼륨에 남습니다.
2. `git switch`로 원하는 브랜치로 옮기세요. **이 구성의 구매 기록을 지우고 재고 2개부터 다시 실습하려면** 이때 `docker compose down -v`를 실행하세요. 세 브랜치가 공유하던 실습 기록이 함께 지워집니다.
3. 새 브랜치에서 `docker compose up -d --wait`를 실행한 뒤 `./gradlew bootRun`으로 앱을 시작하세요.

볼륨을 남겨 두면 공통 구매 예제에서 쓴 `Idempotency-Key`도 DB에 남습니다. 같은 고객이 같은 상품에 그 키를 다시 보내면 이전 접수번호가 돌아옵니다. 이미 처리가 끝났다면 응답은 `200`, 아직 대기 중이면 `202`입니다. 남은 재고로 새 구매를 접수하려면 키를 새 UUID로 바꾸세요.

## 구매 POST에서 결과 기다리기

`/stocks/{stockId}/purchase-requests/wait`로 구매하면 서버가 접수번호를 커밋한 뒤 원래 POST 연결에서 결과를 기다립니다. 응답 본문은 일반 접수와 같은 영수증이며, `Location`에는 그 영수증의 조회 주소가 들어갑니다.

~~~sh
api=http://localhost:8080
key=$(uuidgen)
buy() {
  curl -si -X POST "$api/stocks/1/purchase-requests/wait" \
    -H 'X-Buyer-Id: 7' -H "Idempotency-Key: $key"
}
reply=$(buy)
printf '%s\n' "$reply"
location=$(printf '%s\n' "$reply" | awk 'tolower($1)=="location:" {gsub("\r","",$2); print $2}')
~~~

| POST 응답 | 고객이 확인할 내용 |
|---|---|
| `200 OK` | 처리 결과가 확정됐습니다. 본문의 `SUCCESS`는 구매 성공, `SOLD_OUT`은 품절입니다. |
| `202 Accepted` | 접수번호는 이미 발급됐습니다. `Location`을 같은 고객으로 조회하고 `PENDING`이면 잠시 뒤 다시 조회하세요. |
| `400` 또는 `404` | 상품이 없으면 `404`입니다. 필수 헤더 누락, 양수가 아닌 고객 ID, 형식에 어긋난 UUID는 `400`입니다. |

~~~sh
curl -i -H 'X-Buyer-Id: 7' "$api$location"
~~~

응답을 받기 전에 연결이 끊겼다면 **같은 셸에서 `buy`를 다시 실행**하세요. 같은 상품·고객·키로 접수하면 같은 번호가 돌아오고, 이미 확정됐으면 `200`으로 그 결과를 받습니다. 새 키를 만들면 별도의 구매로 접수됩니다. 일반 `POST /stocks/{stockId}/purchase-requests`로 즉시 접수증을 받는 방법도 지원합니다.

기본 대기 시간은 5초(`purchase.wait.timeout-ms`), 결과 조회 간격은 250ms(`purchase.wait.poll-ms`), 인스턴스당 대기 한도는 64개(`purchase.wait.max-connections`)입니다. 한도가 차면 접수 직후 `202`와 조회 주소를 반환합니다. `DeferredResult`가 서블릿 요청 스레드를 반납하고, 연결마다 가상 스레드가 짧은 DB 조회를 반복합니다. DB 연결은 매번 조회가 끝날 때 반납합니다. 64건이 대기하면 기본 간격에서 초당 약 256회의 조회가 발생합니다. 워커가 다른 인스턴스에서 처리해도 결과를 확인할 수 있습니다. 클라이언트와 프록시의 응답 제한 시간은 서버 대기 시간과 접수에 걸리는 시간을 함께 고려해 설정하세요. [Spring MVC 비동기 요청](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html)

자동 테스트 `./gradlew test --tests '*PurchaseWaitTest'`는 재고 행 잠금으로 처리를 잠시 지연시키고, POST 응답 전에도 같은 접수번호를 조회할 수 있는지 확인합니다. 잠금을 풀면 실제 워커의 결과가 같은 POST에서 `200`으로 돌아옵니다. 대기 만료와 연결 한도 초과 시 `202`와 조회 주소, 이후 품절 확정, 같은 키 재시도, 잘못된 입력도 검사합니다. [대기 컨트롤러](src/main/java/lab/fifo/PurchaseWaitController.java) · [대기 테스트](src/test/java/lab/fifo/PurchaseWaitTest.java)

## 구매 접수와 공통 조회 API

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

1. **접수** — API가 상품의 대기열 행에 `FOR UPDATE` 잠금을 잡고 중복 키를 확인합니다. 새 요청이면 번호 발급과 `PENDING` 저장을 한 트랜잭션에 커밋합니다. 일반 POST는 이 시점에 `202`를 보내고, `/wait`는 처리 결과를 기다립니다. 발급 번호가 늘어난 뒤 요청 저장에 실패하면 둘 다 롤백됩니다.
2. **처리** — 워커는 각 상품에서 `last_processed_no + 1`번만 후보로 삼습니다. 다른 워커가 처리 중인 **상품 행**은 `FOR UPDATE OF q SKIP LOCKED`로 건너뛸 수 있습니다. 같은 상품의 다음 고객이 앞 고객을 추월할 수는 없습니다.
3. **확정** — 한 트랜잭션에서 재고가 있을 때만 한 개를 차감하고, 요청 결과와 처리 번호를 기록합니다. 커밋 전에 실패하면 같은 번호가 대기 상태로 남습니다. 커밋 후 재시작하면 다음 번호부터 처리합니다.

[테이블 제약](src/main/resources/schema.sql) · [접수와 중복 확인](src/main/java/lab/fifo/PurchaseRequests.java) · [다음 번호 처리](src/main/java/lab/fifo/PurchaseWorker.java)

`purchase_requests`의 대기 행들이 실제 작업 대기열입니다. 발급 번호와 처리 번호는 PostgreSQL에 함께 남습니다. 워커는 트랜잭션이 커밋된 다음에만 다음 번호로 넘어갑니다. [PostgreSQL 행 잠금과 SKIP LOCKED](https://www.postgresql.org/docs/current/sql-select.html)

## 재고 두 개에 세 사람이 접수하면

앞에서 상품 1을 구매했어도 이 예제는 그대로 따라 할 수 있습니다. 실행 중인 앱을 Ctrl+C로 끝낸 뒤 같은 터미널에서 워커를 끄고 다시 시작하세요. PostgreSQL은 계속 실행해 두세요.

~~~sh
PURCHASE_WORKER_ENABLED=false ./gradlew bootRun
~~~

다른 터미널에서 재고 두 개짜리 실습 상품을 하나 만듭니다. 아래 명령이 새 상품 번호를 `STOCK_ID`에 저장합니다. 같은 터미널에서 고객 1, 2, 3이 차례로 접수하고 고객 2가 같은 키로 다시 요청합니다.

~~~sh
STOCK_ID=$(docker compose exec -T db psql -XAtq -v ON_ERROR_STOP=1 -U stock_fifo -d stock_fifo -c '
  WITH product AS (
    INSERT INTO stocks (id, quantity) SELECT max(id) + 1, 2 FROM stocks RETURNING id
  )
  INSERT INTO stock_purchase_queues (stock_id) SELECT id FROM product RETURNING stock_id')
for buyer in 1 2 3 2; do
  curl -fsS -X POST "http://localhost:8080/stocks/$STOCK_ID/purchase-requests" \
    -H "X-Buyer-Id: $buyer" \
    -H "Idempotency-Key: 00000000-0000-4000-8000-00000000000$buyer"
  echo
done
~~~

네 응답의 `ticketNo`는 차례로 1, 2, 3, 2입니다. 고객 2의 두 응답에는 같은 `requestId`가 들어갑니다. 서버를 Ctrl+C로 종료한 뒤 `./gradlew bootRun`으로 다시 시작하세요. 워커가 대기 건을 처리하면 아래 쿼리에서 1·2번은 `SUCCESS`, 3번은 `SOLD_OUT`이 됩니다. 최종 재고는 0, 마지막 발급 번호와 처리 번호는 모두 3입니다.

~~~sh
docker compose exec -T db psql -U stock_fifo -d stock_fifo -c "
  SELECT r.ticket_no, r.buyer_id, r.status, s.quantity, q.last_issued_no, q.last_processed_no
  FROM purchase_requests r JOIN stocks s ON s.id = r.stock_id
  JOIN stock_purchase_queues q ON q.stock_id = r.stock_id
  WHERE r.stock_id = $STOCK_ID ORDER BY r.ticket_no"
~~~

## 자동 테스트

`./gradlew test`는 실제 PostgreSQL과 HTTP 서버를 사용합니다. 테스트마다 실습 데이터를 덮어쓰지 않도록 테스트 클래스별 임시 스키마를 만들고 종료 시 삭제합니다. 같은 DB에서 앱을 사용 중이어도 구매 기록은 보존됩니다.

- [구매 흐름 테스트](src/test/java/lab/fifo/PurchaseFlowTest.java)에서 동시 중복 접수, 8건 동시 접수와 여러 워커의 선착순, 품절 후 재전송, 다른 고객의 조회, 다른 상품의 독립 처리를 검증합니다. 워커의 마지막 SQL을 강제로 실패시켜 재고와 요청 상태가 함께 롤백되는지도 확인합니다.
- [자동 워커 테스트](src/test/java/lab/fifo/ScheduledPurchaseTest.java)는 기본 스케줄러를 켠 상태에서 API에 요청을 보내고, 결과가 `SUCCESS`가 될 때까지 HTTP로 폴링합니다.

이 브랜치는 PostgreSQL 19.0에서 `./gradlew clean test bootJar`로 검증했습니다. 테스트 15개가 통과했고, 빌드한 JAR로 README의 응답 대기 예제를 실행해 `SUCCESS` 응답과 재고 1개 차감을 확인했습니다.
