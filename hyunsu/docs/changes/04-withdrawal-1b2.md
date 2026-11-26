# 레슨 4 · ①-b2 헬스 체크 응답 감싸기

- 범위: `GET /api/health`의 성공 응답을 `ApiResponse.success()`로 감싼다. ROADMAP 결정 5번("성공·실패 모두 `ApiResponse`")에 맞춘다. 이 경로의 실패 응답(404·500)은 ①-a부터 이미 봉투였다
- 상태: 커밋 전

```json
// 이전
{ "status": "UP", "checkedAt": "2026-11-26T00:00:00Z" }
// 이후
{ "code": "SUCCESS", "message": "success", "data": { "status": "UP", "checkedAt": "2026-11-26T00:00:00Z" } }
```

---

## 1. `src/main/java/com/pocketbank/health/api/HealthController.java`

```diff
@@ -1,5 +1,6 @@
 package com.pocketbank.health.api;
 
+import com.pocketbank.shared.ApiResponse;
 import java.time.Clock;
 import java.time.Instant;
 import org.springframework.web.bind.annotation.GetMapping;
@@ -15,9 +16,9 @@ class HealthController {
     }
 
     @GetMapping("/api/health")
-    HealthResponse health() {
+    ApiResponse<HealthResponse> health() {
         // Instant 는 JSON 에 "...Z"(UTC)로 나간다. LocalDateTime 은 오프셋이 없어 시간대를 알 수 없다
-        return new HealthResponse("UP", Instant.now(clock));
+        return ApiResponse.success(new HealthResponse("UP", Instant.now(clock)));
     }
 
     record HealthResponse(String status, Instant checkedAt) {}
```

- 같은 `/api/**` 아래에서 성공만 다른 모양이면 프론트의 공통 응답 처리 코드가 이 API만 예외로 다뤄야 한다
- health 모듈에는 `package-info`(의존 허용 목록)가 없다. 그래서 `shared` 의존을 따로 허용하지 않아도 `ModularityTest`가 통과한다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `HealthControllerTest` | `$.code`가 `SUCCESS`, `$.data.status`가 `UP`, `$.data.checkedAt`이 UTC 시각인지 확인. 테스트 이름에 `ApiResponse로` 추가 |

## 검증

- 재현: 테스트를 먼저 고치자 `HealthControllerTest` 1개 실패
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 113개 통과(실패·에러 0)

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음 | — |
| should | 없음 | — |
| nit | `$.status`가 최상위에 더는 없다는 확인을 더할 수 있다 | 그대로 둠. `$.data.status`·`$.code` 확인으로 바뀐 형식이 드러나고, 계좌 API 테스트와도 같은 방식이다 |
| nit | health 모듈을 `package-info`로 선언해 의존을 `shared`로 제한할 수 있다 | 지금은 하지 않음. 다른 모듈을 부를 일이 없다 |
| 참고 | 본문을 파싱하는 프로브가 있으면 봉투 때문에 깨질 수 있다 | 지금은 actuator·k8s·LB 설정이 없어 해당 없음(에이전트 확인). HTTP 상태는 그대로 200이다 |

## 바뀐 파일

- `src/main/java/com/pocketbank/health/api/HealthController.java`
- `src/test/java/com/pocketbank/health/api/HealthControllerTest.java`
- `ROADMAP.md`, `docs/changes/04-withdrawal.md`

## 남은 작업

- 레슨 24에서 Actuator를 붙이면 인프라 프로브는 `/actuator/health`를 쓰고, `/api/health`는 앱 확인용으로 둔다. Actuator 응답에도 봉투가 적용되는지는 확인 안 함

- ①-c: `BusinessException` + `ErrorCode.ACCOUNT_NOT_FOUND`, 없는 계좌 입금은 404
- ①-d: 엔티티의 입력 거부를 업무 오류로 바꾸고, `AccountController`의 임시 `IllegalArgumentException` 처리기를 지운다
