# 08a. 거래 취소·정정과 역분개

- 진행: ①(`f13243b`), ②-a(`9236897`), ②-b(`342d24a`) 커밋. ③-a 역분개 도메인 완료(커밋 전). ③-b 내역 표시, ④ 역분개 도메인, ④ 취소 서비스, ⑤ 취소 HTTP API가 남았다
- 검증: `./gradlew check` 종료 코드 0, 테스트 313개 통과(③-a 기준)
- 테스트 코드는 이 문서에 싣지 않는다. 무엇을 확인하는지만 적는다
- 묶음별 diff는 `08a-reversal-1.md`부터 있다
- 사용자 결정: 입금·출금·이체를 당일(한국 날짜)만 전액 취소, 역분개 전표 + 원전표 상태 컬럼, append-only는 트리거와 계정 권한 분리 둘 다, 이체 취소는 그날 한도를 돌려준다, 원전표는 ID로 가리킨다, 내역은 원거래 그대로 + 취소 줄을 원거래 종류별로

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ① | V10: 원전표 `status`·`reversal_of`(UNIQUE)·전표 종류 `REVERSAL`, 원장 UPDATE·DELETE·TRUNCATE 거부 트리거(전표 POSTED → REVERSED만 허용) | 취소해도 원래 기록이 남고, 누가 SQL로 원장을 고치거나 지우려 해도 DB가 막는다 |
| ②-a | 앱 전용 계정 `pocketbank_app`(superuser 아님, 초기화 스크립트), V11 권한: 원장 SELECT·INSERT, 전표 `status`만 UPDATE, 계좌 DELETE 없음 | 트리거를 끌 수 있는 superuser가 아니어서, 앱 코드나 SQL 인젝션으로도 원장을 고치지 못한다 |
| ②-b | 앱 커넥션은 `pocketbank_app`, Flyway는 소유자. 자동 접속 정보를 끄고 `application.yml`·`DynamicPropertyRegistrar`로 접속 | 만든 계정을 실제로 써야 권한이 효과가 있고, 테스트도 운영과 같은 권한으로 돌아 권한 누락을 잡는다 |
| ③-a | `JournalEntryEntity`에 `status`·`reversalOf`(ID만, `updatable = false`), `reverse()`: 검사 → 차대를 뒤집은 REVERSAL 전표 → 원전표 REVERSED | 상태만 바뀌거나 역분개만 생기는 반쪽 취소를 한 메서드로 막는다 |

---

## 2. 파일별 변경

### 2-1. 역분개 스키마와 append-only 트리거 (①)

