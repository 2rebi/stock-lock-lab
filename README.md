# 동시 재고 차감과 DB 잠금 실습

재고가 1개인 상품에 두 요청이 각각 1개를 차감합니다. 재고가 부족한 요청은 `SOLD_OUT`으로 끝나고, 성공은 트랜잭션이 커밋된 후 집계합니다. 실행 결과에서 **초기 재고 − 성공 건수 = 최종 재고**가 성립하는지 확인하세요.

## 실습 DB 선택

Java 21에서 H2를 사용하면 `./gradlew test` 한 줄로 시작할 수 있습니다. MySQL이나 PostgreSQL을 사용하려면 Docker Compose 2.20.3 이상을 준비하고, 같은 터미널에서 `LAB_DB`를 한 번 설정하세요.

| DB | 터미널에서 선택 | 연결 위치 |
|---|---|---|
| H2 (기본값) | 설정 생략 | JVM 메모리 |
| MySQL 9.7.4.1 LTS | `export LAB_DB=mysql` | `127.0.0.1:53306/stock_lab` |
| PostgreSQL 19.0 | `export LAB_DB=postgresql` | `127.0.0.1:55432/stock_lab` |

예를 들어 MySQL로 실습하려면 아래 세 줄을 실행하세요. PostgreSQL은 첫 줄의 값만 `postgresql`로 바꿉니다. PowerShell에서는 첫 줄을 `$env:LAB_DB = "mysql"`처럼 입력합니다.

```sh
export LAB_DB=mysql
docker compose up -d --wait
./gradlew test
```

이전 버전에서 이 프로젝트의 `postgres` 또는 `mysql` 컨테이너를 사용했다면 첫 전환 전에 임시 데이터를 지워도 되는지 확인하고 `docker compose down --remove-orphans`를 한 번 실행하세요. 이전 서비스가 새 `db`와 함께 남는 것을 방지합니다.

**DB를 전환하려면** 같은 디렉터리에서 `LAB_DB`를 바꾸고 `docker compose up -d --wait`를 다시 실행하세요. Compose가 같은 `db` 서비스를 새 이미지로 교체하므로 실행되는 실습 DB는 한 개입니다. `docker compose ps`의 `IMAGE`와 `STATUS`에서 선택한 버전과 상태를 확인할 수 있습니다. H2로 돌아갈 때는 `docker compose down`으로 서버를 종료하고 `unset LAB_DB` 후 `./gradlew test`를 실행하세요. 실습 컨테이너는 데이터를 메모리에 저장하므로 종료하거나 교체하면 데이터가 사라집니다.

2026-12-03 기준 MySQL은 최신 LTS 패치 9.7.4.1로 고정했습니다. PostgreSQL은 모든 메이저 버전에 5년 지원 정책을 적용하므로 최신 정식 버전 19.0을 선택했습니다. [MySQL 릴리스 노트](https://dev.mysql.com/doc/relnotes/mysql/9.7/en/news-9-7-4-1.html) · [PostgreSQL 지원 정책](https://www.postgresql.org/support/versioning/)

### 프로젝트에서 선택값을 쓰는 곳

| 단계 | `LAB_DB=mysql`을 선택했을 때 |
|---|---|
| 컨테이너 | `compose.yaml`이 `docker/compose.mysql.yaml`만 읽어 `db` 서비스 하나를 구성합니다. PostgreSQL도 같은 서비스 이름을 쓰고, H2 구성에는 서비스가 없습니다. |
| 애플리케이션 | `build.gradle`이 `test`와 `bootRun`에 JVM 속성 `stock.db=mysql`을 전달합니다. Spring은 `application.yaml`에서 `db/mysql.yaml`을 읽어 JDBC 연결을 구성합니다. |
| 잠금 실습 | 구매 서비스와 JPA 코드는 세 DB에서 같고 구매 트랜잭션은 모두 `READ COMMITTED`입니다. 시작 코드의 `LabDatabase`는 MySQL에서 `performance_schema.data_lock_waits`, PostgreSQL에서 `pg_stat_activity`와 `pg_blocking_pids()`, H2에서 `INFORMATION_SCHEMA.SESSIONS`를 조회해 실제 대기를 확인합니다. |

시작 코드에서 `-Pscenario`는 잠금 방식을 구현한 뒤 기대 결과를 고르는 옵션입니다. 예를 들어 `LAB_DB=mysql`을 설정하고 낙관적 잠금을 구현했다면 `./gradlew test -Pscenario=optimistic`으로 확인합니다.

이미 실행 중인 서버에 연결할 때는 기존 `-Pdb=mysql` 또는 `-Pdb=postgresql`도 사용할 수 있습니다. 기본 주소나 계정이 다르면 `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`를 지정하세요. Gradle은 DB 선택값이 없으면 JDBC URL에서 종류를 읽고, 둘 다 없으면 H2를 씁니다. `LAB_DB`, Gradle의 `db` 속성, JDBC URL에 서로 다른 종류를 지정하면 실행 전에 오류를 표시합니다. 테스트는 실행마다 전용 스키마(MySQL에서는 데이터베이스)를 만들고 종료할 때 삭제합니다. PostgreSQL 계정에는 스키마 생성 권한이 필요합니다. [MySQL 실습 계정 권한](docker/mysql/lab-grants.sql)

## 30분 실습

세 DB를 지원하는 시작점은 `starter` 태그입니다. 두 풀이 모두 이 태그에서 시작하세요. 이전에 저장소를 복제했다면 먼저 `git fetch origin +refs/tags/starter:refs/tags/starter`로 로컬 시작 태그를 갱신하세요.

```sh
git switch --detach starter
```

| 시간 | 수행 내용 | 완료 조건 |
|---|---|---|
| 6분 | `./gradlew test -Pscenario=baseline`을 실행합니다. | 두 요청이 모두 재고 1을 읽고 성공하는 순서를 찾고, 실제 차감량을 계산합니다. |
| 9분 | `git switch -c exercise/optimistic starter`로 시작해 [`Stock`](src/main/java/lab/stock/Stock.java)의 TODO에 낙관적 잠금을 적용합니다. `./gradlew test -Pscenario=optimistic`으로 확인합니다. | 한 요청이 버전 충돌로 롤백되고, 성공 1건과 최종 재고 0을 확인합니다. |
| 9분 | 첫 풀이를 실습 브랜치에 커밋한 뒤 `git switch -c exercise/pessimistic starter`를 실행합니다. [`StockRepository`](src/main/java/lab/stock/StockRepository.java)의 차감용 조회에 비관적 잠금을 적용하고 `./gradlew test -Pscenario=pessimistic`으로 확인합니다. | 한 요청이 DB에서 기다렸다가 재고 0을 읽고, 재고 부족으로 끝나는 것을 확인합니다. |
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
- `[DB]` 로그의 `session A waits for B`는 A 세션이 B 세션의 잠금을 기다린다는 뜻입니다. DB에 따라 두 요청이 같은 세션을 기다리거나 한 요청이 다른 요청 뒤에서 기다릴 수 있습니다.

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
