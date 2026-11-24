# 레슨 2 · 주석 정리 (운영 코드·설정)

- 계기: "의미 없이 주석이 너무 많아 오히려 읽기 힘들다"는 피드백. CLAUDE.md의 "레슨 코드는 줄마다 주석" 규칙을 "코드만 봐서는 알 수 없는 것(왜, 함정, 업무 규칙, 확인한 사실)만" 규칙으로 바꾸고 기존 코드를 정리했다
- 범위: 운영 코드·설정의 주석만. **코드 동작 변경 없음.** 이미 적용된 마이그레이션 V1·V2는 주석도 고치지 않았다(Flyway 체크섬)
- 검증
  - 정리 전후 파일에서 주석과 공백을 걷어내고 비교 → 13개 파일 모두 동일
  - `./gradlew check` 종료 코드 0, 테스트 30개 통과
  - 서브 에이전트가 지운 주석 중 다른 곳에 기록이 없는 정보를 찾음 → `updatable = false` 이유 1건 복원, 사실과 다른 문구 1건·중복 2건 정리
- 함께 볼 것: `AccountResult.java`(새 파일)와 `AccountService.java`의 반환 타입 변경은 ④-a 작업이라 아래 `AccountService` diff에 함께 보인다. ④-a 보고서는 `02-account-open-4a.md`
- 상태: 커밋 전. 테스트 코드 주석 정리는 다음 묶음

---

## 정리 기준

- 남김: 왜 이렇게 했는지, 안 하면 깨지는 것(ORDINAL, 마이크로초, `Locale.ROOT`, OSIV, latest 이미지, 고정 포트, `updatable = false`), 두 곳을 함께 바꿔야 하는 값(`VARCHAR(20)`, V2 `MAXVALUE`)
- 지움: 코드를 말로 다시 적은 것(`// 기본 키`, `// 저장소`), 개념 설명(`@Bean`, `record`, `Optional`, 생성자 주입 — 레슨 문서·면접 Q&A에 있다), 여러 파일에 반복된 같은 설명(Clock 주입 이유는 `ClockConfig` 한 곳에)

## CLAUDE.md (주석 규칙 변경)

```diff
@@ -47,5 +47,9 @@ Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로
 - 설명 순서: 실제 거래 예시 → 기능이 없을 때 장애 흐름 → 있을 때 비교 → 핵심 메서드 2~3개 → 파일 목록. 한 번에 다 쏟지 않는다
 - 가정 상황을 늘어놓지 않는다. 코드 근거를 먼저 보이고, 확인 안 한 건 "확인 안 함"이라고 쓴다
-- 레슨 코드는 줄마다 주석을 단다: 무엇을 하는지 · 왜 하는지 · 안 하면 무엇이 잘못되는지
+- 코드 주석은 **코드만 봐서는 알 수 없는 것**만 단다: 왜 이렇게 했는지, 안 하면 무엇이 깨지는지(함정), 은행 업무 규칙, 직접 확인한 사실(예: "TIMESTAMPTZ는 마이크로초까지만 저장한다")
+  - 코드를 말로 다시 적은 주석(`// 저장소`, `// 기본 키`)은 쓰지 않는다
+  - 같은 설명을 여러 파일에 반복하지 않는다. 한 곳(규칙이 사는 곳)에만 둔다
+  - 개념 설명(record란, @Transactional이란 등)은 코드 대신 레슨 정리 문서에 쓴다
+  - 이미 적용된 마이그레이션(V1, V2 …)은 주석도 고치지 않는다. Flyway 체크섬이 바뀌어 기존 DB에서 앱이 시작되지 않는다
 - 사용자가 골라야 할 것이 있으면 번호 선택지(AskUserQuestion)로 묻는다. 권장안을 첫 번째에 둔다
 
@@ -53,5 +57,5 @@ Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로
 
 - 레슨 하나 = 개념 하나
-- **한 번에 한 묶음만 만든다.** 레슨 안에서도 DB 테이블 → 엔티티 → 저장·로직 → HTTP API처럼 계층(묶음) 하나씩 만들고, 묶음마다 멈춰서 설명하고 확인받는다. 한 번에 만들거나 고치는 코드 파일(운영 코드·테스트·마이그레이션)은 2~3개를 넘기지 않는다. 이 제한은 작업(묶음) 단위이고, 문서·설정 주석 정리는 예외다. 사용자가 확인한 여러 묶음을 한 커밋으로 묶는 건 괜찮다
+- **한 번에 한 묶음만 만든다.** 레슨 안에서도 DB 테이블 → 엔티티 → 저장·로직 → HTTP API처럼 계층(묶음) 하나씩 만들고, 묶음마다 멈춰서 설명하고 확인받는다. 한 번에 만들거나 고치는 코드 파일(운영 코드·테스트·마이그레이션)은 2~3개를 넘기지 않는다. 이 제한은 작업(묶음) 단위이고, 문서·설정과 주석만 고치는 정리(동작 변화 없음)는 예외다. 사용자가 확인한 여러 묶음을 한 커밋으로 묶는 건 괜찮다
 - 문제를 먼저 테스트로 재현하고(실패 확인), 그다음에 고친다(통과 확인)
 - 레슨 목록은 `ROADMAP.md`
