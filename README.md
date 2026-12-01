# 동시 재고 차감과 DB 잠금 실습

재고가 1개인 상품에 두 요청이 각각 1개를 차감합니다. 재고가 부족한 요청은 `SOLD_OUT`으로 끝나고, 성공은 트랜잭션이 커밋된 후 집계합니다. 실행 결과에서 **초기 재고 − 성공 건수 = 최종 재고**가 성립하는지 확인하세요.

## 환경 준비

- Java 21, Spring Boot 4.0.10, Gradle Wrapper 8.14.3
- PostgreSQL 17.12, Docker Compose, `READ COMMITTED` 격리 수준

```sh
java -version
docker compose up -d --wait postgres
./gradlew test
```

테스트는 기본으로 `127.0.0.1:55432`의 실습 전용 DB `stock_lab`에 연결합니다. 같은 버전의 PostgreSQL을 따로 실행했다면 `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`로 접속 정보를 지정할 수 있습니다. 테스트는 실행마다 전용 스키마를 만들고 종료할 때 삭제합니다. 실습용 DB에서 스키마를 생성할 수 있는 계정을 사용하세요.

## 30분 실습

준비를 마친 뒤 `starter` 태그에서 실습을 시작합니다. 두 풀이도 각각 같은 태그에서 시작하면 잠금 하나를 적용했을 때의 효과를 비교할 수 있습니다.

| 시간 | 수행 내용 | 완료 조건 |
|---|---|---|
| 6분 | `./gradlew test -Pscenario=baseline`을 실행합니다. | 두 요청이 모두 재고 1을 읽고 성공하는 순서를 찾고, 실제 차감량을 계산합니다. |
| 9분 | `git switch -c exercise/optimistic starter`로 시작해 `Stock`의 TODO에 낙관적 잠금을 적용합니다. `./gradlew test -Pscenario=optimistic`으로 확인합니다. | B가 버전 충돌로 롤백되고, 성공 1건과 최종 재고 0을 확인합니다. |
| 9분 | 첫 풀이를 실습 브랜치에 커밋한 뒤 `git switch -c exercise/pessimistic starter`를 실행합니다. `StockRepository`의 차감용 조회에 비관적 잠금을 적용하고 `./gradlew test -Pscenario=pessimistic`으로 확인합니다. | B가 DB에서 기다렸다가 재고 0을 읽고, 재고 부족으로 끝나는 것을 확인합니다. |
| 6분 | 세 실행 결과를 기록합니다. | 성공·실패 건수, 실패 이유, 최종 재고, 업무 규칙 준수 여부를 설명할 수 있습니다. |

동시 실행은 `StockConcurrencyTest`가 제어합니다. 로그의 `expected_stock`은 초기 재고에서 **보고된 성공 건수**를 뺀 값입니다. 잠금 적용 전 테스트는 의도한 이상 현상을 재현했을 때 통과하므로, 업무 규칙 위반 여부는 `consistent`로 확인하세요.

| 시나리오 | 성공 | 실패 | 최종 재고 | 로그에서 찾을 증거 |
|---|---:|---:|---:|---|
| `baseline` | 2 | 0 | 0 | 두 요청이 재고 1을 읽고 커밋 |
| `optimistic` | 1 | 1 | 0 | 버전 충돌과 롤백 |
| `pessimistic` | 1 | 1 | 0 | DB 잠금 대기, 그 뒤 재고 0 조회 |

## 실행이 예상과 다를 때

- `docker compose ps`에서 DB가 정상 상태인지, 실행한 `-Pscenario`가 현재 수정과 일치하는지 확인합니다. 결과를 다시 출력하려면 테스트 명령에 `--rerun-tasks`를 추가하세요.
- 기본·낙관적 시나리오에서는 같은 상품을 조회하는 두 독립 트랜잭션이 모두 A의 커밋 전에 읽어야 합니다. 비관적 시나리오에서는 차감 서비스 안에서 쓰기 잠금을 적용한 조회가 먼저 실행되어야 합니다.
- JPA가 실행한 SQL을 보고 싶다면 `SPRING_JPA_SHOW_SQL=true ./gradlew test --rerun-tasks -Pscenario=optimistic`을 실행합니다. 비관적 잠금의 조회 SQL을 확인하려면 시나리오를 `pessimistic`으로 바꿉니다.
- 이 실습은 PostgreSQL의 단일 상품 행과 두 요청의 실행 순서를 검증합니다. 다중 행의 교착, 운영 부하에서의 대기 시간, 재시도 정책은 각각 추가 검증이 필요합니다.

## 예시 풀이

`solution/optimistic`과 `solution/pessimistic`에서 각 예시 구현을 확인할 수 있습니다. 각 브랜치에서 `./gradlew test`를 실행하면 해당 시나리오가 기본으로 선택됩니다.

실습을 마친 뒤 `docker compose down`으로 DB를 종료합니다.

## 동시 구매를 HTTP로 확인하기

이 브랜치의 `./gradlew test`는 재고가 1개일 때 두 구매 요청 중 한 건만 성공하는지 확인합니다.

`POST /stocks/{stockId}/purchases`는 해당 상품의 재고를 1개 차감합니다. 응답의 `code`로 결과를 확인할 수 있습니다.

| HTTP 상태 | 코드 | 의미 |
|---:|---|---|
| 200 | `SUCCESS` | 재고 차감이 커밋됐습니다. |
| 409 | `STOCK_CONFLICT` | 먼저 커밋한 요청과 버전이 충돌해 롤백됐습니다. |
| 409 | `SOLD_OUT` | 조회한 재고가 0입니다. |
| 404 | `STOCK_NOT_FOUND` | 해당 상품의 재고 행을 찾을 수 없습니다. |

```sh
docker compose up -d --wait postgres
./gradlew test --tests '*allowsOnlyOnePurchaseOverHttp' --rerun-tasks
```

`@SpringBootTest(RANDOM_PORT)`로 내장 서버를 띄우고, `CyclicBarrier`로 두 스레드가 함께 REST Assured 요청을 보내도록 맞춥니다. [테스트](src/test/java/lab/stock/StockConcurrencyTest.java)는 HTTP `200`과 `409`가 한 건씩 오는지 확인합니다. `409` 응답 본문의 `code`는 서버 처리 순서에 따라 `STOCK_CONFLICT` 또는 `SOLD_OUT`입니다.
