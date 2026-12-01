# 레슨 10 · Sentry 과잉 방어 검토

- 기준 커밋: `c05dfb7` (레슨 10 ④-d까지)
- 범위: Sentry 관련 운영 코드·설정·테스트·빌드. 이 문서는 분석만 담고 코드는 바꾸지 않았다
- 결론: 테스트에서 실제로 실렸던 누출은 네 가지다. 그 네 가지를 막는 코드는 40줄 안팎이면 되는데, 지금은 운영 코드 약 260줄, 테스트 약 580줄, 전용 Gradle 작업 하나가 붙어 있다. 나머지는 지금 코드에 호출하는 곳이 없는 가정을 막는다

## 지금 크기

| 파일 | 줄 수 | 역할 |
|---|---|---|
| `shared/SentryEventScrubber.java` | 161 | 전송 직전 정제(`beforeSend` 등 콜백 4개) |
| `shared/ErrorReporter.java` | 73 | Sentry로 보내는 창구, 출처 태그 |
| `shared/SentryConfig.java` | 24 | SDK 추적 필터 끄기 |
| `application.yml` `sentry:` | 12 | 설정 6개 |
| `SentryReportingTest` | 307 | 실제 컨텍스트 + 가짜 전송기 |
| `SentryEventScrubberTest` | 175 | 정제 단위 테스트 8개 |
| `SentryDisabledTest` | 51 | 빈 DSN이면 꺼지는지 |
| `ErrorReporterTest` | 약 45 | 태그, 실패 삼키기 |
| `build.gradle.kts` | 약 25 | `sentryTest` 작업(클래스마다 새 JVM), JaCoCo 병합 |

## 남길 것 — 실제로 재현된 누출

근거는 `10-validation-errors-7.md`의 "재현 → 수정" 2, 3번이다. `send-default-pii: false`만으로는 아래가 그대로 실렸다.

| 누출 | 막는 코드 | 위치 |
|---|---|---|
| URL 경로의 계좌번호, 쿼리 문자열, 임의 헤더 값 | 요청을 메서드 + 경로 패턴으로 새로 만든다 | `SentryEventScrubber.java:150` |
| 예외 메시지(SQL 오류의 `Key (account_number)=(...)`) | `exception.setValue(null)` | `SentryEventScrubber.java:120` |
| 실제 URI로 지어지는 트랜잭션 이름 | `setTransaction(메서드 + 패턴)` | `SentryEventScrubber.java:153` |
| Breadcrumb에 쌓이는 요청 URI | `max-breadcrumbs: 0` | `application.yml:56` |

같이 남길 것:

- 5xx만 보내기(`GlobalExceptionHandler.unexpected`에서만 호출)
- `traceId` 태그(응답 `X-Trace-Id`·로그와 같은 값)
- `dsn: ${SENTRY_DSN:}`(비면 꺼짐)
- 테스트 작업의 `environment("SENTRY_DSN", "")`. 개발자가 `.env`에 DSN을 채우면 테스트의 500이 실제 Sentry로 간다. 가정이 아니라 설정 우선순위상 실제로 일어난다

## 과한 것 — 제거 후보

판단 기준은 하나다. **지금 코드에 그 값을 채우거나 그 경로를 부르는 곳이 있는가.** 없으면 막을 대상이 없다.

### 운영 코드

