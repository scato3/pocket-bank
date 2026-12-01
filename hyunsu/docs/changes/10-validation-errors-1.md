# 레슨 10 · ① JSON 타입 강제 변환 끄기

- 범위: 요청 JSON의 값 타입을 바꿔 받지 않는다. 타입이 틀린 값은 형식 오류 400 `INVALID_REQUEST`
- 상태: 커밋 전
- 사용자 결정(레슨 10 시작): 검증 오류 코드는 제약의 `payload`로(②), traceId는 직접 만든 필터 + MDC(③), Sentry는 SDK 도입하고 DSN이 없으면 전송 안 함(④)
- 파일: 운영 1개(새 `StrictJsonConfig`), 테스트 1개(`AccountControllerTest`)

---

## 재현

```
POST /api/accounts                   {"ownerName": 123}      → 201, 예금주 이름 "123"
POST /api/accounts/{no}/deposits     {"amount": "1000"}      → 200, 1,000원 입금
POST /api/accounts/{no}/transfers    {"toAccountNumber": 1000000001, …} → 404(숫자를 문자열 "1000000001"로 바꿔 계좌를 찾음)
```

Jackson 기본값은 스칼라 값을 서로 바꿔 받는다. 클라이언트가 타입을 잘못 보낸 버그가 조용히 성공하고, 금액은 해석이 모호하면 받지 않는 게 맞다.

## 수정

- `MapperFeature.ALLOW_COERCION_OF_SCALARS` 끄기: 문자열 → 숫자·불리언 같은 변환을 막는다(`"1000"` → 금액).
- 문자열 필드(`LogicalType.Textual`)의 정수·실수·불리언 입력을 `Fail`로: 숫자·불리언 → 문자열은 위 설정과 따로라(Jackson은 문자열을 "스칼라 대상"에 넣지 않는다) 직접 막는다(`123` → 이름).
- 둘 다 필요하다(변이: 앞을 빼면 `"1000"` 테스트, 뒤를 빼면 이름·받는 계좌번호 테스트 4개가 실패).
- Spring Boot 4의 `JsonMapperBuilderCustomizer`로 앱의 `JsonMapper`에만 건다. 응답 직렬화는 영향이 없고(역직렬화에만 걸린다), 멱등 기록의 자체 `JsonMapper`도 따로다.
- 그대로 되는 것: JSON 숫자 `100.5`는 실수 토큰이라 변환이 아니어서 받아들이고 엔티티가 `INVALID_AMOUNT`로 거부한다. 정수 토큰 `1000`도 그대로 금액이 된다.

```java
package com.pocketbank.shared;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.type.LogicalType;

// 요청 JSON 의 값 타입을 바꿔 받지 않는다(레슨 10). 타입이 틀린 값은 형식 오류(400 INVALID_REQUEST)다
// Jackson 기본값은 문자열 "1000" 을 금액으로, 숫자 123 이나 true 를 예금주 이름 "123"·"true" 로 받아들였다(재현: AccountControllerTest)
// 클라이언트 버그(타입을 잘못 보냄)가 조용히 성공하면 원인을 찾기 어렵고, 금액은 특히 해석이 모호하면 받지 않는다
@Configuration(proxyBeanMethods = false)
class StrictJsonConfig {

    @Bean
    JsonMapperBuilderCustomizer strictScalarTypes() {
        return builder -> builder
                // 문자열 → 숫자·불리언, 숫자 → 불리언 같은 스칼라 변환을 막는다
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                // 숫자·불리언 → 문자열은 위 설정과 따로라 문자열 필드에 직접 막는다
                .withCoercionConfig(LogicalType.Textual, config -> config.setCoercion(
                                CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail));
    }
}
```

| 다른 방식 | 판단 |
|---|---|
| `application.yml`의 `spring.jackson.mapper.allow-coercion-of-scalars: false` | 앞의 절반(문자열 → 숫자)만 된다. 숫자 → 문자열은 코드가 필요해 한 곳(코드)에 모았다 |
| 필드마다 `@JsonDeserialize`·`@JsonFormat(shape = …)` | 새 요청 DTO를 만들 때 빠뜨리기 쉽다 |
| 모든 타입 기본값(`withCoercionConfigDefaults`)에 정수 → `Fail` | `{"amount": 1000}`(정수 토큰 → BigDecimal)까지 깨질 수 있다. 문자열 필드에만 건다 |

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 예금주 이름이 숫자·불리언·실수면 400(재현) / 금액이 문자열 `"1000"`(재현)·빈 문자열·불리언·배열이면 400, 입금 안 함(불리언·배열은 전에도 400이라 회귀 방지) / 받는 계좌번호가 숫자면 400, 이체 안 함(재현: 전에는 404) |

## 검증

- **재현 → 수정:** 개설 201·입금 200·이체 404 → 모두 400 `INVALID_REQUEST`
- **변이:** 설정 둘 중 하나씩 빼면 각각 다른 테스트가 실패 → 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 394개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | `{"amount": ""}`는 막히는 곳이 바뀌었다(전에는 null → `@NotNull`, 이제 변환 실패) | 테스트 추가(둘 다 `INVALID_REQUEST`) |
| SHOULD IMPROVE | 배열 `[1000]`은 전에도 400이었다 | 재현이 아니라 회귀 방지로 기록 |
| ALTERNATIVE | 위 표 | — |
| DEFER | `@WebMvcTest` 슬라이스는 이 설정 클래스를 읽지 않는다(지금 슬라이스 테스트는 타입 오류를 다루지 않음) / 나중에 외부 API 응답을 같은 `JsonMapper`로 읽으면 그쪽도 엄격해진다(외부 연동 레슨) / 시각을 숫자 타임스탬프로 보내면 거부된다(의도한 동작) | 이후 |
| KEEP | 전역 적용, 문자열 필드에만 숫자 → 문자열 차단 | — |

## 바뀐 파일

```
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? src/main/java/com/pocketbank/shared/StrictJsonConfig.java
 M ROADMAP.md
?? docs/changes/10-validation-errors.md
?? docs/changes/10-validation-errors-1.md
```

## 남은 작업

② 검증 오류 코드 통일(`payload`) + 경로의 계좌번호 형식 검증 → ③ 요청 traceId + 거부 사유 로그 → ④ Sentry
