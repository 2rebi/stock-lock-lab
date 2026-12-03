# 동시 재고 차감과 DB 잠금 실습

재고가 1개 남은 상품을 두 사람이 동시에 하나씩 주문합니다. 몇 건이 성공할까요? 재고가 부족하면 서버는 `SOLD_OUT`을 반환합니다. 구매는 트랜잭션이 커밋돼야 성공으로 셉니다. 세 시나리오를 실행해 **초기 재고 − 성공 건수 = 최종 재고**가 성립하는지 확인하세요.

이 브랜치에는 낙관적 잠금 풀이가 들어 있습니다. 아래에서 DB를 고른 뒤 `./gradlew test`로 풀이를 확인하세요. 직접 구현할 때는 ‘30분 실습’ 순서를 따라가세요.

## main에서 실습 시작하기

Java 21과 저장소 접근 권한을 준비하세요. 다음 세 줄을 실행하면 기본 브랜치 `main`에서 H2로 잠금 적용 전의 두 구매를 재현합니다.

```sh
git clone https://github.com/2rebi/stock-lock-lab.git
cd stock-lock-lab
./gradlew test -Pscenario=baseline
```

Windows PowerShell에서는 마지막 줄을 `.\gradlew.bat test -Pscenario=baseline`으로 실행하세요. 출력에서 두 고객의 HTTP 응답과 마지막 `[BASELINE]` 줄을 찾아 첫 실습에 사용하세요.

## 실습할 DB 고르기

이 실습은 Java 21과 Spring Boot 4.0.10을 사용합니다. 기본 DB인 H2로 시작하려면 프로젝트 디렉터리에서 `./gradlew test`를 실행하세요. MySQL이나 PostgreSQL을 쓰려면 Docker Compose 2.20.3 이상을 준비하고 같은 터미널에서 `LAB_DB`를 설정하세요.

| DB | 터미널에서 선택 | 연결 위치 |
|---|---|---|
| H2 2.4.240 (기본값) | 설정 생략 | JVM 메모리 |
| MySQL 9.7.4.1 LTS | `export LAB_DB=mysql` | `127.0.0.1:53306/stock_lab` |
| PostgreSQL 19.0 | `export LAB_DB=postgresql` | `127.0.0.1:55432/stock_lab` |

이전 버전에서 이 프로젝트의 `postgres` 또는 `mysql` 컨테이너를 사용했다면 첫 전환 전에 임시 데이터를 지워도 되는지 확인하세요. `docker compose down --remove-orphans`를 한 번 실행하면 예전 컨테이너까지 정리됩니다.

예를 들어 MySQL로 실습하려면 아래 세 줄을 실행하세요. PostgreSQL은 첫 줄의 값만 `postgresql`로 바꿉니다. PowerShell에서는 첫 줄을 `$env:LAB_DB = "mysql"`처럼 입력합니다.

```sh
export LAB_DB=mysql
docker compose up -d --wait
./gradlew test
```

MySQL과 PostgreSQL 사이에서 전환할 때는 같은 디렉터리에서 `LAB_DB` 값을 바꾸고 `docker compose up -d --wait`를 다시 실행하세요. 두 DB 모두 서비스 이름이 `db`여서 Compose가 기존 컨테이너를 교체합니다. `docker compose ps`의 `IMAGE`와 `STATUS`를 보면 실행 중인 DB 버전과 상태를 확인할 수 있습니다.

H2로 돌아갈 때는 `docker compose down`으로 컨테이너를 종료하세요. 이어서 `unset LAB_DB`로 설정을 지우고 `./gradlew test`를 실행하면 됩니다. 실습 컨테이너는 데이터를 메모리에 저장하므로 종료하거나 교체하면 데이터가 사라집니다.

