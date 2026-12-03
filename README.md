# 동시 재고 차감과 DB 잠금 실습

재고가 1개인 상품에 두 요청이 각각 1개를 차감합니다. 재고가 부족한 요청은 `SOLD_OUT`으로 끝나고, 성공은 트랜잭션이 커밋된 후 집계합니다. 실행 결과에서 **초기 재고 − 성공 건수 = 최종 재고**가 성립하는지 확인하세요.

## 실습 DB 선택

Java 21을 준비한 뒤 아래에서 DB 하나를 선택하세요. H2는 메모리에서 실행되므로 Docker 없이 바로 시작할 수 있습니다. 세 DB 모두 구매 트랜잭션의 격리 수준은 `READ COMMITTED`입니다.

| DB | 준비 | 낙관적 잠금 풀이 테스트 |
|---|---|---|
| H2 (기본값) | Java 21 | `./gradlew test` |
| PostgreSQL 17.12 | `docker compose up -d --wait postgres` | `./gradlew test -Pdb=postgresql` |
| MySQL 8.4 (InnoDB) | `docker compose up -d --wait mysql` | `./gradlew test -Pdb=mysql` |

한 터미널에서 같은 DB로 계속 실습하려면 `export ORG_GRADLE_PROJECT_db=mysql`처럼 설정하면 이후의 테스트와 `./gradlew bootRun`에 적용됩니다. `unset ORG_GRADLE_PROJECT_db`로 기본값으로 돌아갑니다.

Compose의 접속 주소는 PostgreSQL `127.0.0.1:55432`, MySQL `127.0.0.1:53306`이며 데이터베이스 이름은 모두 `stock_lab`입니다. 별도 서버를 사용하면 해당 `-Pdb`를 선택하고 `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`로 접속 정보를 지정하세요. 테스트는 실행마다 `stock_lock_lab_`으로 시작하는 스키마(MySQL에서는 데이터베이스)를 만들고 종료할 때 삭제합니다. PostgreSQL에는 스키마 생성 권한이 필요합니다. MySQL 실습 계정에 필요한 권한은 [초기화 SQL](docker/mysql/lab-grants.sql)에 있습니다.

## 30분 실습

세 DB를 지원하는 시작점은 `starter-multidb` 태그입니다. 두 풀이 모두 이 태그에서 시작하세요.

```sh
git switch --detach starter-multidb
```

| 시간 | 수행 내용 | 완료 조건 |
|---|---|---|
| 6분 | `./gradlew test -Pscenario=baseline`을 실행합니다. | 두 요청이 모두 재고 1을 읽고 성공하는 순서를 찾고, 실제 차감량을 계산합니다. |
| 9분 | `git switch -c exercise/optimistic starter-multidb`로 시작해 [`Stock`](src/main/java/lab/stock/Stock.java)의 TODO에 낙관적 잠금을 적용합니다. `./gradlew test -Pscenario=optimistic`으로 확인합니다. | 한 요청이 버전 충돌로 롤백되고, 성공 1건과 최종 재고 0을 확인합니다. |
| 9분 | 첫 풀이를 실습 브랜치에 커밋한 뒤 `git switch -c exercise/pessimistic starter-multidb`를 실행합니다. [`StockRepository`](src/main/java/lab/stock/StockRepository.java)의 차감용 조회에 비관적 잠금을 적용하고 `./gradlew test -Pscenario=pessimistic`으로 확인합니다. | 한 요청이 DB에서 기다렸다가 재고 0을 읽고, 재고 부족으로 끝나는 것을 확인합니다. |
| 6분 | 세 실행 결과를 기록합니다. | 성공·실패 건수, 실패 이유, 최종 재고, 업무 규칙 준수 여부를 설명할 수 있습니다. |

시작점에서 분기한 실습 브랜치의 `StockConcurrencyTest`가 동시 실행을 제어합니다. 로그의 `expected_stock`은 초기 재고에서 **보고된 성공 건수**를 뺀 값입니다. 잠금 적용 전 테스트는 의도한 이상 현상을 재현했을 때 통과하므로, 업무 규칙 위반 여부는 `consistent`로 확인하세요.