- **실제 거래 예시:** 10:00에 1,000원 입금(전표 #10, 차변 현금 / 대변 고객예금). 11:00에 잘못 입금된 걸 취소하면 전표 #10은 그대로 두고 상태만 REVERSED로 바꾸고, 역분개 전표 #11(차변 고객예금 / 대변 현금, `reversal_of = 10`)을 새로 쓴다. 원장에는 입금과 취소가 둘 다 남는다.
- **왜 고치지 않고 새로 쓰나:** 원장은 "무슨 일이 있었나"의 기록이다. #10을 지우거나 금액을 0으로 고치면 "입금이 있었고 취소됐다"는 사실이 사라진다. 감사·분쟁·대사에서 근거가 없어진다.
- **append-only 트리거:** 줄은 UPDATE·DELETE·TRUNCATE를 모두 거부한다. 전표는 status를 POSTED → REVERSED로만 바꿀 수 있고 나머지 컬럼은 그대로여야 한다(`to_jsonb(NEW) - 'status' = to_jsonb(OLD) - 'status'`, 컬럼이 늘어도 자동으로 막힌다).
- **UNIQUE(reversal_of):** 같은 거래를 두 번 취소하면 두 번째 역분개는 DB가 거부한다.
- **트리거의 한계:** superuser는 `session_replication_role = replica`로 트리거를 끌 수 있다. 테스트 정리가 바로 이 방법으로 커밋된 원장을 지운다. 그래서 운영 앱 계정은 superuser가 아니어야 하고 권한도 좁혀야 한다(②).
- **함정(재현):** 트리거 함수에서 테이블 이름 확인과 `OLD.status` 확인을 한 조건에 쓰자 줄 테이블에서 엉뚱한 오류(`BadSqlGrammarException`)로 실패했다. 테이블마다 다른 컬럼을 보는 조건은 IF를 나눈다.

### 2-2. 앱 전용 DB 계정과 권한 (②-a, 사용자 결정)

- **왜 트리거만으로 부족한가:** 트리거는 superuser가 `SET session_replication_role = replica`로 끌 수 있다(테스트 정리가 실제로 그렇게 지운다). 앱이 superuser로 붙으면 앱 코드의 버그나 SQL 인젝션도 같은 일을 할 수 있다.
- **계정 두 개:** 테이블을 만드는 소유자 계정(Flyway)과 앱 계정을 나눈다. 앱 계정은 superuser가 아니고, 원장은 SELECT·INSERT만, 전표는 `status`만 UPDATE한다. 원장을 고치려 하면 트리거보다 먼저 권한(42501)에서 막힌다.
- **계정과 권한을 만드는 곳을 나눈 이유:** 계정(비밀번호 포함)은 DB 초기화 스크립트가, 권한은 Flyway 마이그레이션이 만든다. 비밀번호가 마이그레이션 기록에 남지 않고, 권한은 테이블과 같은 이력에 남는다.
- **최소 권한은 컬럼 단위까지:** 계좌 UPDATE도 Hibernate가 실제로 쓰는 `owner_name`·`balance`·`status`만 준다. 잠금 조회(`FOR NO KEY UPDATE`)도 이 권한으로 된다.

### 2-3. 앱 접속을 앱 계정으로 (②-b, 사용자 결정)

- **실제 흐름:** `bootRun` → compose가 DB를 띄우고 healthcheck가 통과할 때까지 기다린다 → Flyway가 소유자 계정으로 마이그레이션 → 앱 커넥션 풀 10개가 모두 `pocketbank_app`으로 붙는다(`pg_stat_activity`로 확인).
- **안 하면:** ②-a에서 계정과 권한을 만들어도 앱이 여전히 소유자·superuser로 붙어 아무 효과가 없다. 테스트도 superuser로 돌아, 마이그레이션에서 새 테이블 권한을 빠뜨려도 테스트는 통과하고 운영에서만 "permission denied"가 난다.
- **왜 자동 접속 정보를 껐나:** docker compose·`@ServiceConnection`은 계정을 하나만 주고, `spring.datasource.hikari.username`을 적어도 Boot가 그 계정으로 다시 덮어쓴다(spring-boot-jdbc 4.1.2 소스 확인). 설정값으로 적으면 운영과 같은 키(`spring.datasource.*`, `spring.flyway.user`)라 운영에서는 환경변수만 바꾸면 된다.
- **Flyway 계정:** `spring.flyway.user`만 있고 `url`이 없으면 Flyway는 앱 DataSource 주소에 그 계정으로 따로 접속한다.
- **테스트 계정:** 앱 경로 테스트는 앱 계정으로 돈다. 트리거·제약을 보는 `JournalTableConstraintTest`와 커밋 데이터 정리(`TestAccounts`)만 소유자로 접속한다. 앱 계정으로는 권한에서 먼저 막혀 트리거까지 가지 않기 때문이다.
- **함정:** compose에 ignore 라벨을 달면 Boot가 DB 준비를 기다리지 않는다. compose `healthcheck`로 대신 기다리는데, `pg_isready`를 `-h` 없이 쓰면 초기화 스크립트가 도는 중에도 준비됐다고 나온다.
- **함정:** Spring 자리표시자 `${X:기본값}`은 키가 없을 때만 기본값을 쓴다. 빈 값(`X=`)이면 빈 문자열이 들어간다. compose의 `${X:-기본값}`은 빈 값에도 기본값을 써 둘이 갈린다.

### 2-4. 역분개 도메인 (③-a)

- **실제 거래 예시:** 10:00 입금 1,000원(전표 #10: 차변 현금 / 대변 고객예금). 11:00 취소하면 `#10.reverse(11:00)`이 #11(차변 고객예금 / 대변 현금, `reversal_of = 10`)을 돌려주고 #10은 REVERSED가 된다. 서비스가 #11을 저장하면 flush 때 `UPDATE journal_entries SET status = 'REVERSED'`와 #11 INSERT가 함께 나간다.
- **안 하면:** 상태 변경과 역분개를 따로 부르면 하나를 빠뜨린 반쪽 취소가 생긴다. 상태만 바뀌면 잔액·원장이 안 맞고, 역분개만 생기면 같은 거래를 또 취소할 수 있다(UNIQUE가 막지만 500이 된다).
- **검증 뒤에 상태 변경:** 역분개 전표 생성(차대·금액 검사)이 통과한 다음에 원전표 상태를 바꾼다. 중간에 실패해도 원전표는 POSTED 그대로다.
- **함정(재현):** `reversal_of`에 `updatable = false`가 없으면 Hibernate가 취소 UPDATE에 이 컬럼도 넣는다. 앱 계정은 `status`만 UPDATE할 수 있어 권한 오류가 난다. 컬럼마다 "만든 뒤 바뀌는가"를 `updatable`로 적어 두는 이유다.
- **역할 나누기:** 엔티티는 전표만 보고 판단할 수 있는 규칙(이미 취소됨, 역분개는 다시 취소 못 함)만 본다. 당일 여부(한국 날짜·시계), 잔액(계좌), 잠금은 ④ 서비스가 한다.

---

## 3. 재현 → 수정 기록

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 원장 줄 UPDATE·DELETE·TRUNCATE가 모두 성공 | V10 append-only 트리거 | 거부 |
| 같은 거래를 두 번 역분개할 수 있음(컬럼 없음) | `reversal_of` UNIQUE | 두 번째 거부 |
| 앱 계정 로그인 실패(계정 없음) → 로그인돼도 모든 작업 거부(권한 없음) | 초기화 스크립트 + V11 | 허용·거부가 정확히 나뉨 |
| 앱 커넥션의 `current_user`가 `test`(소유자·superuser) | 자동 접속 정보를 끄고 앱 계정으로 접속, Flyway만 소유자 | `pocketbank_app` |
| `reversal_of`가 갱신 가능하면 취소 UPDATE가 앱 계정 권한에서 실패(변이로 확인) | `updatable = false` | `SET status`만 나감 |

---

## 4. 면접 예상 질문

**Q1. 금융 원장을 append-only로 두는 이유는?**
원장은 돈이 언제 어떻게 움직였는지의 증거라서, 수정·삭제를 허용하면 잘못된 거래를 "없던 일"로 만들 수 있고 감사나 분쟁 때 근거가 사라집니다. 그래서 취소도 원래 전표를 고치지 않고 차대를 뒤집은 역분개 전표를 새로 씁니다. 이 규칙을 코드로만 지키면 배치나 수동 SQL이 어길 수 있어 DB 트리거로 UPDATE·DELETE·TRUNCATE를 막았고, 트리거는 superuser가 끌 수 있으므로 운영 계정 권한도 SELECT·INSERT로 좁힙니다.

**Q2. 같은 거래를 두 번 취소하는 걸 어떻게 막나요?**
역분개 전표의 `reversal_of`(원전표 id)에 UNIQUE 제약을 둡니다. 동시에 취소 요청 두 개가 와도 두 번째 역분개 INSERT는 DB가 거부합니다. 애플리케이션에서도 원전표를 잠그고 상태를 확인하지만, 마지막 방어선은 DB 제약입니다.

**Q3. DB 계정을 마이그레이션 계정과 앱 계정으로 나누는 이유는?**
테이블 소유자나 superuser로 앱이 붙으면, 앱의 버그나 SQL 인젝션이 테이블 구조를 바꾸거나 원장을 고치고, 트리거까지 끌 수 있습니다. 그래서 스키마를 바꾸는 계정(Flyway)과 앱이 쓰는 계정을 나누고, 앱 계정에는 업무에 필요한 최소 권한만 줍니다. 이 프로젝트에서는 원장 테이블에 SELECT·INSERT만, 전표는 취소 표시(status) 컬럼만 UPDATE할 수 있게 했습니다. 이렇게 하면 append-only 규칙을 트리거와 권한 두 겹으로 지킵니다.

**Q4. Flyway와 앱이 다른 DB 계정을 쓰게 하려면 Spring Boot에서 어떻게 하나요?**
`spring.datasource.*`에는 앱 계정을, `spring.flyway.user`·`password`에는 스키마 소유자 계정을 줍니다. Flyway는 url이 없으면 앱 DataSource 주소에 소유자 계정으로 따로 접속해 마이그레이션하고, 앱 커넥션 풀은 권한이 좁은 계정으로만 붙습니다. 주의할 점은 docker compose나 Testcontainers의 자동 접속 정보가 계정을 하나만 준다는 것입니다. 이 정보가 있으면 hikari 설정으로 계정을 바꿔도 Boot가 다시 덮어써서, 저는 자동 접속 정보를 끄고 설정값으로 접속하게 했습니다. 테스트도 앱 계정으로 돌려야 새 테이블 권한을 빠뜨린 실수를 테스트에서 잡을 수 있습니다.

**Q5. JPA 엔티티에서 `updatable = false`는 왜 쓰나요?**
Hibernate는 기본으로 갱신 가능한 컬럼을 전부 UPDATE 문에 넣습니다. 만든 뒤 바뀌지 않아야 하는 컬럼(원장의 금액, 원전표 번호 등)을 `updatable = false`로 표시하면 UPDATE에서 빠져 실수로 바뀌지 않고, "이 컬럼은 불변"이라는 의도가 코드에 남습니다. 이 프로젝트는 앱 DB 계정에 전표의 `status` 컬럼 UPDATE 권한만 주어서, 원전표 번호 컬럼에 이 표시를 빠뜨렸더니 취소할 때 권한 오류가 나는 것을 테스트로 확인했습니다. `@DynamicUpdate`로 바뀐 컬럼만 보내는 방법도 있지만 불변이라는 의도는 드러나지 않습니다.