2026-12-03 기준 MySQL은 최신 LTS 패치 9.7.4.1로 고정했습니다. PostgreSQL은 모든 메이저 버전에 5년 지원 정책을 적용하므로 최신 정식 버전 19.0을 선택했습니다. [MySQL 릴리스 노트](https://dev.mysql.com/doc/relnotes/mysql/9.7/en/news-9-7-4-1.html) · [PostgreSQL 지원 정책](https://www.postgresql.org/support/versioning/)

### 프로젝트는 선택한 DB에 어떻게 연결하나요?

| 단계 | `LAB_DB=mysql`을 선택했을 때 |
|---|---|
| 컨테이너 | `compose.yaml`이 `docker/compose.mysql.yaml`만 읽어 `db` 서비스 하나를 구성합니다. PostgreSQL도 같은 서비스 이름을 쓰고, H2 구성에는 서비스가 없습니다. |
| 애플리케이션 | `build.gradle`이 `test`와 `bootRun`에 JVM 속성 `stock.db=mysql`을 전달합니다. Spring은 `application.yaml`에서 `db/mysql.yaml`을 읽어 JDBC 연결을 구성합니다. |
| 잠금 실습 | 구매 서비스와 JPA 코드는 세 DB에서 같고 구매 트랜잭션의 격리 수준도 모두 `READ COMMITTED`입니다. 시작 코드의 `LabDatabase`는 MySQL에서 `performance_schema.data_lock_waits`, PostgreSQL에서 `pg_stat_activity`와 `pg_blocking_pids()`, H2에서 `INFORMATION_SCHEMA.SESSIONS`를 조회해 어느 세션이 잠금을 기다리는지 확인합니다. |

잠금 방식은 코드에서 직접 구현합니다. 시작 코드의 `-Pscenario`는 테스트가 어떤 결과를 기대할지 정하는 옵션입니다. 예를 들어 `LAB_DB=mysql`을 설정하고 낙관적 잠금을 구현했다면 `./gradlew test -Pscenario=optimistic`으로 확인합니다.

### 이미 실행 중인 DB에 연결하기

기존 MySQL 서버를 쓰려면 `./gradlew test -Pdb=mysql`을 실행하세요. PostgreSQL은 `-Pdb=postgresql`을 씁니다. 서버 주소나 계정이 실습 기본값과 다르면 같은 터미널에서 필요한 환경 변수만 설정하세요.

| 환경 변수 | Spring Boot 설정 | 어디에 쓰나요? |
|---|---|---|
| `SPRING_DATASOURCE_URL` | `spring.datasource.url` | Spring Boot가 접속할 JDBC 주소입니다. Gradle도 주소의 `jdbc:mysql:` 같은 접두사를 읽어 DB 종류를 확인합니다. |
| `SPRING_DATASOURCE_USERNAME` | `spring.datasource.username` | 커넥션 풀이 DB에 로그인할 때 쓸 사용자 이름입니다. |
| `SPRING_DATASOURCE_PASSWORD` | `spring.datasource.password` | 해당 DB 사용자의 비밀번호입니다. |

Spring Boot가 환경 변수 이름을 위 설정에 자동으로 연결하므로 앱 코드에서 `System.getenv()`를 호출할 필요가 없습니다. 예를 들어 `export SPRING_DATASOURCE_USERNAME=lab_user`만 실행하면 사용자 이름은 `lab_user`로 바뀌고, 비밀번호는 선택한 DB의 YAML 기본값을 씁니다. 기존 계정의 비밀번호도 다르면 `SPRING_DATASOURCE_PASSWORD`에 그 값을 지정하세요. [MySQL 기본 설정](src/main/resources/db/mysql.yaml) · [Spring Boot 환경 변수 매핑](https://docs.spring.io/spring-boot/4.0/reference/features/external-config.html#features.external-config.typesafe-configuration-properties.relaxed-binding.environment-variables)

Gradle은 DB 종류를 고를 때 `-Pdb`, `LAB_DB`, JDBC URL 순서로 확인하고 셋 다 없으면 H2를 씁니다. 여러 곳에 지정한 DB 종류가 다르면 실행 전에 오류를 냅니다. [Gradle의 DB 선택 코드](build.gradle)

테스트는 실행할 때마다 전용 스키마(MySQL에서는 데이터베이스)를 만들고 끝나면 삭제합니다. PostgreSQL 계정에는 스키마 생성 권한이 필요합니다. [MySQL 실습 계정 권한](docker/mysql/lab-grants.sql)

## 30분 실습

첫 단계에는 클론 직후 `main`에서 얻은 기본 로그를 사용하세요. 이어서 두 풀이 브랜치를 각각 `main`에서 만드세요. 첫 번째 풀이의 변경은 해당 브랜치에 커밋한 뒤 두 번째 풀이를 시작합니다.

| 시간 | 할 일 | 확인할 점 |
|---|---|---|
| 6분 | `main`에서 실행한 `baseline` 로그를 읽습니다. | 두 요청 모두 재고 1을 읽고 성공합니다. 실제 재고는 몇 개 줄었나요? |
| 9분 | `git switch -c exercise/optimistic main`로 시작해 [`Stock`](src/main/java/lab/stock/Stock.java)의 TODO에 낙관적 잠금을 적용합니다. `./gradlew test -Pscenario=optimistic`으로 확인합니다. | 한 요청이 버전 충돌로 롤백됩니다. 성공은 1건이고 최종 재고는 0인가요? |
| 9분 | 첫 풀이를 실습 브랜치에 커밋한 뒤 `git switch -c exercise/pessimistic main`를 실행합니다. [`StockRepository`](src/main/java/lab/stock/StockRepository.java)의 차감용 조회에 비관적 잠금을 적용하고 `./gradlew test -Pscenario=pessimistic`으로 확인합니다. | 잠금을 기다린 요청이 재고 0을 읽는 시점을 찾으세요. 이 요청은 왜 품절로 끝날까요? |
| 6분 | 세 실행 결과를 기록합니다. | 성공·실패 건수와 실패 이유를 비교하세요. 초기 재고에서 성공 건수를 빼면 최종 재고와 일치하나요? |

`main`에서 만든 실습 브랜치에서는 `StockConcurrencyTest`가 두 요청의 실행 순서를 맞춥니다. 로그의 `expected_stock`은 초기 재고에서 **보고된 성공 건수**를 뺀 값입니다. 잠금 적용 전에는 재고가 하나인데 두 요청이 모두 성공해야 테스트가 통과합니다. 이때 `consistent`가 `false`인 이유는 재고가 하나만 줄었기 때문입니다.

| 시나리오 | 성공 | 실패 | 최종 재고 | `expected_stock` | `consistent` | 로그에서 찾을 증거 |
|---|---:|---:|---:|---:|---|---|
| `baseline` | 2 | 0 | 0 | -1 | `false` | 두 요청이 재고 1을 읽고 커밋 |
| `optimistic` | 1 | 1 | 0 | 0 | `true` | 한 요청이 버전 충돌로 롤백 |
| `pessimistic` | 1 | 1 | 0 | 0 | `true` | 한 요청이 DB 잠금을 기다린 뒤 품절 처리 (`SOLD_OUT`) |

`main`의 HTTP 실습 테스트는 별도 DB 연결로 재고 행을 미리 잠가 둡니다. 그런 다음 `CyclicBarrier`로 두 `POST /stocks/{stockId}/purchases` 요청을 함께 시작합니다. 기본·낙관적 시나리오에서는 두 요청의 `UPDATE`가, 비관적 시나리오에서는 잠금을 요청하는 `SELECT`가 대기합니다. 두 요청이 모두 기다리는 것을 확인한 뒤 테스트용 잠금을 풀고 HTTP 응답과 최종 재고를 비교합니다.

HTTP 로그의 A와 B는 클라이언트에서 붙인 요청 이름입니다. DB 세션 간 대기 순서는 `[DB]` 로그에 나옵니다.

## 시작 코드로 실습하다가 결과가 예상과 다를 때

- 실행한 `-Pscenario`가 현재 구현과 일치하는지 확인합니다. PostgreSQL과 MySQL은 `docker compose ps`에서 선택한 서비스가 `healthy`인지 확인하세요. 결과를 다시 출력하려면 테스트 명령에 `--rerun-tasks`를 추가하세요.
- 기본·낙관적 시나리오에서는 같은 상품을 조회하는 두 트랜잭션 모두 첫 커밋 전에 재고 1을 읽어야 합니다. 비관적 시나리오에서는 차감 서비스가 쓰기 잠금으로 재고를 먼저 조회해야 합니다.
- JPA가 실행한 SQL을 보고 싶다면 `SPRING_JPA_SHOW_SQL=true ./gradlew test --rerun-tasks -Pscenario=optimistic`을 실행합니다. 비관적 잠금의 조회 SQL을 확인하려면 시나리오를 `pessimistic`으로 바꿉니다.
- `[DB]` 로그의 `session A waits for B`는 A 세션이 B 세션의 잠금을 기다린다는 뜻입니다. DB에 따라 두 요청이 같은 세션을 기다리거나 한 요청이 다른 요청의 잠금을 기다릴 수 있습니다.

## 낙관적 잠금 풀이를 HTTP로 확인하기

두 풀이 브랜치(`solution/optimistic`, `solution/pessimistic`) 모두 `./gradlew test`로 실행합니다. 재고가 1개일 때 두 구매 요청 가운데 한 건만 성공해야 합니다.

`POST /stocks/{stockId}/purchases`는 해당 상품의 재고를 1개 차감합니다. 응답 본문의 `code`를 보면 각 요청이 어떻게 끝났는지 알 수 있습니다.

| HTTP 상태 | 코드 | 의미 |
|---:|---|---|
| 200 | `SUCCESS` | 구매 트랜잭션이 재고를 차감하고 커밋했습니다. |
| 409 | `STOCK_CONFLICT` | 먼저 커밋한 요청과 버전이 충돌해 롤백됐습니다. |
| 409 | `SOLD_OUT` | 조회한 재고가 0입니다. |
| 404 | `STOCK_NOT_FOUND` | 해당 상품의 재고 행이 없습니다. |

```sh
./gradlew test --tests '*allowsOnlyOnePurchaseOverHttp' --rerun-tasks
```

`@SpringBootTest(RANDOM_PORT)`로 내장 서버를 띄웁니다. 두 스레드는 `CyclicBarrier`에서 만난 뒤 REST Assured로 구매 요청을 하나씩 보냅니다. 한 요청은 `200 SUCCESS`로 끝나야 합니다. 다른 요청은 같은 버전을 읽었다면 `409 STOCK_CONFLICT`, 첫 구매가 커밋된 뒤 재고 0을 읽었다면 `409 SOLD_OUT`입니다.

테스트는 A와 B의 순서에 관계없이 두 응답의 HTTP 상태와 본문 `code`를 짝지어 검사합니다. 두 요청이 끝나면 DB에서 상품을 다시 조회해 최종 재고가 0인지 확인합니다. 실행 로그의 `[HTTP]` 줄에서 두 응답과 `final_stock`을 함께 볼 수 있습니다. [테스트](src/test/java/lab/stock/StockConcurrencyTest.java)

Compose를 사용했다면 실습을 마친 뒤 `docker compose down`으로 DB를 종료합니다.