| # | 코드 | 위치 | 과한 이유 |
|---|---|---|---|
| 1 | `report_source` 태그, `Source` enum, `isKnownSource`, 출처 없는 이벤트 폐기 | `ErrorReporter.java:18`, `:32`, `SentryEventScrubber.java:46` | 보내는 곳이 한 곳이다. 다른 경로로 들어온 이벤트도 어차피 같은 정제를 거치므로 버릴 이유가 없다 |
| 2 | `enable-uncaught-exception-handler: false` | `application.yml:59` | 1번 때문에 생긴 설정이다. 죽은 스레드의 예외는 정제된 채로 받는 편이 운영에 유용하다 |
| 3 | 태그·문맥 허용 목록 | `SentryEventScrubber.java:39`, `:41`, `:83`, `:86` | scope에 태그·문맥을 넣는 코드가 없다. 테스트용 컨트롤러가 일부러 넣어 보는 것이 유일한 사례다 |
| 4 | trace 문맥을 ID만으로 다시 만들기 | `SentryEventScrubber.java:94` | 추적이 꺼져 있어 span의 description·data가 생기지 않는다 |
| 5 | message·extras·fingerprints·logger·modules·threads·debugMeta·user 지우기 | `SentryEventScrubber.java:102`~`:110` | 채우는 코드가 없다. modules는 의존성 목록이라 개인정보가 아니다. user는 인증(레슨 22)이 없어 비어 있다 |
| 6 | `send-modules: false` | `application.yml:61` | 5번과 이중이고, 의존성 버전은 고객 정보가 아니다 |
| 7 | mechanism의 description·helpLink·data·meta, 프레임의 vars·contextLine 지우기 | `SentryEventScrubber.java:123`, `:130` | 주석에 "지금 Java SDK가 채우지 않는다(확인: 호출하는 곳 없음)"고 직접 적었다 |
| 8 | 첨부 지우기 | `SentryEventScrubber.java:53` | 첨부를 붙이는 코드가 없다 |
| 9 | 로그·메트릭 콜백 | `SentryEventScrubber.java:72`, `:77` | `Sentry.logger()`·`Sentry.metrics()`를 부르는 코드가 없다 |
| 10 | 트랜잭션 차단 콜백 | `SentryEventScrubber.java:65` | 추적은 `traces-sample-rate`를 줘야 켜진다. 누군가 환경변수로 켜는 경우를 막는 것이다 |
| 11 | Breadcrumb 이중 차단 | `SentryEventScrubber.java:109` | yml의 `max-breadcrumbs: 0`이 이미 막는다. 10번과 같은 가정이다 |
| 12 | 정제 실패 시 폐기 try/catch | `SentryEventScrubber.java:50`, `:55` | 주석에 "예외를 던져도 SDK가 버린다(확인: `SentryClient.executeBeforeSend`)"고 적고도 한 번 더 감쌌다 |
| 13 | `ErrorReporter.capture`의 try/catch | `ErrorReporter.java:60`, `:65` | 주석에 "SDK는 예외를 삼킨다(확인: `Scopes.captureExceptionInternal`)"고 적고도 한 번 더 감쌌다 |
| 14 | `SentryConfig` 전체(SDK 추적 필터 끄기) | `SentryConfig.java:18` | 클라이언트가 보낸 `sentry-trace`·`baggage` 값이 봉투 헤더에 실리는 것을 막는다. 그 값은 보낸 사람 자신의 것이라 고객 정보 유출이 아니다. 대가로 모든 이벤트의 Sentry trace_id가 프로세스 동안 같아졌다(④-d 문서의 두 번째 검증에서 확인) |

### 테스트·빌드

| # | 코드 | 과한 이유 |
|---|---|---|
| 15 | `SentryDisabledTest` | "빈 DSN이면 꺼진다"는 SDK의 동작이다. 소스로 확인했고 우리 코드가 하는 일이 없다 |
| 16 | `sentryTest` 작업, `forkEvery = 1`, `@Tag("sentry")`, JaCoCo `executionData` 병합 (`build.gradle.kts:87`~`:123`) | 15번을 순서와 상관없이 통과시키려고 빌드 구조를 바꿨다. 15번이 없으면 필요 없다. ④-a 시점에는 `SentryReportingTest`가 기본 `test` 작업 한 JVM에서 통과했다(전역 SDK가 켜진 채 남아도 가짜 DSN과 메모리 전송기라 네트워크로 나가지 않는다) |
| 17 | `SentryEventScrubberTest` 8개 중 7개 | 3~12번을 검증한다. 남는 동작(메시지·요청 정제)은 `SentryReportingTest`가 실제 이벤트 JSON으로 확인한다 |
| 18 | `SentryReportingTest`의 추적·Breadcrumb 켜기, baggage 헤더 테스트, scope 주입, "SDK가 스스로 모은 이벤트" 테스트, 전송 실패 테스트 | 1, 3, 10, 11, 13, 14번을 검증한다 |
| 19 | `ErrorReporterTest`의 "보고가 실패해도 예외를 던지지 않는다" | 13번을 검증한다 |

## 왜 여기까지 갔나

④-a는 재현된 네 가지만 막았고 scrubber가 56줄이었다. ④-d에서 "커밋 전 검토 12개 항목"을 반영하면서 판단 기준이 "실제로 실렸는가"에서 "이 필드에 값이 들어갈 수 있는가"로 바뀌었다. SDK 이벤트 모델의 필드를 하나씩 따라가며 막았고, 그 테스트를 쓰다 보니 전역 상태 격리(JVM 분리)까지 필요해졌다. 각 단계는 근거가 있었지만 합치면 막는 대상보다 방어 코드가 훨씬 크다.

비용도 생겼다.

