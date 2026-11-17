# 01. 모듈 경계 — 계정계 · 채널계 · 대외계

- 검증: `./gradlew check` 종료 코드 0. 테스트 4개(ModularityTest 3 + HealthControllerTest 1) 통과
- 재현 → 수정 과정: 경계를 어기는 코드를 일부러 넣어 **테스트 2개 실패**를 확인 → 공개 API로 고쳐 **통과** → 실험 코드 삭제 (아래 3장)

---

## 1. 한눈에 보기

| 변경 | 이유 (한 줄) |
|---|---|
| Spring Modulith 2.1.1 추가 | 패키지를 "모듈"로 인식하고 경계 위반을 테스트로 잡는 Spring 공식 도구 |
| `account` · `channel` · `external` 패키지 + `package-info.java` | 계정계 · 채널계 · 대외계를 모듈로 선언하고 역할·규칙을 코드 옆에 기록 |
| 채널계 `allowedDependencies = {"account", "external"}` | 채널계가 쓸 수 있는 모듈을 명시 |
| `ModularityTest` | ① 다른 모듈 내부 사용 금지 · 순환 금지 ② 계정계·대외계 → 다른 업무 모듈 의존 금지 ③ 모듈 관계도 생성 |

---

## 2. 파일별 변경

### 2-1. `build.gradle.kts`

```kotlin
extra["springModulithVersion"] = "2.1.1"

dependencies {
    implementation("org.springframework.modulith:spring-modulith-starter-core")      // @ApplicationModule 등
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")  // verify(), ArchUnit 포함
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.modulith:spring-modulith-bom:${property("springModulithVersion")}")
    }
}
```

- 버전은 Initializr가 Boot 4.1.2에 맞춰 고른 값이에요.
- BOM을 쓰는 이유: Modulith 라이브러리가 여러 개라서, 버전을 한 곳에서 맞추지 않으면 서로 다른 버전이 섞일 수 있어요.

### 2-2. 모듈 선언 (`package-info.java`)

```java
// account/package-info.java
@ApplicationModule(displayName = "계정계 (account)")
package com.pocketbank.account;

// channel/package-info.java
@ApplicationModule(displayName = "채널계 (channel)", allowedDependencies = {"account", "external"})
package com.pocketbank.channel;

// external/package-info.java
@ApplicationModule(displayName = "대외계 (external)")
package com.pocketbank.external;
```

**Modulith의 공개 범위 규칙**

```
com.pocketbank.account          ← 루트 패키지의 public 타입 = 공개 API (다른 모듈이 사용 가능)
com.pocketbank.account.domain   ← 하위 패키지 = 모듈 내부 (public이어도 다른 모듈은 사용 불가)
```

Java의 `public`은 "모든 패키지에 공개"라서 모듈 단위 숨김을 표현할 수 없어요. Modulith는 "루트 패키지 = 공개, 하위 패키지 = 내부"라는 관례를 정하고, 이걸 테스트로 강제해요.

**의존 방향**

```
채널계 ──→ 계정계
   └────→ 대외계
(계정계 · 대외계는 다른 업무 모듈을 모름)
```

### 2-3. `ModularityTest`

```java
static final ApplicationModules modules = ApplicationModules.of(PocketBankApplication.class);

@Test
void 모듈은_서로의_내부를_쓰지_않고_순환_의존이_없다() {
    modules.verify();   // 내부 타입 사용, 순환, allowedDependencies 위반 검사
}

@Test
void 계정계와_대외계는_다른_업무_모듈에_의존하지_않는다() {
    noClasses().that().resideInAPackage("com.pocketbank.account..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("com.pocketbank.channel..", "com.pocketbank.external..")
            .allowEmptyShould(true)
            .check(classes);
    // external 도 같은 방식
}

@Test
void 모듈_구조를_문서로_남긴다() {
    new Documenter(modules).writeDocumentation();   // build/spring-modulith-docs/*.puml
}
```

**왜 ArchUnit 규칙을 따로 썼나:** `verify()`는 "내부 침범"과 "순환"만 잡아요. 대외계가 계정계의 **공개 API**를 부르는 건 내부 침범도 아니고, 계정계가 대외계를 부르지 않는 한 순환도 아니에요. 그래서 "대외계는 계정계를 부르지 않는다" 같은 방향 규칙은 직접 선언해야 해요. 아래 재현에서 실제로 위반 ②는 이 규칙만 잡았어요.

---

## 3. 재현 → 수정 기록

### 재현: 경계를 어기는 코드를 일부러 넣음

```java
// 위반 ①: 채널계가 계정계 내부(domain)를 직접 사용
package com.pocketbank.channel.api;
import com.pocketbank.account.domain.AccountBalanceStore;
public class WithdrawController {
    public void withdraw(String no, long amount) { store.subtract(no, amount); } // 잔액 검증을 건너뜀
}

// 위반 ②: 대외계가 계정계를 직접 호출
package com.pocketbank.external;
import com.pocketbank.account.AccountApi;
public class BankResultHandler {
    public void onRefund(String no, long amount) { accountApi.withdraw(no, -amount); }
}
```

**결과: `tests="3" failures="2"`**

