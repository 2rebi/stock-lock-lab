# Redis List 대기열로 선착순 구매하기 · HTTP 응답 대기

재고가 두 개 남았을 때 1번과 2번 고객이 구매하고 3번 고객이 품절 안내를 받아야 합니다. 세 사람 중 아무나 두 사람만 성공해도 재고는 0이 됩니다. 이 예제에서는 누가 성공했는지까지 확인합니다.

`example/redis-fifo-wait`은 완성된 독립 예제입니다. 같은 상품에서 서버가 접수 트랜잭션을 커밋한 순서로 번호를 확정합니다. 두 사람이 동시에 눌렀다면 먼저 번호를 확정한 쪽이 앞섭니다. HTTP 응답이 화면에 도착하는 차례는 서로 바뀔 수 있습니다.

접수번호는 PostgreSQL이 발급하고, 워커는 Redis List에서 메시지를 꺼내 재고를 처리합니다. 브로커 전달 순서가 뒤바뀌거나 같은 메시지가 다시 와도 앞번호의 구매 결과가 먼저 확정됩니다.

## 다른 답안 고르기

표에서 행을 바꾸면 요청을 전달하는 대기열이, 열을 바꾸면 고객이 결과를 받는 방법이 달라집니다. 각 브랜치에는 실행할 코드와 테스트가 모두 들어 있습니다.

| 대기열 | 주기적으로 결과 조회 | SSE로 상태 수신 | 구매 HTTP 응답을 열어 두기 |
|---|---|---|---|
| PostgreSQL 단독 | `example/postgres-fifo-polling` | `example/postgres-fifo-sse` | `example/postgres-fifo-wait` |
| PostgreSQL + Redis | `example/redis-fifo-polling` | `example/redis-fifo-sse` | `example/redis-fifo-wait` |
| PostgreSQL + RabbitMQ | `example/rabbitmq-fifo-polling` | `example/rabbitmq-fifo-sse` | `example/rabbitmq-fifo-wait` |

## 시작하기

Java 21과 Docker Compose가 필요합니다. Spring Boot 4.0.10과 Gradle Wrapper 8.14.3을 사용합니다. Compose가 PostgreSQL 19.0과 Redis 8.12.0을 함께 시작합니다.

~~~sh
git switch example/redis-fifo-wait
docker compose up -d --wait
./gradlew test
./gradlew bootRun
~~~

서버는 기본 `http://localhost:8080`에서 요청을 받습니다. DB는 `127.0.0.1:55439/stock_fifo`에 열리며 실습용 사용자 이름과 비밀번호는 모두 `stock_fifo`입니다. 포트가 겹치면 같은 터미널에서 `export FIFO_DB_PORT=55440` 후 Compose와 Gradle을 실행하세요. API 포트는 `SERVER_PORT`로 바꿀 수 있습니다.

새 DB에서 앱을 처음 실행하면 상품 1의 재고는 2개입니다.

### 브랜치를 바꿔 실습할 때

Redis 예제에서 폴링·SSE·HTTP 응답 대기 브랜치의 기본 Compose 프로젝트 이름은 모두 `stock-fifo-redis`입니다. 세 브랜치가 같은 DB 볼륨(`fifo-data`)을 쓰기 때문에 남은 재고와 접수번호, 구매 결과가 그대로 이어집니다. Redis의 큐 데이터도 `redis-data` 볼륨에 남습니다. 다른 대기열 구성으로 옮기면 그 구성의 볼륨을 사용합니다.

1. 현재 앱을 Ctrl+C로 멈추고 **브랜치를 바꾸기 전에** `docker compose down`으로 포트를 비우세요. 데이터는 볼륨에 남습니다.
2. `git switch`로 원하는 브랜치로 옮기세요. **이 구성의 구매 기록과 브로커 데이터를 지우고 재고 2개부터 다시 실습하려면** 이때 `docker compose down -v`를 실행하세요. 세 브랜치가 공유하던 실습 기록이 함께 지워집니다.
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
2. **브로커에 전달** — 접수 행은 워커가 전달할 작업 기록(outbox)이기도 합니다. 발행기는 각 상품의 `last_processed_no + 1` 요청 하나만 골라 다음 재전송 시각을 예약하고 커밋합니다. 그다음 브로커에 상품, 접수번호, 요청 UUID를 보냅니다. 브로커가 멈춰도 구매는 DB에 접수됩니다. 발행기가 예약 직후 꺼지거나 메시지가 사라져도 요청이 대기 중이면 다시 보냅니다. 재전송 간격은 기본 2초이며 `PURCHASE_QUEUE_REDELIVERY_MS`로 조절합니다.
3. **재고 확정** — 소비자는 브로커에서 꺼낸 메시지로 상품 대기열 행을 잠급니다. 현재 처리할 번호와 요청 UUID가 모두 맞을 때만 재고 차감, 결과, 처리 번호를 한 트랜잭션으로 기록합니다. 오래된 메시지나 아직 차례가 오지 않은 번호는 재고를 바꾸지 않습니다. 실제 차례가 오면 DB의 접수 행에서 다시 전송할 수 있습니다.
4. **동시 실행** — 서로 다른 상품은 독립적으로 진행합니다. 같은 상품에서는 앞번호의 결과가 커밋돼야 뒷번호가 발행 대상이 됩니다. 동일 메시지가 두 번 전달될 수 있지만 두 번째 소비 시 처리 번호를 다시 확인하므로 재고는 한 번만 줄어듭니다. 응답을 받는 순서나 모든 상품에 걸친 전역 순서는 보장 범위 밖입니다.

