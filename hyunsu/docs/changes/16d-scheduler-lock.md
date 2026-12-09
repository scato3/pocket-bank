# 레슨 16d · ShedLock 예약 작업 중복 실행 막기

- 상태: 푸시
- 진행 순서 4번(ROADMAP "11c 뒤 진행 순서"). 서비스를 나눠 인스턴스를 여럿 띄울 수 있게 된 뒤의 문제다

## 문제 (재현)

인스턴스 두 개가 같은 cron 시각에 같은 작업을 돈다.

| 작업 | 서비스 | 두 번 돌면 |
|---|---|---|
| 영업일 전환·일 마감(10분마다, 앱 시작 때도) | 계정계 | 둘 다 같은 마감 날짜를 고른다. 늦은 쪽이 `daily_closings` PK 위반(`DuplicateKeyException`)으로 작업 전체가 실패 → 매일 자정 거짓 ERROR·Sentry. 돈은 PK가 지킨다 |
| 송금 복구(매 분) | 대외계 | 같은 송금을 상대 은행에 두 번 조회. 결과 반영은 송금 건 잠금으로 한 번이지만 상대 은행 호출이 인스턴스 수만큼 늘어난다 |
| 원장·보류 대사(매일 03:00), 교차 대사(매일 03:30) | 계정계, 대외계 | 전체 스캔과 같은 알림이 인스턴스 수만큼 |

재현 테스트(같은 빈을 두 스레드로 동시에 불러 두 인스턴스를 흉내 낸다)
- `BusinessDaySwitchJobInstancesTest`: 소유자 세션이 `daily_closings`를 `SHARE ROW EXCLUSIVE`로 잠가(읽기는 되고 INSERT만 막힘) 두 작업이 마감 날짜를 고른 뒤 INSERT 앞에서 멈추게 하고(`pg_locks`에서 대기 2건 확인) 푼다 → `DuplicateKeyException ... pk_daily_closings` 실패
- `InterbankTransferRecoveryJobInstancesTest`: 결과 모름 송금 하나, 상대 은행 조회는 두 번째 조회가 오거나 1초가 지날 때까지 기다린다 → 조회 2번 실패(기대 1번)

## 대안 검토

| 방법 | 장점 | 단점 | 이 프로젝트 |
|---|---|---|---|
| **ShedLock (JDBC, 서비스 DB의 잠금 테이블)** | `@SchedulerLock` 한 줄. 새 인프라 없이 이미 있는 PostgreSQL. 인스턴스가 죽어도 `lockAtMostFor` 뒤 자동 해제 | 작업이 `lockAtMostFor`보다 오래 돌면 겹친다(엄격한 상호 배제가 아님). 작업을 나눠 병렬로 돌리지는 못한다 | **선택.** ROADMAP에서 정한 기술이고 작업이 모두 "한 곳에서 한 번"이면 된다 |
| PostgreSQL advisory lock 직접(`pg_try_advisory_lock`) | 의존성 없음 | 세션 잠금이라 커넥션 풀과 같이 쓰기 까다롭다(같은 커넥션으로 풀어야 함). 직접 만들 코드가 ShedLock과 같다 | 직접 구현 대신 검증된 라이브러리 |
| 행 단위 선점(`FOR UPDATE SKIP LOCKED`) | 인스턴스들이 송금을 나눠 병렬 처리. 잡은 인스턴스가 죽어도 복구가 멈추지 않는다 | 작업마다 선점 쿼리·상태가 필요. 마감·대사처럼 "하루 한 번 전체"인 작업엔 안 맞는다 | 복구 건수가 늘어 한 인스턴스로 모자랄 때 복구 작업만(DEFER) |
| 작업 자체를 멱등하게(마감 `ON CONFLICT DO NOTHING` 등) | 잠금 없이도 안전 | 중복 실행(외부 조회·전체 스캔·알림)은 그대로 | 마감 PK는 최후 방어로 그대로 둔다 |
| 리더 선출(Spring Integration), 스케줄러를 앱 밖으로(K8s CronJob, Quartz 클러스터) | 실행 이력·재시도 | 배포 구성이 늘거나 무거운 라이브러리 | 배포 레슨 이후 다시 본다 |

## 운영 코드