```
FAIL 모듈은_서로의_내부를_쓰지_않고_순환_의존이_없다()
  Module 'channel' depends on non-exposed type
  com.pocketbank.account.domain.AccountBalanceStore within module 'account'!

FAIL 계정계와_대외계는_다른_업무_모듈에_의존하지_않는다()
  no classes that reside in a package 'com.pocketbank.external..' should depend on classes
  that reside in any package ['com.pocketbank.account..', ...] was violated (3 times):
  Method <BankResultHandler.onRefund(...)> calls method <AccountApi.withdraw(...)>
```

### 수정: 공개 API를 거치고, 대외계 → 계정계 호출은 없앰

```java
public class WithdrawController {
    private final AccountApi accountApi = new AccountApi();
    public void withdraw(String no, long amount) { accountApi.withdraw(no, amount); } // 검증은 계정계 책임
}
```

**결과: `tests="3" failures="0"`.** 모듈 관계도에는 `채널계 → 계정계`만 남았어요.

### 정리: 실험 코드 삭제

`AccountApi`, `AccountBalanceStore`, `WithdrawController`는 경계 규칙을 확인하려고 만든 가짜 코드라서 지웠어요. 계좌 기능은 레슨 2에서 실제로 만들어요. 남은 건 모듈 선언 3개와 `ModularityTest`예요.

---

## 4. 면접 예상 질문

**Q1. 모듈러 모놀리스가 무엇이고, 왜 MSA부터 시작하지 않나요?**
> 하나의 앱으로 배포하지만, 내부를 업무 단위 모듈로 나누고 모듈끼리는 공개 API로만 통신하게 강제하는 구조예요. MSA는 독립 배포와 장애 격리라는 장점이 있지만, 네트워크 호출, 분산 트랜잭션, 운영 복잡도라는 비용이 커요. 경계가 아직 확실하지 않을 때 서비스부터 나누면, 잘못 나눈 경계를 고치기가 매우 어려워요. 모듈러 모놀리스로 경계를 먼저 검증하고, 장애 격리나 독립 배포가 실제로 필요해지면 그 모듈을 떼어 내는 게 비용이 적어요.

**Q2. Java의 `public`/`private`만으로는 모듈 경계를 못 지키나요?**
> 패키지 하나 안에서는 package-private로 숨길 수 있어요. 하지만 모듈 안에 하위 패키지가 여러 개 생기면, 그 패키지들끼리 쓰려고 `public`으로 열어야 해요. 그 순간 다른 모듈에도 공개돼요. JPMS(module-info)는 이 문제를 해결하지만 Spring 앱에 적용하기가 번거로워요. Spring Modulith는 "루트 패키지 = 공개, 하위 = 내부" 관례를 테스트로 강제하는 가벼운 방법이에요.

**Q3. 모듈 간 순환 의존이 왜 문제인가요?**
> A가 B를, B가 A를 의존하면 둘은 사실상 하나의 모듈이에요. 한쪽을 바꾸면 다른 쪽도 같이 바꿔야 하고, 따로 테스트하거나 나중에 서비스로 분리할 수 없어요. 순환은 보통 "이벤트로 알려야 할 것을 직접 호출했을 때" 생겨요.

**Q4. 계정계가 채널계를 몰라야 하는 이유는?**
> 계정계는 돈의 정답을 가진 가장 안정적이어야 하는 모듈이에요. 계정계가 채널계(앱 API, 화면 요구사항)에 의존하면, 화면이 바뀔 때마다 돈 코드도 수정하고 배포해야 해요. 의존은 자주 바뀌는 쪽(채널)에서 안정적인 쪽(계정)으로만 향해야 해요. 안정 의존 원칙(Stable Dependencies Principle)이라고 해요.

**Q5. 대외계가 외부 응답을 받아서 잔액을 바꿔야 할 때는 어떻게 하나요?**
> 대외계가 계정계를 직접 부르지 않고, ① 호출한 쪽(채널계의 오케스트레이션 코드)이 대외계 결과를 받아 계정계에 반영하거나, ② 대외계가 "송금 결과" 이벤트를 발행하고 계정계가 구독해요. 어느 쪽이든 대외계는 외부 통신만 책임지게 돼서, 외부 장애가 계정계 코드로 번지지 않아요. ②는 레슨 20(아웃박스·이벤트)에서 다뤄요.

**Q6. 아키텍처 규칙을 왜 테스트로 만드나요? 문서나 코드 리뷰로는 안 되나요?**
> 문서와 리뷰는 사람이 놓칠 수 있어요. 테스트로 만들면 규칙을 어기는 코드가 들어오는 순간 빌드가 실패해요. 이번 레슨에서도 위반 두 건을 리뷰 없이 테스트가 바로 잡았어요. 그리고 규칙이 코드로 남아 있어서, 새로 온 사람도 무엇이 허용되는지 테스트를 보고 알 수 있어요.

**Q7. Spring Modulith의 `verify()`가 잡지 못하는 것은?**
> 내부 타입 사용, 순환 의존, 허용 목록(`allowedDependencies`) 위반은 잡아요. 하지만 허용 목록을 선언하지 않은 모듈이 다른 모듈의 공개 API를 부르는 건 정상으로 봐요. 그래서 "대외계는 계정계를 부르지 않는다"처럼 방향을 금지하려면 `allowedDependencies`를 선언하거나 ArchUnit 규칙을 따로 써야 해요.