[접수](src/main/java/lab/fifo/PurchaseRequests.java) · [전송 예약](src/main/java/lab/fifo/TicketOutbox.java) · [소비 후 확정](src/main/java/lab/fifo/TicketSettlement.java)

## Redis List로 구매 요청 전달하기

PostgreSQL 릴레이는 상품마다 아직 처리되지 않은 맨 앞 접수 건을 Redis에 보냅니다. `RedisTicketTransport`는 `{stock-fifo}:ready` 리스트의 오른쪽에 표를 넣고(`RPUSH`) 왼쪽에서 꺼냅니다(`LPOP`). 표에는 상품 ID, 접수 번호, 요청 UUID가 들어 있습니다. 잔여 재고와 구매 결과는 PostgreSQL에서 확인합니다.

릴레이가 같은 표를 여러 번 발행할 수 있어 `{stock-fifo}:queued` 집합에 현재 대기 중인 표를 기록합니다. 발행 스크립트는 집합에 새로 추가된 표만 리스트에 넣습니다. 소비 스크립트는 맨 앞의 표 한 장을 꺼내면서 집합에서도 지웁니다. 두 스크립트가 각각 Redis에서 원자적으로 실행되므로 여러 프로세스가 접근해도 대기 중인 표의 위치가 바뀌지 않습니다. 마지막 표를 꺼내면 두 키도 사라집니다. [Redis의 Lua 스크립트 실행](https://redis.io/docs/latest/develop/programmability/eval-intro/)

워커가 표를 꺼낸 직후 멈추면 Redis 리스트에서 그 표는 이미 빠져 있습니다. 구매 처리 트랜잭션이 커밋되기 전이므로 PostgreSQL에는 아직 같은 표가 남고, 릴레이가 다시 보냅니다. 재전송이 첫 처리와 겹쳐도 워커는 DB 트랜잭션 안에서 처리 대상과 순번을 다시 확인합니다. Redis 볼륨은 AOF를 매초 디스크에 동기화합니다. Redis 재시작으로 최근 메시지가 유실된 경우에도 PostgreSQL에 남아 있는 접수 건에서 복구합니다. [Redis AOF 영속성](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)

호스트에서 실행하는 앱은 기본값 `localhost:56379`로 연결합니다. Compose가 공개하는 포트를 바꿀 때는 `FIFO_REDIS_PORT`를 지정합니다. Compose 안에서 실행하려면 `SPRING_DATA_REDIS_HOST=redis`, `SPRING_DATA_REDIS_PORT=6379`를 사용합니다. 테스트를 별도로 실행할 때는 `SPRING_DATA_REDIS_PORT`로 실제 포트를 지정할 수 있습니다. 연결과 명령에 적용할 제한 시간은 각각 `spring.data.redis.connect-timeout`, `spring.data.redis.timeout`이며 예제 설정값은 둘 다 `2s`입니다.

~~~sh
docker compose exec redis redis-cli LRANGE '{stock-fifo}:ready' 0 -1
~~~

워커가 메시지를 가져가면 리스트는 금방 비게 됩니다. 이미 끝난 구매는 아래 SQL에서 확인하세요.

## 브로커가 멈추면

앱과 DB를 켜 둔 상태에서 `docker compose stop redis`를 실행하세요. 새 구매를 접수하면 `202 PENDING`과 조회 주소를 받습니다. 브로커에 연결할 수 없다는 워커 로그가 찍혀도 접수 행은 DB에 남습니다. `docker compose start redis`로 다시 켜면 먼저 접수한 번호부터 결과가 확정됩니다.

## 재고 두 개에 세 사람이 접수하면

앞에서 상품 1을 구매했어도 이 예제는 그대로 따라 할 수 있습니다. 실행 중인 앱을 Ctrl+C로 끝낸 뒤 같은 터미널에서 워커를 끄고 다시 시작하세요. DB와 브로커는 실행 상태로 둡니다.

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

`./gradlew test`는 실제 PostgreSQL, Redis, HTTP 서버를 사용합니다. 테스트마다 실습 데이터를 덮어쓰지 않도록 테스트 클래스별 임시 스키마를 만들고 종료 시 삭제합니다. 같은 DB에서 앱을 사용 중이어도 구매 기록은 보존됩니다.

- [구매 흐름 테스트](src/test/java/lab/fifo/PurchaseFlowTest.java)에서 동시 중복 접수, 8건 동시 접수와 여러 워커의 선착순, 품절 후 재전송, 다른 고객의 조회, 다른 상품의 독립 처리를 검증합니다. 워커의 마지막 SQL을 강제로 실패시켜 재고와 요청 상태가 함께 롤백되는지도 확인합니다.
- [자동 워커 테스트](src/test/java/lab/fifo/ScheduledPurchaseTest.java)는 기본 스케줄러를 켠 상태에서 API에 요청을 보내고, 결과가 `SUCCESS`가 될 때까지 HTTP로 폴링합니다.

[브로커 장애와 재전송 테스트](src/test/java/lab/fifo/BrokerDeliveryTest.java)는 큐에서 메시지를 지운 뒤 재발행해 복구합니다. 늦게 온 중복 메시지와 아직 차례가 오지 않은 메시지가 재고에 미치는 영향도 확인합니다.

이 브랜치는 PostgreSQL 19.0과 Redis 8.12.0에서 `./gradlew clean test bootJar`로 검증했습니다. 테스트 19개가 통과했고, 빌드한 JAR로 README의 응답 대기 예제를 실행해 `SUCCESS` 응답과 재고 1개 차감을 확인했습니다.