| 시나리오 | 성공 | 실패 | 최종 재고 | `expected_stock` | `consistent` | 로그에서 찾을 증거 |
|---|---:|---:|---:|---:|---|---|
| `baseline` | 2 | 0 | 0 | -1 | `false` | 두 요청이 재고 1을 읽고 커밋 |
| `optimistic` | 1 | 1 | 0 | 0 | `true` | 한 요청이 버전 충돌로 롤백 |
| `pessimistic` | 1 | 1 | 0 | 0 | `true` | 한 요청이 DB 잠금을 기다린 뒤 품절 처리 (`SOLD_OUT`) |

`main`의 HTTP 실습 테스트는 `CyclicBarrier`로 두 `POST /stocks/{stockId}/purchases` 요청을 함께 시작합니다. 별도의 테스트용 DB 연결이 재고 행을 잠시 잠급니다. 기본·낙관적 시나리오에서는 두 요청의 `UPDATE`가, 비관적 시나리오에서는 잠금을 요청하는 `SELECT`가 대기합니다. 두 요청이 대기 상태에 들어가면 테스트용 잠금을 해제하고 HTTP 응답과 최종 재고를 비교합니다. HTTP 응답의 A·B는 클라이언트 요청 구분이며, 실제 DB 대기 순서는 `[DB]` 로그에서 확인합니다.

## 실행이 예상과 다를 때

- 실행한 `-Pscenario`가 현재 구현과 일치하는지 확인합니다. PostgreSQL과 MySQL은 `docker compose ps`에서 선택한 서비스가 `healthy`인지 확인하세요. 결과를 다시 출력하려면 테스트 명령에 `--rerun-tasks`를 추가하세요.
- 기본·낙관적 시나리오에서는 같은 상품을 조회하는 두 독립 트랜잭션이 모두 A의 커밋 전에 읽어야 합니다. 비관적 시나리오에서는 차감 서비스 안에서 쓰기 잠금을 적용한 조회가 먼저 실행되어야 합니다.
- JPA가 실행한 SQL을 보고 싶다면 `SPRING_JPA_SHOW_SQL=true ./gradlew test --rerun-tasks -Pscenario=optimistic`을 실행합니다. 비관적 잠금의 조회 SQL을 확인하려면 시나리오를 `pessimistic`으로 바꿉니다.
- 잠금 대기는 H2의 `INFORMATION_SCHEMA.SESSIONS`, PostgreSQL의 `pg_stat_activity`와 `pg_blocking_pids()`, MySQL의 `performance_schema.data_lock_waits`에서 확인합니다. `[DB]` 로그의 `session A waits for B`는 A 세션이 B 세션의 잠금을 기다린다는 뜻입니다. DB에 따라 두 요청이 같은 세션을 기다리거나 한 요청이 다른 요청 뒤에서 기다릴 수 있습니다.

## 예시 풀이

이 브랜치는 낙관적 잠금의 예시 풀이입니다. `solution/optimistic`과 `solution/pessimistic` 모두 위에서 선택한 DB로 HTTP 테스트를 실행할 수 있습니다.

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
./gradlew test --tests '*allowsOnlyOnePurchaseOverHttp' --rerun-tasks
```

`@SpringBootTest(RANDOM_PORT)`로 내장 서버를 띄우고, `CyclicBarrier`로 두 스레드가 함께 REST Assured 요청을 보내도록 맞춥니다. [테스트](src/test/java/lab/stock/StockConcurrencyTest.java)는 HTTP `200`과 `409`가 한 건씩 오는지 확인합니다. `409` 응답 본문의 `code`는 서버 처리 순서에 따라 `STOCK_CONFLICT` 또는 `SOLD_OUT`입니다.

Compose를 사용했다면 실습을 마친 뒤 `docker compose down`으로 DB를 종료합니다.