### `common-web/build.gradle.kts`
```diff
 val sentryVersion = "8.64.0"
+val shedlockVersion = "7.12.0"
 …
     implementation("org.springframework:spring-tx")
+    // 예약 작업 잠금. 잠금 설정(SchedulerLockConfig)은 DB 가 있는 서비스에서만 켜진다
+    api("net.javacrumbs.shedlock:shedlock-spring:$shedlockVersion")
+    implementation("net.javacrumbs.shedlock:shedlock-provider-jdbc-template:$shedlockVersion")
```
- 7.12.0(2026-11-23)은 Spring 7.1 기준으로 빌드됐다(Boot 4.1과 맞음). JDBC 제공자가 `spring-jdbc`를 끌어와 채널계 jar에도 들어가지만, 아래 조건 때문에 켜지지 않는다

### `SchedulerLockConfig` (새, common-web 자동 설정)
```java
// 예약 작업(@SchedulerLock)을 인스턴스 하나에서만 돌린다. 잠금은 그 서비스 DB 의 shedlock 테이블에서 작업 이름마다 한 행이다
// DB 가 있는 서비스에서만 켜진다(채널계는 예약 작업도 DB 도 없다)
// 함정: 작업이 lockAtMostFor 보다 오래 돌면 잠금이 풀려 다른 인스턴스가 함께 돈다. 작업마다 가장 긴 실행 시간보다 넉넉히 둔다
// 함정: 짧은 작업은 금방 잠금을 푼다. 시계가 조금 늦은 인스턴스가 같은 시각 실행을 뒤늦게 시작하면 또 돈다. lockAtLeastFor 만큼은 잡아 둔다
@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
@ConditionalOnBean(DataSource.class)
@EnableSchedulerLock(defaultLockAtMostFor = "PT10M", defaultLockAtLeastFor = "PT30S")
public class SchedulerLockConfig {

    // 잠금 시각은 DB 시계로 정한다. 인스턴스마다 시계가 어긋나도 잠금이 언제 풀리는지가 한 기준이다
    @Bean
    LockProvider lockProvider(DataSource dataSource) {
        return new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(new JdbcTemplate(dataSource))
                .usingDbTime()
                .build());
    }
}
```
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`: `com.pocketbank.shared.SchedulerLockConfig`
- 서비스마다 같은 설정을 두지 않고 common-web 한 곳에. 일반 `@Configuration`이 아니라 자동 설정인 이유: `@ConditionalOnBean(DataSource)`는 DataSource 자동 설정 뒤에 평가돼야 맞다. 컴포넌트 스캔으로 읽히면 순서가 보장되지 않는다(자동 설정 목록에 있는 클래스는 Boot가 스캔에서 뺀다)
- 안 하면(채널계에서도 켜지면): DataSource 빈이 없어 채널계가 뜨지 않는다
- 잠금은 ShedLock이 자기 트랜잭션(`REQUIRES_NEW`)으로 잡고, 작업 메서드에는 `@Transactional`이 없어 바깥 트랜잭션에 섞이지 않는다

### `V29__create_shedlock.sql`(계정계), `V2__create_shedlock.sql`(대외계)
```sql
-- 예약 작업 잠금(ShedLock). 작업 이름마다 한 행: 언제까지 누가 잡았나
-- 시각은 시간대 없는 TIMESTAMP 다. ShedLock 이 DB 시각을 timezone('utc', CURRENT_TIMESTAMP)(시간대 없는 UTC)로 넣고 비교한다
CREATE TABLE shedlock (
    name       VARCHAR(64)  NOT NULL,
    lock_until TIMESTAMP    NOT NULL,
    locked_at  TIMESTAMP    NOT NULL,
    locked_by  VARCHAR(255) NOT NULL,
    CONSTRAINT pk_shedlock PRIMARY KEY (name)
);