```

## AccountResult.java (새 파일, ④-a)

```java
package com.pocketbank.account;

import java.math.BigDecimal;
import java.time.Instant;

// 계정계가 다른 모듈에 돌려주는 계좌 정보. 엔티티 대신 이 값을 넘겨서 DB 구조가 모듈 간 약속이 되지 않게 한다
// 내부 id 는 싣지 않는다
public record AccountResult(
        String accountNumber, String ownerName, BigDecimal balance, AccountStatus status, Instant openedAt) {}
```

## src/main/java/com/pocketbank/PocketBankApplication.java

```diff
@@ -5,10 +5,9 @@ import org.springframework.boot.SpringApplication;
 import org.springframework.boot.autoconfigure.SpringBootApplication;
 
-@SpringBootApplication // 이 패키지(com.pocketbank) 아래의 빈을 자동으로 찾아 등록한다
+@SpringBootApplication
 public class PocketBankApplication {
 
     public static void main(String[] args) {
-        // JVM 기본 시간대를 UTC 로 고정한다.
-        // 안 하면 서버 OS 시간대(한국 서버면 KST)를 따라가서, LocalDateTime.now() 값이 서버마다 9시간씩 달라진다
+        // 서버 OS 시간대(KST 등)를 따르지 않게 UTC 로 고정한다
         TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
         SpringApplication.run(PocketBankApplication.class, args);
```

## src/main/java/com/pocketbank/account/AccountStatus.java

```diff
@@ -1,7 +1,6 @@
 package com.pocketbank.account;
 
-// 계좌 상태. 계정계 루트 패키지에 두어 다른 모듈(채널계 응답)도 쓸 수 있는 공개 타입으로 만든다
-// (domain 하위 패키지에 두면 채널계가 쓰는 순간 ModularityTest 가 실패한다)
+// 채널계 응답에도 실려야 해서 domain 이 아니라 모듈 루트(공개 영역)에 둔다
 public enum AccountStatus {
-    ACTIVE // 정상. 정지(SUSPENDED)·해지(CLOSED)는 8번 레슨에서 추가한다 (DB 의 CHECK 제약도 그때 함께 바꾼다)
+    ACTIVE // 정지·해지는 8번 레슨에서 추가한다. 그때 DB 의 CHECK 제약도 새 마이그레이션으로 바꾼다
 }
```

## src/main/java/com/pocketbank/account/domain/AccountEntity.java

```diff
@@ -14,48 +14,38 @@ import java.time.Instant;
 import java.time.temporal.ChronoUnit;
 
-// 계좌 엔티티: accounts 테이블의 한 행을 나타내는 Java 객체
-// public 이 아니다: 같은 domain 패키지(다음 단계의 리포지토리·서비스)만 만들고 바꿀 수 있다
-@Entity // JPA 가 관리하는 객체. 필드가 테이블 컬럼과 연결된다
-@Table(name = "accounts") // 테이블 이름을 명시. 생략하면 클래스 이름에서 추측하므로, 클래스 이름을 바꾸면 매핑이 깨진다
+// setter 는 두지 않는다. 계좌는 open() 으로만 만들고, 잔액은 이름 있는 도메인 메서드로만 바꾼다(입금은 레슨 3부터)
+@Entity
+@Table(name = "accounts")
 class AccountEntity {
 
-    static final int ACCOUNT_NUMBER_MAX_LENGTH = 20; // DB 컬럼 account_number VARCHAR(20) 과 같은 값
-    static final int OWNER_NAME_MAX_LENGTH = 50; // DB 컬럼 owner_name VARCHAR(50) 과 같은 값
+    static final int ACCOUNT_NUMBER_MAX_LENGTH = 20; // V1 의 VARCHAR(20) 과 같아야 한다
+    static final int OWNER_NAME_MAX_LENGTH = 50; // V1 의 VARCHAR(50) 과 같아야 한다
 
-    @Id // 기본 키
-    @GeneratedValue(strategy = GenerationType.IDENTITY) // id 는 DB 가 INSERT 할 때 만든다 (IDENTITY 컬럼). 저장 전에는 null
+    @Id
+    @GeneratedValue(strategy = GenerationType.IDENTITY)
     private Long id;
 
-    // 고객에게 보이는 계좌번호
-    // updatable = false: 개설 후 바뀌지 않는다. 실수로 값을 바꿔도 UPDATE 문에 포함되지 않는다
+    // updatable = false: 개설 후 바뀌면 안 되는 값이다. 실수로 값을 바꿔도 오류 없이 UPDATE 에서 빠진다(거부가 아니라 무시)
     @Column(name = "account_number", nullable = false, updatable = false, length = ACCOUNT_NUMBER_MAX_LENGTH)
     private String accountNumber;
 
-    // 예금주 이름. 인증(22번) 전까지 계좌 주인을 나타내는 유일한 정보
     @Column(name = "owner_name", nullable = false, length = OWNER_NAME_MAX_LENGTH)
     private String ownerName;
 
-    // 금액은 BigDecimal (DB NUMERIC 과 짝). double 로 두면 앱 시작 시 스키마 검증에서 막힌다 (float 를 기대함)
     @Column(name = "balance", nullable = false, precision = 19, scale = 0)
     private BigDecimal balance;
 
-    // STRING: enum 이름("ACTIVE")을 저장. 생략하면 ORDINAL(순서 번호 0, 1, 2)이 되어 DB 의 VARCHAR 와 맞지 않고,
-    // enum 순서를 바꾸는 순간 기존 데이터의 의미가 뒤바뀐다
+    // 기본값 ORDINAL 은 enum 순서 번호를 저장해서, 순서가 바뀌면 기존 데이터의 의미가 바뀐다
     @Enumerated(EnumType.STRING)
     @Column(name = "status", nullable = false, length = 20)
     private AccountStatus status;
 
-    // Instant: UTC 기준 시각 (DB TIMESTAMPTZ 와 짝). LocalDateTime 은 어느 시간대인지 알 수 없다
-    // updatable = false: 개설 시각은 한 번 정하면 바뀌지 않는다
     @Column(name = "opened_at", nullable = false, updatable = false)
     private Instant openedAt;
 
-    // JPA 전용 기본 생성자. DB 에서 읽은 행으로 객체를 만들 때 JPA 가 쓴다
-    // protected: 다른 코드가 new AccountEntity() 로 계좌번호·이름 없는 계좌를 만들지 못하게 막는다
-    protected AccountEntity() {}
+    protected AccountEntity() {} // JPA 전용. 필수값 없는 계좌를 밖에서 만들지 못하게 protected
 
-    // 계좌 개설은 이 메서드로만 한다. 필수값 검증과 초기값(잔액 0, 상태 ACTIVE)을 한 곳에서 보장한다
     static AccountEntity open(String accountNumber, String ownerName, Instant openedAt) {
-        if (openedAt == null) { // 개설 시각 없이 저장하면 NOT NULL 제약에서 DB 오류가 난다
+        if (openedAt == null) {
             throw new IllegalArgumentException("openedAt must not be null");
         }
@@ -63,24 +53,20 @@ class AccountEntity {
         account.accountNumber = requireText(accountNumber, "accountNumber", ACCOUNT_NUMBER_MAX_LENGTH);
         account.ownerName = requireText(ownerName, "ownerName", OWNER_NAME_MAX_LENGTH);
-        account.balance = BigDecimal.ZERO; // 개설 시 잔액은 항상 0. 밖에서 정할 수 없다
-        account.status = AccountStatus.ACTIVE; // 개설 직후 상태는 항상 정상
-        // 시각은 밖에서 받는다 (Instant.now() 를 여기서 부르면 테스트에서 시각을 고정할 수 없다)
-        // 마이크로초(6자리)로 자른다: DB TIMESTAMPTZ 는 마이크로초까지만 저장하고 그 아래는 반올림한다
-        // 안 자르면 저장 전 객체(.123456789)와 DB 에서 다시 읽은 값(.123457)이 달라서, 개설 응답과 나중 조회 시각이 어긋난다
+        account.balance = BigDecimal.ZERO;
+        account.status = AccountStatus.ACTIVE;
+        // TIMESTAMPTZ 는 마이크로초까지만 저장한다(그 아래는 반올림). 미리 잘라 두지 않으면
+        // 저장 전 값(.123456789)과 다시 읽은 값(.123457)이 달라진다
         account.openedAt = openedAt.truncatedTo(ChronoUnit.MICROS);
         return account;
     }
 
-    // 문자열 필수값 규칙: 비어 있으면 거부, 앞뒤 공백 제거, 최대 길이 확인
-    // HTTP 요청 검증(채널계)과 별개로 엔티티에서도 지킨다. 채널계를 거치지 않는 호출(배치·다른 모듈)이 생겨도
-    // 잘못된 값이 DB 까지 가지 않게 한다 (공백만 있는 문자열은 NOT NULL 제약으로 못 막는다)
+    // 채널계 검증과 별개로 여기서도 지킨다. 공백만 있는 문자열은 DB 의 NOT NULL 로 못 막는다
     private static String requireText(String value, String name, int maxLength) {
-        if (value == null || value.isBlank()) { // null, "", "   " 모두 거부
+        if (value == null || value.isBlank()) {
             throw new IllegalArgumentException(name + " must not be blank");
         }
-        String trimmed = value.strip(); // 앞뒤 공백 제거 (" 홍길동 " → "홍길동"). 길이는 제거한 뒤에 잰다
-        // codePointCount: 글자 수를 PostgreSQL VARCHAR 와 같은 기준(문자 단위)으로 센다
-        // String.length() 는 이모지·일부 한자를 2로 세어서, DB 에는 들어가는 이름을 거부할 수 있다
-        if (trimmed.codePointCount(0, trimmed.length()) > maxLength) { // 안 막으면 INSERT 때 DB 길이 초과 오류(500)
+        String trimmed = value.strip(); // trim() 과 달리 전각 공백 같은 유니코드 공백도 지운다
+        // length() 는 이모지·확장 한자를 2로 센다. VARCHAR 와 같은 글자 수 기준으로 센다
+        if (trimmed.codePointCount(0, trimmed.length()) > maxLength) {
             throw new IllegalArgumentException(name + " must be at most " + maxLength + " characters");
         }
@@ -88,28 +74,20 @@ class AccountEntity {
     }
 
-    // setter 는 만들지 않는다. 잔액을 바꾸는 메서드(deposit, withdraw)는 다음 레슨에서 이름 있는 메서드로 추가한다
-    // getter 는 값을 읽기만 한다. public 이 아니라서 같은 패키지(다음 단계의 서비스)만 쓸 수 있다
-
-    // 계좌번호. 서비스가 결과 객체(응답)를 만들 때 쓴다
     String getAccountNumber() {
         return accountNumber;
     }
 
-    // 예금주 이름 (공백 제거된 값)
     String getOwnerName() {
         return ownerName;
     }
 
-    // 현재 잔액. 비교할 때는 equals 가 아니라 compareTo 를 쓴다 (0 과 0.00 은 equals 로 다르다)
     BigDecimal getBalance() {
         return balance;
     }
 
-    // 계좌 상태. 다음 레슨들에서 출금·입금 가능 여부를 판단할 때 쓴다
     AccountStatus getStatus() {
         return status;
     }
 
-    // 개설 시각 (UTC)
     Instant getOpenedAt() {
         return openedAt;
```

## src/main/java/com/pocketbank/account/domain/AccountNumber.java

```diff
@@ -3,27 +3,18 @@ package com.pocketbank.account.domain;
 import java.util.Locale;
 
-// 계좌번호 형식 규칙: 지점코드 "100" + "-" + 10자리 일련번호 (예: 100-0000000007)
-// 형식을 이 클래스 한 곳에 모은다. 형식이 바뀌면 여기만 고치면 되고, 서비스·테스트가 각자 문자열을 조립하지 않는다
-// final + private 생성자: 객체를 만들 필요가 없는 유틸리티 클래스. 상속하거나 new 로 만드는 실수를 막는다
+// 계좌번호 형식: 지점코드 "100" + "-" + 0으로 채운 10자리 일련번호 (예: 100-0000000007)
 final class AccountNumber {
 
-    private static final String BRANCH_CODE = "100"; // 학습용 고정 지점 코드
-    private static final int SEQUENCE_DIGITS = 10; // 일련번호 자릿수
-    // 10자리로 쓸 수 있는 가장 큰 수. V2 시퀀스의 MAXVALUE 와 같은 값이어야 한다 (AccountRepositoryTest 가 둘이 같은지 확인한다)
-    static final long MAX_SEQUENCE = 9_999_999_999L;
+    private static final String BRANCH_CODE = "100";
+    private static final int SEQUENCE_DIGITS = 10;
+    static final long MAX_SEQUENCE = 9_999_999_999L; // V2 시퀀스의 MAXVALUE 와 같아야 한다 (AccountRepositoryTest 가 확인)
 
     private AccountNumber() {}
 
-    // 시퀀스 번호를 계좌번호 문자열로 바꾼다
     static String format(long sequence) {
-        // 1 미만이나 10자리를 넘는 번호는 형식을 깨뜨린다 ("100--000000001", "100-10000000000")
-        // 시퀀스가 1~MAXVALUE 만 주지만, 다른 곳에서 잘못 부를 수도 있어서 여기서도 막는다
         if (sequence < 1 || sequence > MAX_SEQUENCE) {
             throw new IllegalArgumentException("account sequence out of range: " + sequence);
         }
-        // %010d: 10자리 정수, 빈자리는 앞에서부터 0 으로 채운다 (7 → 0000000007)
-        // 안 채우면 계좌번호 길이가 제각각이 되어 읽기 어렵고, 문자열 정렬 순서가 숫자 순서와 달라진다
-        // Locale.ROOT: 서버 기본 언어와 상관없이 숫자를 0~9 로 쓴다
-        // 생략하면 서버 언어가 페르시아어·아랍어일 때 "100-۰۰۰۰۰۰۰۰۰۷" 같은 번호가 저장되어 조회가 안 된다
+        // Locale.ROOT 가 없으면 서버 언어가 페르시아어일 때 "100-۰۰۰۰۰۰۰۰۰۷" 처럼 다른 숫자 문자가 나온다
         return BRANCH_CODE + "-" + String.format(Locale.ROOT, "%0" + SEQUENCE_DIGITS + "d", sequence);
     }
```

## src/main/java/com/pocketbank/account/domain/AccountRepository.java

```diff
@@ -5,15 +5,9 @@ import org.springframework.data.jpa.repository.JpaRepository;
 import org.springframework.data.jpa.repository.Query;
 
-// 계좌 저장소. accounts 테이블에 저장·조회하는 통로
-// public 이 아니다: 계정계 domain 패키지 밖에서는 리포지토리로 계좌를 직접 저장하거나 바꿀 수 없다
-// JpaRepository<AccountEntity, Long>: AccountEntity 엔티티, id 타입 Long. save·findById 같은 기본 메서드를 스프링이 자동으로 구현한다
 interface AccountRepository extends JpaRepository<AccountEntity, Long> {
 
-    // 계좌번호로 계좌를 찾는다. 메서드 이름 규칙(findBy + 필드명)만으로 스프링이 SQL 을 만든다
-    // Optional: 없을 수도 있다는 걸 반환 타입으로 드러낸다. null 을 돌려주면 호출하는 쪽에서 NPE 가 나기 쉽다
     Optional<AccountEntity> findByAccountNumber(String accountNumber);
 
-    // V2 에서 만든 시퀀스의 다음 번호를 받는다
-    // nativeQuery = true: JPQL 이 아니라 PostgreSQL SQL 그대로 실행한다 (nextval 은 PostgreSQL 함수라 JPQL 로 못 쓴다)
+    // nextval 은 PostgreSQL 함수라 JPQL 로 쓸 수 없어 native 쿼리로 실행한다
     @Query(value = "SELECT nextval('account_number_seq')", nativeQuery = true)
     long nextAccountSequence();
```

## src/main/java/com/pocketbank/account/domain/AccountService.java

```diff
@@ -1,4 +1,5 @@
 package com.pocketbank.account.domain;
 
+import com.pocketbank.account.AccountResult;
 import java.time.Clock;
 import java.time.Instant;
@@ -6,16 +7,11 @@ import org.springframework.stereotype.Service;
 import org.springframework.transaction.annotation.Transactional;
 
-// 계좌 업무 로직: 번호 발급 → 엔티티 생성 → 저장의 순서를 정한다
-// 계좌 자신에 대한 규칙(잔액 0, 이름 검사)은 엔티티가 지키고, 서비스는 엔티티 혼자 못 하는 일(DB 시퀀스로 번호 받기, 저장)을 한다
-// public 인 이유: 다음 단계에서 계정계 루트 패키지의 공개 API 가 이 서비스를 불러야 해서 (자바 접근 제어는 패키지 단위)
-// 그래도 domain 하위 패키지라서 다른 모듈(채널계)이 쓰면 ModularityTest 가 막는다
-@Service // 스프링이 이 클래스의 객체를 하나 만들어 관리한다(빈). 필요한 곳에 주입된다
+// 다음 단계에서 계정계 루트의 공개 API(AccountApi)가 부르려고 public 으로 둔다
+@Service
 public class AccountService {
 
-    private final AccountRepository accountRepository; // 저장소
-    private final Clock clock; // 현재 시각. Instant.now() 를 직접 부르지 않고 주입받는다 (테스트에서 시각을 고정하려고)
+    private final AccountRepository accountRepository;
+    private final Clock clock;
 
-    // 생성자 주입: 필드를 final 로 둘 수 있고, 스프링 없이 new 로도 만들 수 있다
-    // 생성자가 하나라 @Autowired 를 붙이지 않아도 스프링이 이 생성자로 주입한다
     public AccountService(AccountRepository accountRepository, Clock clock) {
         this.accountRepository = accountRepository;
@@ -23,16 +19,24 @@ public class AccountService {
     }
 
-    // 계좌를 개설하고 저장한 엔티티를 돌려준다
-    // (엔티티는 domain 패키지 밖으로 나가지 않는다. 다른 모듈에 줄 결과 타입은 다음 단계에서 만든다)
-    // @Transactional: 번호 발급 → 저장을 하나의 트랜잭션으로 묶는다. 저장이 실패하면 전부 취소된다
-    //   읽기 전용(readOnly)이 아닌 쓰기 트랜잭션이다. 시퀀스 번호를 받고 INSERT 를 하니까
-    //   (시퀀스 번호는 트랜잭션이 취소돼도 되돌아가지 않는다 → 계좌번호에 빈칸이 생길 수 있고, 그건 정상이다)
+    // readOnly 로 두면 nextval·INSERT 가 "read-only transaction" 오류로 실패한다 (AccountServiceTest 가 확인)
+    // 시퀀스 번호는 롤백돼도 되돌아가지 않아 계좌번호에 빈칸이 생길 수 있다. 정상이다
     @Transactional
-    public AccountEntity open(String ownerName) {
-        long sequence = accountRepository.nextAccountSequence(); // DB 시퀀스에서 다음 번호 (동시 요청에도 겹치지 않음)
-        String accountNumber = AccountNumber.format(sequence); // 7 → "100-0000000007"
-        Instant now = Instant.now(clock); // 주입받은 Clock 의 현재 시각 (운영: 실제 UTC 시각, 테스트: 고정 시각)
-        AccountEntity account = AccountEntity.open(accountNumber, ownerName, now); // 개설 규칙은 엔티티가 지킨다
-        return accountRepository.save(account); // INSERT. 저장 후 DB 가 만든 id 가 채워진다
+    public AccountResult open(String ownerName) {
+        long sequence = accountRepository.nextAccountSequence();
+        String accountNumber = AccountNumber.format(sequence);
+        Instant now = Instant.now(clock);
+        AccountEntity account = AccountEntity.open(accountNumber, ownerName, now);
+        AccountEntity saved = accountRepository.save(account);
+        return toResult(saved);
+    }
+
+    // 엔티티 getter 가 이 패키지 안에서만 보이므로 결과 객체로의 변환은 여기서 한다
+    private static AccountResult toResult(AccountEntity account) {
+        return new AccountResult(
+                account.getAccountNumber(),
+                account.getOwnerName(),
+                account.getBalance(),
+                account.getStatus(),
+                account.getOpenedAt());
     }
 }
```

## src/main/java/com/pocketbank/account/package-info.java

```diff
@@ -3,10 +3,9 @@
  *
  * <ul>
- *   <li>이 패키지 바로 아래(루트)의 public 타입만 다른 모듈에 공개된다 (예: AccountApi)
+ *   <li>이 패키지 바로 아래(루트)의 public 타입만 다른 모듈에 공개된다 (예: AccountResult, AccountStatus)
  *   <li>하위 패키지(domain 등)는 모듈 내부. 다른 모듈이 직접 쓰면 ModularityTest 가 실패한다
  *   <li>다른 모듈(channel · external)에 의존하지 않는다. 계정계는 누가 부르는지 몰라야 한다
  * </ul>
  */
-// @ApplicationModule: Spring Modulith 에게 "이 패키지는 하나의 모듈"이라고 알린다. displayName 은 문서·에러 메시지에 쓰인다
 @ApplicationModule(displayName = "계정계 (account)")
 package com.pocketbank.account;
```

## src/main/java/com/pocketbank/channel/package-info.java

```diff
@@ -7,5 +7,4 @@
  * </ul>
  */
-// allowedDependencies: 채널계가 의존해도 되는 모듈 목록. 목록에 없는 모듈을 쓰면 ModularityTest 가 실패한다
 @ApplicationModule(
         displayName = "채널계 (channel)",
```

## src/main/java/com/pocketbank/health/api/HealthController.java

```diff
@@ -6,26 +6,19 @@ import org.springframework.web.bind.annotation.GetMapping;
 import org.springframework.web.bind.annotation.RestController;
 
-// 서버가 살아 있는지 확인하는 API. 로드밸런서·모니터링이 주기적으로 호출한다
-@RestController // 반환값을 JSON 으로 바꿔 응답 본문에 쓴다
-class HealthController { // public 이 아니다: 다른 패키지에서 직접 쓸 일이 없는 클래스는 감춘다 (스킬 규칙)
+@RestController
+class HealthController {
 
-    // 현재 시각은 주입받은 Clock 으로 얻는다 (java-clock-inject 규칙)
-    // Instant.now() 를 직접 부르면 테스트에서 시각을 고정할 수 없고, 계정계 서비스와 시각을 얻는 방식이 달라진다
     private final Clock clock;
 
-    // 생성자 주입: 생성자가 하나라 스프링이 자동으로 Clock 빈(shared.ClockConfig)을 넣어 준다
     HealthController(Clock clock) {
         this.clock = clock;
     }
 
-    @GetMapping("/api/health") // GET /api/health 요청을 이 메서드가 받는다
+    @GetMapping("/api/health")
     HealthResponse health() {
-        // Instant: 시간대 없는 UTC 시각. JSON 으로 "2026-11-17T01:00:00Z" 처럼 Z(=UTC 오프셋)가 붙어 나간다.
-        // LocalDateTime 을 쓰면 오프셋 없이 나가서, 클라이언트가 KST 인지 UTC 인지 알 수 없다
+        // Instant 는 JSON 에 "...Z"(UTC)로 나간다. LocalDateTime 은 오프셋이 없어 시간대를 알 수 없다
         return new HealthResponse("UP", Instant.now(clock));
     }
 
-    // 응답 DTO. record: 필드·생성자·getter·equals 를 자동으로 만든 불변 객체
-    // 엔티티를 그대로 응답하지 않고 항상 응답 전용 타입을 둔다 (은행 규칙)
     record HealthResponse(String status, Instant checkedAt) {}
 }
```

## src/main/java/com/pocketbank/shared/ClockConfig.java

```diff
@@ -5,13 +5,11 @@ import org.springframework.context.annotation.Bean;
 import org.springframework.context.annotation.Configuration;
 
-// 현재 시각을 알려 주는 Clock 을 스프링 빈으로 등록한다
-// 서비스는 Instant.now() 를 직접 부르지 않고 이 Clock 을 주입받아 Instant.now(clock) 으로 시각을 얻는다
-// 안 하면: 시각이 실행할 때마다 달라져서 "개설 시각", "5분 지난 거래 닫기" 같은 로직을 테스트로 고정해 검증할 수 없다
-@Configuration(proxyBeanMethods = false) // 빈 설정 클래스. proxyBeanMethods = false: 메서드끼리 서로 부르지 않으니 프록시가 필요 없다
+// 모든 코드는 Instant.now() 대신 이 Clock 을 주입받아 쓴다. 테스트는 Clock.fixed 로 바꿔 끼운다
+@Configuration(proxyBeanMethods = false)
 class ClockConfig {
 
-    @Bean // 반환값을 스프링이 관리하는 객체(빈)로 등록한다. Clock 이 필요한 곳에 이 객체가 주입된다
+    @Bean
     Clock clock() {
-        return Clock.systemUTC(); // 실제 현재 시각, UTC 기준. 테스트에서는 고정 시각 Clock 으로 바꿔 끼운다
+        return Clock.systemUTC();
     }
 }
```

## src/main/resources/application.yml

```diff
@@ -5,31 +5,24 @@ spring:
   datasource:
     hikari:
-      # 커넥션을 꺼낼 때 auto-commit 을 끈 상태로 준다.
-      # 켜져 있으면 Hibernate 가 트랜잭션 시작마다 setAutoCommit(false) 를 따로 호출한다
+      # 아래 provider_disables_autocommit 과 짝: 트랜잭션마다 setAutoCommit(false) 호출을 건너뛰고 커넥션을 늦게 잡는다
       auto-commit: false
 
   jpa:
-    # OSIV 끄기: 켜져 있으면 HTTP 요청이 끝날 때까지 DB 커넥션을 붙잡아 둔다.
-    # 외부 API 를 기다리는 동안에도 커넥션을 쥐고 있어서, 트래픽이 몰리면 커넥션 풀이 바닥난다
+    # 켜 두면 HTTP 요청이 끝날 때까지 DB 커넥션을 붙잡아, 트래픽이 몰리면 커넥션 풀이 바닥난다
     open-in-view: false
     hibernate:
-      # 테이블은 Flyway 만 만든다. Hibernate 는 엔티티와 테이블이 맞는지 검사만 한다.
-      # update 로 두면 운영 DB 스키마가 기록 없이 바뀌고, 컬럼 삭제·이름 변경은 반영도 안 된다
+      # 테이블은 Flyway 만 만든다. Hibernate 는 엔티티와 테이블이 맞는지 검사만 한다
       ddl-auto: validate
     properties:
       hibernate:
-        # 시각을 DB 에 저장·조회할 때 UTC 로 변환한다. JVM 시간대가 달라도 저장값이 흔들리지 않는다
         jdbc:
           time_zone: UTC
-        # 위 hikari auto-commit:false 와 짝. Hibernate 가 auto-commit 확인을 건너뛰고 커넥션을 늦게 잡는다
         connection:
           provider_disables_autocommit: true
 
   flyway:
-    # 마이그레이션 파일 위치 (V1__xxx.sql 형식). 첫 테이블(accounts)은 레슨 2에서 만들었다
     locations: classpath:db/migration
 
   mvc:
     problemdetails:
-      # 에러 응답을 RFC 9457 ProblemDetail 형식(JSON)으로 통일한다
       enabled: true
```

## compose.yaml

```diff
@@ -1,20 +1,16 @@
-# 로컬 개발용 DB. ./gradlew bootRun 하면 spring-boot-docker-compose 가 자동으로 띄우고,
-# 접속 정보(호스트·포트·계정)를 컨테이너에서 읽어 앱에 연결한다. 그래서 application.yml 에 비밀번호가 없다.
+# ./gradlew bootRun 하면 spring-boot-docker-compose 가 띄우고 접속 정보를 컨테이너에서 읽는다 (application.yml 에 비밀번호가 없는 이유)
 services:
   postgres:
-    # latest 대신 버전 고정: 어느 날 메이저 버전이 바뀌어 데이터 폴더가 안 맞는 사고를 막는다
-    # 테스트(TestcontainersConfiguration)와 같은 이미지를 써야 로컬과 테스트 동작이 같다
+    # 테스트(TestcontainersConfiguration)와 같은 이미지. latest 는 메이저 버전이 바뀌어 데이터 폴더가 안 맞을 수 있다
     image: 'postgres:18-alpine'
     environment:
-      # 값은 같은 폴더의 .env 에서 읽는다 (docker compose 기본 동작). .env 가 없으면 기동 실패
       POSTGRES_DB: ${POSTGRES_DB:?cp .env.example .env 를 먼저 실행하세요}
       POSTGRES_USER: ${POSTGRES_USER:?cp .env.example .env 를 먼저 실행하세요}
       POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?cp .env.example .env 를 먼저 실행하세요}
-      # TZ: DB 를 처음 만들 때(initdb) 서버 설정 파일의 timezone 으로 들어간다. now()::date 같은 결과가 서버 설정에 따라 달라지지 않게
-      #     주의: 이미 만들어진 DB 데이터(볼륨)에는 적용되지 않는다. 바꾸려면 볼륨을 지우고 다시 만든다
+      # TZ 는 DB 를 처음 만들 때(initdb)만 서버 설정에 들어간다. 이미 만든 볼륨에는 적용되지 않는다
       TZ: UTC
-      # PGTZ: 컨테이너 안 psql 세션의 시간대. 앱(JDBC)은 이 값이 아니라 JVM 시간대를 쓴다
+      # PGTZ 는 psql 세션용. 앱(JDBC)은 JVM 시간대를 쓴다
       PGTZ: UTC
     ports:
-      # 호스트 포트를 고정하지 않는다 (임의 포트). 다른 프로젝트의 5432 와 충돌하지 않는다
+      # 호스트 포트를 고정하지 않아 다른 프로젝트의 5432 와 충돌하지 않는다
       - '5432'
```

## build.gradle.kts

```diff
@@ -3,7 +3,6 @@ plugins {
     id("org.springframework.boot") version "4.1.2"
     id("io.spring.dependency-management") version "1.1.7"
-    // 테스트 커버리지 측정 (Gradle 내장 플러그인이라 버전을 적지 않는다)
     jacoco
-    // 코드 포맷 검사. check 단계에서 어긋나면 실패. 고치려면 ./gradlew spotlessApply
+    // 포맷이 어긋나면 check 가 실패한다. 고치려면 ./gradlew spotlessApply
     id("com.diffplug.spotless") version "8.11.0"
 }
@@ -22,5 +21,5 @@ repositories {
 }
 
-// Spring Modulith 버전 (Initializr가 Boot 4.1.2에 맞춰 고른 값)
+// Initializr 가 Boot 4.1.2 에 맞춰 고른 값
 extra["springModulithVersion"] = "2.1.1"
 
@@ -40,9 +39,6 @@ dependencies {
     testImplementation("org.testcontainers:testcontainers-junit-jupiter")
     testImplementation("org.testcontainers:testcontainers-postgresql")
-    // 실제 포트로 API를 호출하는 테스트 클라이언트 (Spring Framework 7 RestTestClient)
     testImplementation("org.springframework.boot:spring-boot-resttestclient")
-    // 모듈(계정계·채널계·대외계) 경계를 선언하는 어노테이션(@ApplicationModule)과 런타임 지원
     implementation("org.springframework.modulith:spring-modulith-starter-core")
-    // 모듈 경계를 테스트로 검증 (ApplicationModules.verify, ArchUnit 포함)
     testImplementation("org.springframework.modulith:spring-modulith-starter-test")
     testRuntimeOnly("org.junit.platform:junit-platform-launcher")
@@ -51,5 +47,4 @@ dependencies {
 dependencyManagement {
     imports {
-        // Modulith 관련 라이브러리 버전을 한 곳(BOM)에서 맞춘다
         mavenBom("org.springframework.modulith:spring-modulith-bom:${property("springModulithVersion")}")
     }
@@ -58,12 +53,10 @@ dependencyManagement {
 tasks.withType<Test> {
     useJUnitPlatform()
-    // 테스트 JVM 시간대를 UTC로 고정. 개발자 PC가 KST여도 테스트 결과가 같게
+    // 개발자 PC 가 KST 여도 테스트가 UTC 로 돌게
     jvmArgs("-Duser.timezone=UTC")
-    // 테스트가 끝나면 커버리지 리포트를 만든다
     finalizedBy(tasks.jacocoTestReport)
 }
 
 tasks.bootRun {
-    // ./gradlew bootRun 으로 띄울 때도 JVM 시간대를 UTC로 고정
     jvmArgs("-Duser.timezone=UTC")
 }
@@ -85,5 +78,5 @@ tasks.jacocoTestCoverageVerification {
             limit {
                 counter = "LINE"
-                minimum = "0.80".toBigDecimal() // 라인 커버리지 80% 미만이면 빌드 실패
+                minimum = "0.80".toBigDecimal()
             }
         }
@@ -92,5 +85,4 @@ tasks.jacocoTestCoverageVerification {
 
 tasks.check {
-    // ./gradlew check (build 에 포함) 할 때 커버리지 기준도 검사한다
     dependsOn(tasks.jacocoTestCoverageVerification)
 }
```

---

## 바뀐 파일

```
 M CLAUDE.md
 M build.gradle.kts
 M compose.yaml
 M src/main/java/com/pocketbank/PocketBankApplication.java
 M src/main/java/com/pocketbank/account/AccountStatus.java
 M src/main/java/com/pocketbank/account/domain/AccountEntity.java
 M src/main/java/com/pocketbank/account/domain/AccountNumber.java
 M src/main/java/com/pocketbank/account/domain/AccountRepository.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/package-info.java
 M src/main/java/com/pocketbank/channel/package-info.java
 M src/main/java/com/pocketbank/health/api/HealthController.java
 M src/main/java/com/pocketbank/shared/ClockConfig.java
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? docs/changes/02-account-open-4a.md
?? src/main/java/com/pocketbank/account/AccountResult.java
?? docs/changes/02-comment-cleanup.md
```

## 남은 작업

- 테스트 코드 주석 정리 (다음 묶음)
- ④-b `AccountApi`