- 예외 메시지 외에도 스레드·모듈·문맥이 모두 지워져 Sentry 이벤트만으로는 원인을 좁히기 어렵다
- 모든 이벤트의 Sentry trace_id가 같다(14번)
- `./gradlew check`가 테스트 클래스마다 JVM과 Spring 컨텍스트를 새로 띄운다
- 레슨 11(대사 이상 보고)에서 message를 쓰려면 지우기 정책을 다시 열어야 한다(④-d 문서 DEFER)

## 제거하면 남는 모양

```java
@Component
class SentryEventScrubber implements SentryOptions.BeforeSendCallback {

    @Override
    public SentryEvent execute(SentryEvent event, Hint hint) {
        if (event.getExceptions() != null) {
            event.getExceptions().forEach(exception -> exception.setValue(null));
        }
        HttpServletRequest current = currentRequest();
        if (current == null) {
            event.setRequest(null);
            event.setTransaction(null);
            return event;
        }
        String pattern = (String) current.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        Request request = new Request();
        request.setMethod(current.getMethod());
        request.setUrl(pattern);
        event.setRequest(request);
        event.setTransaction(pattern == null ? null : current.getMethod() + " " + pattern);
        return event;
    }
}
```

| 파일 | 지금 | 제거 후 |
|---|---|---|
| `SentryEventScrubber` | 161줄 | 40줄 안팎 |
| `ErrorReporter` | 73줄 | 25줄 안팎(`captureException` + traceId 태그) |
| `SentryConfig` | 24줄 | 삭제 |
| `application.yml` `sentry:` | 설정 6개 | 4개(`dsn`, `environment`, `send-default-pii`, `max-breadcrumbs`) |
| `SentryReportingTest` | 307줄 | 테스트 3개(한 건 + traceId / 입력값 없음 / 4xx·락 충돌은 0건) |
| `SentryEventScrubberTest`, `SentryDisabledTest` | 226줄 | 삭제 |
| `build.gradle.kts` | `sentryTest` 작업 | ④-a 모양으로(`SENTRY_DSN=""`만 남김) |

## 구분

| 구분 | 내용 |
|---|---|
| MUST FIX | 없음. 지금 코드에 버그나 누출은 없다. 문제는 양이다 |
| SHOULD IMPROVE | 위 1~19번 제거 |
| ALTERNATIVE | 트랜잭션 차단(10번) 한 메서드만 남기기. 환경변수 하나로 전체 URL이 나가는 경로라, 가정이긴 해도 비용이 5줄이다 |
| ALTERNATIVE | Sentry 서버 쪽 Data Scrubbing을 2차 방어선으로 쓰기. 앱 코드 없이 계좌번호 패턴을 가릴 수 있다(설정 확인 안 함) |
| DEFER | 추적을 켜는 레슨 24에서 트랜잭션·trace 문맥·봉투 헤더를 그때 실제로 실리는 것 기준으로 다시 본다 |
| DEFER | 레슨 11에서 대사 이상을 `captureMessage`로 보낼 때 문구에 계좌번호를 넣지 않는다. 코드로 강제하지 않고 그 묶음의 테스트로 확인한다 |
| KEEP | 예외 메시지 지우기. Sentry의 쓸모를 가장 많이 깎지만 SQL 오류에 계좌번호가 실리는 것이 실제로 재현됐다. 전체 내용은 traceId로 로그에서 본다 |
| KEEP | `ErrorReporter` 자체. `@WebMvcTest`에서 바꿔 끼울 수 있고 레슨 11이 두 번째 호출자가 된다 |

## 검증

- 코드를 바꾸지 않아 `./gradlew check`는 돌리지 않았다
- 줄 번호와 주석 인용은 `c05dfb7`의 파일에서 직접 읽었다
- "한 JVM에서 통과한다"(16번)는 ④-a 문서의 기록(`check` 종료 코드 0, 464개)이 근거이고 이번에 다시 돌려 보지는 않았다. 제거할 때 확인한다

## 남은 작업

제거를 진행하면 묶음을 둘로 나눈다.

1. 운영 코드와 설정: `SentryEventScrubber`, `ErrorReporter`, `SentryConfig` 삭제, `application.yml`
2. 테스트와 빌드: `SentryReportingTest` 축소, `ErrorReporterTest` 축소, `SentryEventScrubberTest`·`SentryDisabledTest` 삭제, `build.gradle.kts`의 `sentryTest` 제거

1번만 하면 2번의 테스트가 깨지므로 `check`는 2번까지 끝난 뒤에 통과한다.