GRANT SELECT, INSERT, UPDATE ON shedlock TO pocketbank_app;   -- 대외계는 pocketbank_interbank_app
```
- 이 프로젝트의 다른 시각 칸은 `TIMESTAMPTZ`다. 여기만 다른 이유: ShedLock이 넣는 값이 시간대 없는 UTC라, `TIMESTAMPTZ`면 세션 시간대로 해석돼 세션이 UTC가 아니면 잠금 시각이 그만큼 어긋난다
- 앱 계정에 DELETE는 주지 않는다. ShedLock은 `INSERT … ON CONFLICT DO UPDATE … WHERE lock_until <= 지금`으로 잡고 UPDATE로 풀며 행을 지우지 않는다

### 영업일 전환: `BusinessDaySwitchJob`, `PendingDaysCloser`(새)

밀린 날 마감을 별도 빈으로 떼고 그쪽에 잠금을 둔다. 앱 시작 때 전환은 잠금 밖에서 한다.

```java
// PendingDaysCloser (BusinessDaySwitchJob.closePendingDays 를 옮김)
// 밀린 날을 날짜 순서대로 하루씩 마감한다. 차대가 안 맞는 날에서 멈춘다. 그 뒤 날은 전일 잔액(그날 마감)이 없다
// 영업일 전환 작업과 같은 잠금 이름이다. 전환 작업 안에서 부르면 이미 잡은 잠금으로 그대로 돌고, 앱 시작 때 따로 부르면 잠근다
// 함정: 인스턴스 둘이 같은 날을 마감하면 늦은 쪽이 마감 PK 위반으로 실패해 거짓 오류가 난다
// 앱 시작 마감은 끝나면 바로 푼다(lockAtLeastFor 0). 남겨 두면 자정 직전 재시작 때 자정 전환 실행이 모든 인스턴스에서 건너뛴다
@SchedulerLock(name = LOCK, lockAtMostFor = "PT9M", lockAtLeastFor = "PT0S")
void close(boolean alertIfBlocked) { … }
```
```diff
 // BusinessDaySwitchJob
     // 마감은 매번 시도해 …
+    // 인스턴스 하나에서만 돈다. 넘어갔는지로 막힌 날 알림 여부를 정해 같은 잠금 안에서 마감한다
     @Scheduled(cron = "${pocketbank.business-day.switch-cron}", zone = "Asia/Seoul")
+    @SchedulerLock(name = PendingDaysCloser.LOCK, lockAtMostFor = "PT9M")
     void switchBusinessDay() {
         boolean switched = switchToToday();
-        closePendingDays(switched);
+        pendingDaysCloser.close(switched);
     }
 …
