# 레슨 10 · 반복 코드 전수조사

- 범위: `src/main` 33개 파일(약 2,600줄)과 `src/test` 41개 파일(약 7,000줄)을 서브 에이전트 두 개가 읽기 전용으로 조사했다
- 질문(사용자): 맵을 순회하는 안에서 또 맵을 순회하는 코드, 작은 공용 정의(스키마) 하나로 줄일 수 있는데 반복되는 코드가 있는가
- 결론:
  - 맵 안에서 맵을 순회하는 코드는 없다
  - 운영 코드는 대부분 의도된 반복이다
  - 반복은 테스트에 몰려 있고 약 300줄 줄일 수 있다(추정)
- 사용자 결정:
  - 운영 2건은 덜어내기 ⓒ·ⓓ에 넣는다
  - 테스트 정리는 덜어내기를 끝낸 뒤 한 묶음·한 커밋으로 한다(파일 수 제한의 예외)

## 운영 코드

| 구분 | 내용 | 처리 |
|---|---|---|
| SHOULD IMPROVE | 예금주 이름 최대 길이 50이 `AccountController`의 `@Size(max = 50)`와 `AccountEntity.OWNER_NAME_MAX_LENGTH` 두 곳에 있다. 세는 기준도 다르다(UTF-16 단위와 code point, 확인 안 함) | ⓓ 이름 검증 줄이기에서 컨트롤러의 `@Size`를 지운다 |
| SHOULD IMPROVE | `GlobalExceptionHandler`에서 `json(code.status(), ApiResponse.failure(code))`가 3번 반복되고, 인자 2개짜리 `json`은 이 세 곳에서만 쓰인다 | ⓒ에서 `failure(ErrorCode)` 하나로 묶는다 |
| ALTERNATIVE | `IdempotencyStore`가 결과 컬럼 8개를 SELECT, UPDATE, 매퍼 3곳에 나열한다. private record를 스키마로 두고 `paramSource`·`DataClassRowMapper`로 줄이는 방법이 있다 | 결과 필드가 늘 때 한다 |
| ALTERNATIVE | `new JPAQueryFactory(em)`이 2곳, 상태 변경 메서드 본문 3개가 같다, 양수·원 단위 검사가 3곳, 검증 실패에서 두 목록을 나란히 만든다 | 이득이 작다 |
| KEEP | `@ValidAccountNumber(payload=…)` 9번(기본 payload를 두면 HV000075로 500), API enum switch(계정계 enum에 값이 늘면 컴파일 오류가 나게), `AccountApi` 위임(Modulith 정문), 입금·출금 요청 record를 따로 둔 것, `once()`로 이미 공통화된 것 | — |

## 테스트 (효과 큰 순서)

1. `AccountControllerTest`(약 70줄)
   - 입금·출금 성공 응답을 확인하는 체인을 손으로 쓴 곳 → `assertTransactionResult`
   - 이체 본문 `Map.of(...)` 14번 → `transfer(from, to, amount, status, code)`
   - 그 밖: `typesOf`, `cancelUri`, 없는 계좌 입금도 `expectDeposit`으로
2. DB 제약 위반 단언 31번(5개 클래스) → `assertViolates(constraint, call)`(약 50줄). 유니크 위반 3곳은 타입 검사가 느슨해져 그대로 둔다
3. 준비 코드: `open("홍길동")` 약 100번, 입금 준비 약 67번, 동작이 다른 `openWith` 두 개 → static fixture와 `openCommitted()`(약 50줄). 검증 대상인 호출은 그대로 둔다
4. 복사된 SQL helper: `lastTransactionOf` 3곳, `statusOf` 2곳 → `TestAccounts`로(약 25줄). flush는 helper 밖에서 부른다
5. 잘못된 금액 목록이 입금·출금·이체 세 곳에 복사됨 → `@MethodSource("invalidAmounts")`(약 25줄)
6. 이미 있는 helper를 두고 다시 쓴 곳 6군데(약 35줄): `insertDepositEntry`, `saveAndReload`, `setBalance`, `balanceOf`, `assertRejected`, `REQUEST`
7. 전표 줄 펼치기 4번 → `lines(entry)` 공유, 상태 UPDATE 5번 → `setStatus`, 업무 오류 단언 5번 → `rejectedWith(...)`(SQLState 설명은 유지)

- ALTERNATIVE:
  - 오류 응답 검증 helper(`GlobalExceptionHandlerTest`)
  - `FailingController` 두 벌(합치면 두 테스트가 서로 묶인다)
  - for 루프 → `@ValueSource`
  - `failLedgerSave()`
  - `assertRejectedName`
  - `assertBalance`
  - 이름이 같은 `newKey()` 정리
- KEEP:
  - 커밋한 계좌 정리 블록(extension으로 빼면 정리 위치가 숨겨진다)
  - 성격이 다른 동시성 도구 두 개
  - 접속 경로가 다른 `INSERT INTO accounts` 8곳
  - 비용을 줄이려고 둔 for 루프
  - 계약 값을 고정하는 CSV
  - 한 번만 쓰여 합칠 만한 추상화는 없다
