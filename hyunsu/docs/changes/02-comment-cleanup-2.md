# 레슨 2 · 주석 정리 (테스트 코드)

- 계기: 운영 코드에 이어 테스트 코드도 새 주석 기준(코드만 봐서는 알 수 없는 것만)으로 정리
- 범위: `src/test/java`의 주석만. 코드·테스트 이름·SQL 변경 없음
- 검증
  - 정리 전 스냅샷과 비교: 주석(`//`, `/* */`)과 공백을 걷어내면 9개 파일 모두 동일
  - 주석 줄 162 → 57
  - `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 30개 통과
- 작업 방식: 정리는 서브 에이전트가 하고, 비교·검사는 직접 다시 돌려 확인했다
- 상태: 커밋 전. 테스트 코드라 diff는 싣지 않는다(CLAUDE.md 규칙 6)

---

## 파일별 정리

| 파일 | 주석 줄 | 남긴 것 | 지운 것 |
|---|---|---|---|
| `TestcontainersConfiguration` | 17 → 8 | H2를 쓰지 않는 이유(프로젝트에서 한 번만), 컨테이너 공유 이유(실제로 4개가 떴다)와 공유 제약 2가지, `TZ`·`PGTZ` 확인 사실 | `@ServiceConnection` 설명, 반환 줄 설명 |
| `ModularityTest` | 14 → 7 | `allowedDependencies` 밖 의존도 잡는다는 점, 없으면 생기는 사고, `allowEmptyShould`를 두지 않는 이유, 문서 생성 테스트는 검증이 아니라는 점 | 모듈 인식 방식 설명, 코드 재진술 |
| `HealthControllerTest` | 9 → 2 | 설정이 깨지면 여기서도 실패한다는 점, `endsWith("Z")`만으로는 `"abcZ"`도 통과하는 함정 | 어노테이션 설명, `// 200` |
| `AccountTableConstraintTest` | 21 → 5 | DB 제약으로 막는 이유, `replace = NONE`이 없으면 H2로 바뀐다는 점(한 번만), 오타 상태값은 JPA가 읽을 때 터진다는 점, `0`과 `0.00`은 `equals`로 다르다는 점(한 번만), 금액을 문자열 + `CAST`로 넘기는 이유 | `@JdbcTest` 롤백 설명, "첫 번째는 성공" 같은 재진술 |
| `AccountEntityTest` | 27 → 12 | 스키마 검증은 다른 테스트가 맡는다는 점, 마이크로초를 반올림하지 않고 자르는 이유, `strip()`→`trim()` 변이를 잡는다는 점, BMP 밖 문자의 글자 수, 공백뿐인 이름은 `NOT NULL`로 못 막는다는 점 | 반복된 `compareTo` 설명, 재진술 |
| `AccountNumberTest` | 14 → 6 | 0으로 안 채우면 정렬이 틀어진다는 점, 페르시아어 숫자 함정, `Locale`을 되돌리지 않으면 다른 테스트로 샌다는 점 | 상수·테스트 이름과 같은 말을 하던 설명 |
| `AccountRepositoryTest` | 28 → 9 | `domain` 패키지에 둔 이유, `T-` 접두사, 필드 주입 관례(한 번만), 시퀀스는 롤백돼도 안 되돌아간다는 점, `MAXVALUE`·`MAX_SEQUENCE` 이중 관리 위험, `nextval`은 쓰기라 읽기 전용 트랜잭션이 거부할 수 있다는 점, `flush`·`clear` 이유(한 번만) | 재진술, `pg_sequences` 설명 |
| `AccountServiceTest` | 32 → 8 | `readOnly`로 바꾸면 이 테스트만 실패한다는 확인 결과와 오류 메시지, `@Transactional`을 지워도 통과하는 한계와 나중 계획, 커밋한 데이터를 지우는 이유, `@Import`가 필요한 이유, 결과 필드 검증 이유, `Instant.now()` 직접 호출을 잡는다는 점 | `@TestConfiguration`·`@Bean` 개념 설명, 다른 파일과 겹치던 설명 |
| `TestPocketBankApplication` | 0 → 0 | — | — |

## 판단이 갈릴 수 있는 부분

- "`replace = NONE`이 없으면 H2로 바뀐다"는 `AccountTableConstraintTest` 한 곳에만 남겼다. 같은 어노테이션이 있는 다른 두 테스트에서는 지웠다
- `@JdbcTest`·`@DataJpaTest`가 메서드마다 롤백한다는 설명은 프레임워크 기본 동작이라 지웠다(레슨 문서 Q11에 있다)

## 바뀐 파일

```
 M src/test/java/com/pocketbank/ModularityTest.java
 M src/test/java/com/pocketbank/TestcontainersConfiguration.java
 M src/test/java/com/pocketbank/account/AccountTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/AccountEntityTest.java
 M src/test/java/com/pocketbank/account/domain/AccountNumberTest.java
 M src/test/java/com/pocketbank/account/domain/AccountRepositoryTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/health/api/HealthControllerTest.java
?? docs/changes/02-comment-cleanup-2.md
```

## 남은 작업

- ④-b `AccountApi`(계정계 정문)와 테스트
- ⑤ 채널계 HTTP API `POST /api/accounts`
