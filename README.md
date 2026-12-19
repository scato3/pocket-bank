# pocket-bank

Java · Spring Boot 로 은행 계정계를 처음부터 만든 학습 프로젝트다. 기능을 늘리는 것보다, 돈이 틀어지는 장애(동시 출금, 데드락, 응답 유실, 이중 처리)를 먼저 테스트로 재현하고 고치는 데 집중했다. 코드는 `hyunsu/` 에 있다.

- 진행 계획과 레슨 목록: [`hyunsu/ROADMAP.md`](hyunsu/ROADMAP.md)
- 레슨·기능별 변경 기록(재현 → 수정, 측정, 검토): [`hyunsu/docs/changes/`](hyunsu/docs/changes)
- 학습 완료 시점: 태그 `hyunsu-learning-complete`. 이후 변경은 커머스 프로젝트(pocket-commerce)의 결제 연동용만 받는다

## 기술 스택

Java 25 · Spring Boot 4.1 · Spring Security(RS256 JWT, JWKS) · Spring Data JPA · QueryDSL · Flyway · PostgreSQL 18 · Kafka 4.2(KRaft) · Redis 8(Redisson) · Resilience4j · ShedLock · Spring Batch · Spring Modulith · Sentry · Testcontainers · WireMock · Gradle Kotlin DSL · Next.js 16(next-auth, TanStack Query)

## 아키텍처

```
  브라우저 (web/, Next.js)
     │  세션 쿠키(토큰은 httpOnly 암호화 쿠키 안에만)
     ▼
  Next 라우트 핸들러 /api/bank/*  ── accounts 경로만, Origin 확인, Bearer 부착
     │
     ▼  :8080 (밖에 여는 유일한 포트)
 ┌──────────────────┐
 │ channel-service  │ 채널계: 가입·로그인·JWT 발급(RS256)·JWKS, 공개 API 입구
 │   (pocketbank_   │ 토큰 sub 를 X-Customer-Id 로 내부에 전달(고객이 보낸 같은 헤더는 버림)
 │    channel DB)   │
 └───┬──────────┬───┘
     │HTTP      │HTTP
     ▼          ▼
 ┌────────────┐  HTTP(지급 보류)  ┌──────────────────┐   HTTP    ┌───────────┐
 │ account-   │◀─────────────────│ interbank-service │─────────▶│ fake-bank │
 │ service    │                  │ 대외계: 타행 송금, │  (상대 은행 흉내)
 │ 계정계     │                  │ 결과 모름 복구,    │◀─ 정산 파일
 │ (pocketbank│                  │ 정산 파일 대사     │
 │  DB)       │                  │ (pocketbank_      │
 └──┬─────┬───┘                  │  interbank DB)    │
    │     │ Redis(계좌 락)        └──────────────────┘
    │     ▼
    │  Kafka  pocketbank.account.transaction-posted (Outbox 로 발행)
    │     │
    │     ▼
    │  ┌──────────────────────┐
    └─▶│ notification-service │ 거래 알림(소비자 멱등), 받은 거래 조회 API(이벤트 대사용)
       │ (pocketbank_         │
       │  notification DB)    │
       └──────────────────────┘
```

### 서비스

| 서비스 | 포트 | 책임 | 데이터 |
|---|---|---|---|
| `channel-service` | 8080 (공개) | 채널계. 가입·로그인·토큰 재발급(refresh 회전·재사용 감지)·로그아웃, JWKS, 고객 API 를 계정계·대외계로 전달 | 사용자, refresh token |
| `account-service` | 8081 (내부) | 계정계. 계좌, 복식부기 원장(전표·분개), 입금·출금·이체·취소, 지급 보류, 멱등 기록, 영업일·일 마감, 잔액·시산표 대사 | 계좌, 전표, 원장 계정, 보류, 멱등 기록, 영업일, 마감, Outbox |
| `interbank-service` | 8082 (내부) | 대외계. 타행 송금(보류 → 상대 은행 요청 → 확정·해제), 응답 유실 복구, 상대 은행 정산 파일 대사(Spring Batch) | 타행 송금 건, 정산 파일·대사 결과, 배치 메타데이터 |
| `notification-service` | 8083 (내부) | 거래 이벤트를 받아 알림 기록 | 알림 |
| `fake-bank` | 18080 | 상대 은행 흉내(지연·거절·기록 유실 주입) | 없음(메모리) |
| `common-web` | - | 공통 응답 형식(`ApiResponse`), 오류 코드, 내부 헤더 이름 등 업무 로직 없는 공통 코드 | - |
| `system-test` | - | 서비스를 실제 프로세스로 띄워 서비스 사이 흐름을 확인 | - |
| `web` | 3000 | 확인용 Next.js 화면: 가입·로그인·계좌 개설·입금·송금·최근 내역 | - |

### 원칙

- **데이터 소유권:** 서비스마다 database 와 계정을 따로 둔다. Flyway 는 소유자 계정, 앱은 권한이 좁은 계정으로 접속한다. 다른 서비스의 DB 에 직접 접근하지 않는다
- **돈의 정답은 계정계 원장.** 잔액 컬럼은 원장에서 나온 결과이고, 매일 대사(마감 뒤 증분 + 주간 전수)로 잔액 = 원장 합계, 차변 = 대변을 검사한다. 원장은 append-only, 정정은 역분개
- **동시성:** 계좌 행 비관적 락 + 계좌번호 순서 잠금(데드락 방지), 한 계좌 몰림은 Redisson 계좌 락, 예약 작업은 ShedLock 으로 한 인스턴스만
- **멱등성과 결과 모름:** 상태를 바꾸는 요청은 `Idempotency-Key` + 요청 해시로 한 번만 처리하고 같은 응답을 재생한다. 외부 응답이 끊기면 실패가 아니라 "결과 모름"으로 두고 같은 식별자로 조회·재시도해 닫는다. 조회 결과가 "없음"이면 무효화(VOIDED)해 늦게 도착한 요청을 막는다
- **동기 / 비동기:** 고객이 기다리는 거래는 동기 HTTP(타임아웃·서킷 브레이커). 알림은 DB 커밋과 같은 트랜잭션에 Outbox 로 쓰고 Kafka 로 발행한다. 트랜잭션 안에서 외부 호출을 하지 않는다
- **인증·인가:** 채널계만 토큰을 검증하고 내부에는 검증한 고객 id 를 헤더로 넘긴다. 계정계가 계좌 주인을 확인하고, 남의 계좌는 없는 계좌와 같은 404 로 답한다

### 대표 흐름: 타행 송금

1. 고객 → channel: `POST /api/accounts/{no}/interbank-transfers` (Idempotency-Key)
2. channel → interbank: 같은 키로 전달
3. interbank → account: 지급 보류(`PUT /internal/holds/{holdId}`, 보류 번호로 멱등)
4. interbank → fake-bank: 송금 요청
   - 성공 → 보류 확정(settle), 거절 → 보류 해제(release)
   - 응답 유실 → "결과 모름"으로 남기고, 복구 작업이 상대 은행에 조회해 확정 또는 무효화
5. 다음 날 상대 은행 정산 파일을 받아 우리 기록과 맞대고 불일치를 기록·알림

## 실행

```bash
cd hyunsu
cp .env.example .env                       # 비밀번호 등을 채운다(.env 는 커밋하지 않는다)
./gradlew bootJar :fake-bank:bootJar
docker compose --profile apps up -d        # postgres·kafka·redis·fake-bank·서비스 4개
./gradlew check                            # 전체 테스트(Testcontainers, Docker 필요)

cd web && cp .env.example .env.local && pnpm install && pnpm dev   # http://localhost:3000
```