+    // 전환은 잠금 없이 늘 한다. 동시에 돌아도 조건부 UPDATE·테이블 잠금으로 한 곳만 바꾸고, 다른 인스턴스가 잠금을 쥐어도 시작 검증이 빠지지 않는다
     @EventListener(ApplicationReadyEvent.class)
     void switchAndCatchUpOnStartup() {
         switchToToday();
         try {
-            closePendingDays(true);
+            pendingDaysCloser.close(true);
```
- cron 실행은 전환·마감을 한 잠금으로 묶는다: 넘어간 인스턴스(`switched=true`)만 막힌 날을 알리는데, 전환과 마감이 다른 인스턴스에서 갈리면 알림이 빠질 수 있다
- 같은 이름을 안쪽에서 다시 잡아도 된다: ShedLock은 이 스레드가 이미 쥔 잠금이면(`LockAssert.alreadyLockedBy`) 그대로 실행한다(7.12.0 jar에서 확인)
- 처음에는 앱 시작 메서드 전체에 잠금을 걸었다 → 리뷰 SHOULD 1(아래)로 바꿈

### 송금 복구: `InterbankTransferRecoveryJob`
```diff
-// 함정: 인스턴스가 둘이면 같은 송금을 두 번 조회한다. … (ShedLock 으로 막는다)
 …
+    // 마지막 한 건(계정계 5초 + 상대 은행 조회 수 초)이 잠금 5분 안에 끝나도록 1분 남긴다
+    private static final Duration MAX_RUN = Duration.ofMinutes(4);
 …
     // 한 건이 실패해도 나머지는 조회한다
+    // 인스턴스가 둘이면 같은 송금을 두 번 조회한다(결과 반영은 송금 건 잠금으로 한 번). 잠금으로 한 곳에서만 돈다
+    // 잠근 인스턴스가 죽으면 lockAtMostFor 동안 복구가 멈춰 묶인 돈이 그만큼 늦게 풀린다. 그래서 짧게 둔다
+    // 함정: 상대 은행이 멈추면 한 건에 수 초씩 걸려 200건이면 잠금(5분)을 넘긴다. MAX_RUN 이 지나면 남은 건은 다음 회차로 넘긴다
     @Scheduled(cron = "${pocketbank.interbank-recovery.cron}", zone = "Asia/Seoul")
+    @SchedulerLock(name = "interbank-recovery", lockAtMostFor = "PT5M")
     void recover() {
-        Instant requestedBefore = Instant.now(clock).minus(properties.minAge());
+        Instant started = Instant.now(clock);
+        Instant requestedBefore = started.minus(properties.minAge());
         for (OpenInterbankTransfer transfer : store.findOpen(requestedBefore)) {
+            if (!Instant.now(clock).isBefore(started.plus(MAX_RUN))) {
+                log.warn("interbank recovery stopped at time limit, rest next run");
+                return;
+            }
```

### 대사 2개
```diff
 // ReconciliationJob
+    @SchedulerLock(name = "reconciliation", lockAtMostFor = "PT30M")
 // HoldReconciliationJob
+    @SchedulerLock(name = "hold-reconciliation", lockAtMostFor = "PT30M")
```

| 작업 | 주기 | lockAtMostFor | 이유 |
|---|---|---|---|
| 영업일 전환·마감 | 10분 | 9분 | 다음 실행(10분) 전에 풀려, 잠근 인스턴스가 죽어도 다음 회차는 다른 인스턴스가 돈다 |
| 앱 시작 마감 | 시작 때 | 9분, 최소 0 | 끝나면 바로 풀어 자정 실행을 막지 않는다 |
| 송금 복구 | 1분 | 5분(+ 한 회차 4분 상한) | 길면 죽은 인스턴스 때문에 돈이 오래 묶인다. 한 회차를 4분에서 끊어 잠금을 넘기지 않는다 |
| 대사 2개 | 하루 1번 | 30분 | 전체 스캔이 길어도 겹치지 않게. 하루 한 번이라 죽은 인스턴스의 영향이 없다 |
| 그 밖 | | 최소 30초(`defaultLockAtLeastFor`) | 시계가 몇 초 어긋난 인스턴스의 같은 회차 재실행을 막는다 |

- 마감 PK(`pk_daily_closings`)는 그대로 둔다. `lockAtMostFor`를 넘겨 겹치는 경우의 최후 방어다

## 테스트 변경

| 모듈 | 파일 | 변경 |
|---|---|---|
| account | `BusinessDaySwitchJobInstancesTest` (새) | 두 인스턴스가 같은 시각에 전환·마감 → 마감이 겹쳐 실패하지 않고 영업일 전환(잠금 없으면 `DuplicateKeyException`) / 앱 시작 따라잡기 바로 뒤의 전환 실행을 건너뛰지 않는다 / 다른 인스턴스가 잠금을 쥐어도 앱 시작 때 영업일은 맞춘다 |
| account | `SchedulerLockWiringTest` (새) | 실제 앱 구성에서 `LockProvider` 1개, 전환·대사 작업이 잠금 프록시 |
| account | `BusinessDaySwitchJobTest`, `BusinessDaySwitchJobCommitTest` | 마감을 `PendingDaysCloser`로 |
| interbank | `InterbankTransferRecoveryJobInstancesTest` (새) | 두 인스턴스가 같은 분에 복구 → 상대 은행 조회 1번. 다른 테스트가 남긴 열린 송금이 있어도 이 송금의 조회만 센다 |
| interbank | `InterbankTransferRecoveryJobTest` | 한 건에 3분씩 걸리면 4분이 지난 뒤 남은 송금은 다음 회차로 |
| interbank | `InterbankServiceApplicationTest` | 실제 앱 구성에서 `LockProvider` 1개, 복구·교차 대사 작업이 잠금 프록시 |
| common-web | `SchedulerLockConfigTest` (새) | DataSource가 있으면 `LockProvider`, 없으면(채널계) 켜지지 않고 컨텍스트가 뜬다 |

- 테스트 함정: 잠금은 `lockAtLeastFor`(30초) 동안 남아 다음 실행을 건너뛰게 한다. 그래서 테스트 전후에 `lock_until`을 지금으로 당긴다. **행을 지우면 안 된다**: ShedLock은 한 번 만든 잠금 행을 메모리(`LockRecordRegistry`)에 기억해 그 뒤로는 UPDATE만 시도하고, 바뀐 행이 0이면 "잠겨 있음"으로 본다(처음엔 DELETE로 정리했다가 두 실행이 모두 건너뛰는 것으로 발견)

## 검증

- `./gradlew cleanTest check` 종료 코드 0. 테스트 638개(common-web 50, account 455, interbank 70, channel 55, system-test 4 중 1개 레슨 17용 꺼 둠, fake-bank 4)
- 재현 → 통과
  - 두 인스턴스 영업일 전환: `DuplicateKeyException` → 통과
  - 두 인스턴스 복구: 조회 2번 → 1번
  - 리뷰 SHOULD 1·2의 재현 3건(아래)도 실패 확인 뒤 고침
- 돌연변이(모두 잡힘, 되돌림)
  - 전환 작업·마감의 잠금 제거(처음 구조) → 전환 테스트 실패
  - 복구 작업의 `@SchedulerLock` 제거 → 복구 테스트 실패
  - 앱 시작 마감의 `lockAtLeastFor = "PT0S"` 제거 → "따라잡기 바로 뒤 전환을 건너뛰지 않는다" 실패
  - 앱 시작 메서드 전체를 다시 잠금 → "다른 인스턴스가 잠금을 쥐어도 영업일은 맞춘다" 실패
- 계정계 jar에 `V29`, ShedLock jar 4개, common-web jar에 자동 설정 목록이 들어 있다. 시스템 테스트(세 jar를 실제 프로세스로)가 새 마이그레이션으로 뜬다
- 서브 에이전트 리뷰(읽기 전용, ShedLock 7.12.0 jar를 javap로 확인)
  - MUST FIX: 없음
  - SHOULD IMPROVE 1: 앱 시작 메서드 전체 잠금 + 최소 30초 → 자정 30초 안에 재시작하면 00:00 전환 실행이 모든 인스턴스에서 건너뛰어 00:00~00:10 거래가 전날 장부로 / 다른 인스턴스가 잠금을 쥐면 "전환 실패 시 앱이 안 뜬다" 검증도 건너뜀 → 전환은 잠금 밖(조건부 UPDATE라 동시에 돌아도 안전), 마감만 `PendingDaysCloser`에서 잠그고 바로 푼다. 재현 2건 실패 → 통과
  - SHOULD IMPROVE 2: 복구 `lockAtMostFor` 5분 < 최악 실행(200건 × 수 초 ≈ 13분) → 잠금이 풀려 장애 중인 상대 은행에 조회가 2배 → 한 회차 4분 상한. 재현 실패 → 통과
  - 지워도 되는 것 → 지움: `spring-jdbc` 의존성 두 줄과 `@ConditionalOnClass(JdbcTemplate)`(JDBC 제공자가 끌어와 늘 참), 대외계 테스트의 소유자 접속(앱 계정에 UPDATE 권한이 있다)
  - 사소: 테스트 이름이 "한 번씩만 마감"인데 건수를 단언하지 않음 → 이름을 "마감이 겹쳐 실패하지 않는다"로
  - ALTERNATIVE: 복구를 `SKIP LOCKED`로 나눠 가져가기, `KeepAliveLockProvider`로 실행 중 잠금 연장(연장용 스레드가 하나 더 생긴다), 리더 선출
  - DEFER: 장기 다운 뒤 여러 날 마감이 9분을 넘으면 다음 회차가 같이 돌아 PK 위반 거짓 오류(데이터 커지면 실측) / 대사 30분
  - KEEP: 가로채기(기본 `PROXY_METHOD`, package-private·`@EventListener` 메서드도 CGLIB 프록시를 거친다), 시작 실패 보장(전환 예외·잠금 획득 DB 오류 모두 앱을 멈춤), `TIMESTAMP` + DB 시각, 권한, 자동 설정 순서·스캔 제외

## 바뀐 파일

- common-web: `build.gradle.kts`, `SchedulerLockConfig`(새), `META-INF/spring/…AutoConfiguration.imports`(새)
- account-service: `V29__create_shedlock.sql`(새), `PendingDaysCloser`(새), `BusinessDaySwitchJob`, `ReconciliationJob`
- interbank-service: `V2__create_shedlock.sql`(새), `InterbankTransferRecoveryJob`, `HoldReconciliationJob`
- 테스트: 위 표
- 문서: 이 문서, `ROADMAP.md`

## 남은 작업

- 작업이 아예 안 돈 날 알림(Sentry Crons): 잠금은 "두 번"을 막을 뿐 "0번"은 모른다
- 복구 건수가 한 인스턴스로 모자라면 `FOR UPDATE SKIP LOCKED`로 송금을 나눠 처리
- 상대 은행 장애가 길면 복구가 매 회차 4분에서 끊겨 오래된 결과 모름(AWAITING)만 보고 수동 확인 쪽은 늦게 본다. 상대 은행 호출에 서킷 브레이커(레슨 17)를 두면 장애 중엔 빨리 건너뛴다
