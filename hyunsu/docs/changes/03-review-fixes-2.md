# 레슨 3 · 테스트 정리 헬퍼 통합

- 범위: 테스트 코드만. `AccountServiceTest`, `AccountApiTest`가 각자 가진 정리 코드를 공용 헬퍼 `CommittedAccounts`(④-b에서 만듦)로 옮겼다. 동작 변화 없음
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 80개 통과(개수 그대로). 헬퍼 주석 수정 뒤 `spotlessCheck` 통과

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountServiceTest.java` | 계좌 id로 지우던 `deleteCommitted`를 지우고 `CommittedAccounts.delete(계좌번호)` 호출. 긴 설명 주석도 지움 | 같은 로직이 세 벌이었다. 설명은 헬퍼 한 곳에 둔다 |
| `AccountApiTest.java` | `deleteCommitted`를 헬퍼 호출 + 0건 확인 두 줄로 줄임. `AccountServiceTest`를 가리키던 주석 삭제 | 같은 이유 |
| `CommittedAccounts.java` | 주석만 수정: "SQL로 지우는 이유(저장소가 domain 안)", "커넥션 반납 때 사라진다", 확인한 사실("줄 DELETE가 2행을 지웠다고 나온 뒤 다음 테스트에서 줄이 그대로 있었다")을 옮겨 온 원문대로 | 서브 에이전트 지적. 옮기면서 확인한 사실의 표현이 바뀌어 있었다 |

## 확인

- 리팩터링이라 재현할 버그는 없다. 대신 헬퍼가 트랜잭션 없이 지우도록 일부러 망가뜨리자 `AccountApiTest` 2개, `AccountServiceTest` 1개, `AccountControllerTest` 9개가 실패했다. 세 클래스가 모두 헬퍼를 거쳐 정리한다는 확인. 되돌림

## 서브 에이전트 검증

지우는 범위가 전과 같다는 점(id 대신 계좌번호 → 서브쿼리로 같은 행), 남은 import·참조가 없다는 점이 확인됐다. must-fix는 없었다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | should-fix: 헬퍼 주석의 확인 사실이 원문("2행", "다음 테스트에서")과 다르다 | 원문대로 고침 |
| 2 | nit: "커넥션 반납 때 사라진다"가 빠졌다 | 추가 |
| 3 | nit: SQL로 지우는 이유가 빠졌다 | 추가 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03-deposit.md
 M src/test/java/com/pocketbank/CommittedAccounts.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? docs/changes/03-review-fixes-2.md
```

## 남은 작업

- 레슨 3a 복식부기: 계정과목 테이블, 차대 일치 검증(Java + DB), "고객예금 계정 잔액 = 계좌 잔액 합계"
