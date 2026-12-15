# 레슨 22 · 3단계 Next.js 웹 (가입·로그인·계좌 개설·입금·송금)

백엔드는 바꾸지 않았다. 새 폴더 `web/`(Next.js 16.5 · next-auth 4.24 · TanStack Query 5 · axios · overlay-kit · sonner, pnpm)만 추가하고 ROADMAP 22 를 ✅ 로 바꿨다.

## 결정

| 항목 | 결정 | 이유 |
|---|---|---|
| 토큰 위치 | next-auth 암호화 세션 쿠키(httpOnly, SameSite=Lax)에만 | 22-1 결정. 브라우저 JS 와 `GET /api/auth/session` 응답에 토큰이 없다 |
| 채널계 호출 | 브라우저 axios → `/api/bank/*` 라우트 핸들러 → 채널계 | 핸들러가 쿠키에서 access token 을 꺼내 붙인다 |
| 응답 형식 | `ApiResponse<T>` 그대로 받고 axios 인터셉터에서 `ApiError`·`AuthError`·`NetworkError` 로 바꾼다 | 화면은 `code` 로 분기하고 `message` 를 그대로 보여 준다 |
| 전역 mutation 에러 | `defaultOptions.mutations.onError` | 사용자 지적: `MutationCache.onError` 는 개별 onError 가 있어도 돌아 같은 에러에 모달·토스트가 두 번 뜬다. 다르게 처리할 화면은 `useMutation({ onError })` 로 덮고 나머지만 `handleMutationError` 로 넘긴다. `mutate(vars, { onError })` 는 덮지 않고 함께 돌아 쓰지 않는다 |
| 에러 UI | 업무 오류는 sonner 토스트, 결과 모름(`OUTCOME_UNKNOWN`·연결 오류)은 overlay-kit 모달 | 결과 모름을 실패로 보이면 고객이 다시 보내 이중 처리된다 |
| 재발급 | `POST /api/auth/session`(trigger update)에서만, 탭 안은 Promise 하나·탭 사이는 Web Locks | refresh 는 회전·재사용이면 전부 폐기. 쿠키를 쓸 수 있는 곳이 이 경로뿐이다 |
| CSRF | next-auth 경로는 next-auth 의 double-submit 토큰, `/api/bank` POST 는 `Origin` 확인 | next-auth 는 자기 경로만 지킨다 |
| 멱등키 | 제출 한 번에 하나. 성공·확실한 업무 거절이면 새 키, 그 밖에는 키와 입력을 잠근다 | 아래 MUST FIX 2 |
| `cacheComponents` | 끔 | create-next-app 기본값. 모든 화면이 로그인 사용자마다 달라 미리 만들 화면이 없고, 켜 두면 빌드가 실패한다 |

## 파일별 변경

새 파일이라 diff 가 파일 전체다. 돈·인증이 걸린 파일은 전부 싣고, 화면 파일은 표로 적는다.

### 프록시 — 토큰을 붙이고 계좌 API 만 넘긴다

```ts
// web/src/app/api/bank/[...path]/route.ts
import { getToken } from "next-auth/jwt";
import type { NextRequest } from "next/server";

const CHANNEL = process.env.CHANNEL_API_URL ?? "http://127.0.0.1:8080";
const SEGMENT = /^[A-Za-z0-9_-]+$/;
const APP_ORIGIN = new URL(process.env.NEXTAUTH_URL ?? "http://localhost:3000").origin;

function failure(status: number, code: string, message: string) {
  return Response.json({ code, message, data: null }, { status });
}

// 브라우저 → 채널계 프록시. 세션 쿠키의 access token 을 붙인다(토큰이 브라우저 JS 에 드러나지 않는다)
// 계좌 API 만 넘기고, 넘기는 헤더는 멱등키뿐이다. 고객이 보낸 다른 헤더(X-Customer-Id 등)는 버린다
async function forward(request: NextRequest, ctx: RouteContext<"/api/bank/[...path]">) {
  // CSRF: next-auth 는 /api/auth 만 지킨다. 돈이 움직이는 POST 는 우리 화면에서 온 것만 받는다
  if (request.method === "POST" && request.headers.get("Origin") !== APP_ORIGIN) {
    return failure(403, "FORBIDDEN", "허용되지 않은 요청입니다");
  }
  const { path } = await ctx.params;
  // 함정: Next 는 조각마다 %2F 를 풀어 준다. "..%2F.." 조각이 fetch 에서 정규화되면 accounts 밖 경로로 나간다
  if (path[0] !== "accounts" || !path.every((segment) => SEGMENT.test(segment))) {
    return failure(404, "NOT_FOUND", "요청한 API 가 없습니다");
  }
  const token = await getToken({ req: request, secret: process.env.NEXTAUTH_SECRET });
  if (!token?.accessToken || token.error) {
    return failure(401, "SESSION_EXPIRED", "다시 로그인해 주세요");
  }
  if (Date.now() >= (token.accessTokenExpiresAt ?? 0) - 10_000) {
    return failure(401, "TOKEN_EXPIRED", "로그인을 연장하고 있어요");
  }
  const headers: Record<string, string> = {
    Authorization: `Bearer ${token.accessToken}`,
    "Content-Type": "application/json",
  };
  const idempotencyKey = request.headers.get("Idempotency-Key");
  if (idempotencyKey) {
    headers["Idempotency-Key"] = idempotencyKey;
  }
  let response: Response;
  try {
    response = await fetch(`${CHANNEL}/api/${path.join("/")}${request.nextUrl.search}`, {
      method: request.method,
      headers,
      body: request.method === "POST" ? await request.text() : undefined,
      cache: "no-store",
      // 채널계가 뒤 서비스를 기다리는 시간(최대 20초)보다 길어야 한다. 짧으면 처리 중인 요청을 결과 모름으로 끊는다
      signal: AbortSignal.timeout(25_000),
    });
  } catch {
    // 보냈는데 답을 못 받았다. 돈이 움직였는지 모르니 POST 는 결과 모름으로 답한다
    return request.method === "POST"
      ? failure(503, "OUTCOME_UNKNOWN", "처리 결과를 확인하지 못했습니다. 같은 요청으로 다시 보내 주세요")
      : failure(503, "SERVICE_BUSY", "지금은 처리할 수 없습니다. 잠시 후 다시 시도해 주세요");
  }
  if (response.status === 401) {
    return failure(401, "TOKEN_EXPIRED", "로그인을 연장하고 있어요");
  }
  return new Response(await response.text(), {
    status: response.status,
    headers: {
      "Content-Type": response.headers.get("Content-Type") ?? "application/json",
      "Cache-Control": "no-store",
    },
  });
}

export { forward as GET, forward as POST };
```

- 경로 조각 검사: 없으면 로그인한 사용자가 `/api/bank/accounts/..%2F..%2F.well-known%2Fjwks.json` 으로 채널계의 아무 경로나 Bearer 를 붙여 부를 수 있다(재현함, 아래).
- 타임아웃 25초: 채널계가 계정계(12초)·대외계(20초)를 기다리는 것보다 짧으면, 아직 처리 중인 요청을 결과 모름으로 끊는다.
- `Cache-Control: no-store`: 잔액·거래내역이 중간 캐시에 남지 않게.

### 에러 변환

```ts
// web/src/lib/api/errors.ts
import { isAxiosError } from "axios";
import type { ApiResponse } from "./types";

// 서버가 우리 규격(ApiResponse)으로 거절했다. code 로 분기하고 message 는 고객에게 그대로 보여 준다
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
  ) {
    super(message);
    this.name = "ApiError";
  }

  // 돈이 움직였는지 서버도 모른다. 실패로 보여 주면 고객이 다시 보내 이중 처리될 수 있다
  get outcomeUnknown() {
    return this.code === "OUTCOME_UNKNOWN";
  }
}

// 로그인이 풀렸다(재발급도 실패). 다시 로그인해야 한다
export class AuthError extends Error {
  constructor(message = "다시 로그인해 주세요") {
    super(message);
    this.name = "AuthError";
  }
}

// 응답을 못 받았거나 우리 규격이 아닌 응답이다. 요청이 처리됐는지 알 수 없다
export class NetworkError extends Error {
  constructor(message = "서버에 연결할 수 없어요") {
    super(message);
    this.name = "NetworkError";
  }
}

export type AppError = ApiError | AuthError | NetworkError;

export function isApiResponse(value: unknown): value is ApiResponse<unknown> {
  return (
    typeof value === "object" &&
    value !== null &&
    typeof (value as ApiResponse<unknown>).code === "string" &&
    typeof (value as ApiResponse<unknown>).message === "string"
  );
}

export function toAppError(error: unknown): AppError {
  if (error instanceof ApiError || error instanceof AuthError || error instanceof NetworkError) {
    return error;
  }
  if (!isAxiosError(error) || !error.response) {
    return new NetworkError();
  }
  const { status, data } = error.response;
  if (!isApiResponse(data)) {
    return new NetworkError("서버 응답을 읽을 수 없어요");
  }
  if (status === 401) {
    return new AuthError(data.message);
  }
  return new ApiError(status, data.code, data.message);
}
```

### axios 클라이언트와 재발급

```ts
// web/src/lib/api/client.ts
import axios, { type InternalAxiosRequestConfig } from "axios";
import { getCsrfToken } from "next-auth/react";
import { toAppError } from "./errors";
import type { ApiResponse } from "./types";

// 브라우저는 채널계를 직접 부르지 않는다. Next 라우트 핸들러(/api/bank)가 세션의 access token 을 붙여 넘긴다
export const http = axios.create({ baseURL: "/api/bank", timeout: 30_000 });

let refreshing: Promise<void> | null = null;

// 함정: refresh token 은 한 번 쓰면 바뀌고, 같은 토큰을 다시 쓰면 서버가 그 사용자의 토큰을 모두 끊는다.
// 만료 직후 요청 여러 개가 각자 재발급하면 로그아웃되므로 탭 안에서는 진행 중인 재발급 하나를 같이 기다리고,
// 탭 사이는 Web Locks 로 줄 세운다. 뒤 탭은 앞 탭이 바꾼 쿠키를 보내 jwt 콜백이 재발급을 건너뛴다
async function refreshOnce() {
  const csrfToken = await getCsrfToken();
  await axios.post("/api/auth/session", { csrfToken, data: { refresh: true } }, { timeout: 10_000 });
}

function refreshSession(): Promise<void> {
  refreshing ??= (async () => {
    await navigator.locks.request("pocket-bank-refresh", refreshOnce);
  })().finally(() => {
    refreshing = null;
  });
  return refreshing;
}

type RetriableConfig = InternalAxiosRequestConfig & { _retried?: boolean };

http.interceptors.response.use(undefined, async (error) => {
  const config = error.config as RetriableConfig | undefined;
  if (error.response?.status === 401 && error.response.data?.code === "TOKEN_EXPIRED" && config && !config._retried) {
    config._retried = true;
    try {
      await refreshSession();
    } catch (refreshError) {
      throw toAppError(refreshError);
    }
    // 같은 config 로 다시 보내 멱등키도 같다. 앞 요청이 처리됐어도 두 번 처리되지 않는다
    return http(config);
  }
  throw toAppError(error);
});

export async function get<T>(url: string, params?: Record<string, unknown>): Promise<T> {
  const response = await http.get<ApiResponse<T>>(url, { params });
  return response.data.data;
}

export async function post<T>(url: string, body: unknown, idempotencyKey?: string): Promise<T> {
  const response = await http.post<ApiResponse<T>>(url, body, {
    headers: idempotencyKey ? { "Idempotency-Key": idempotencyKey } : undefined,
  });
  return response.data.data;
}
```

- 재시도는 같은 config 로 보내 멱등키가 같다. 채널계 401 은 처리 전에 거절된 것이라 다시 보내도 안전하다.
- 재발급 실패도 `toAppError` 를 거친다. 없으면 axios 원문 에러가 화면에 나온다.

### next-auth 설정

```ts
// web/src/lib/auth/options.ts
import type { NextAuthOptions } from "next-auth";
import CredentialsProvider from "next-auth/providers/credentials";

const CHANNEL = process.env.CHANNEL_API_URL ?? "http://127.0.0.1:8080";

type AuthTokens = {
  accessToken: string;
  accessTokenExpiresAt: string;
  refreshToken: string;
  refreshTokenExpiresAt: string;
};

async function channelAuth(path: string, body: unknown): Promise<AuthTokens | null> {
  const response = await fetch(`${CHANNEL}/api/auth/${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    cache: "no-store",
    signal: AbortSignal.timeout(5_000),
  });
  if (!response.ok) {
    return null;
  }
  return (await response.json()).data as AuthTokens;
}

// 토큰은 암호화된 세션 쿠키(JWT)에만 둔다. session 콜백으로 브라우저에 내보내지 않는다
export const authOptions: NextAuthOptions = {
  session: { strategy: "jwt", maxAge: 14 * 24 * 60 * 60 },
  pages: { signIn: "/login" },
  providers: [
    CredentialsProvider({
      credentials: { loginId: {}, password: {} },
      async authorize(credentials) {
        const tokens = await channelAuth("login", {
          loginId: credentials?.loginId,
          password: credentials?.password,
        });
        return tokens ? { id: credentials!.loginId, name: credentials!.loginId, ...tokens } : null;
      },
    }),
  ],
  callbacks: {
    // 함정: 재발급은 trigger === "update"(브라우저가 POST /api/auth/session 으로 부른 경우)에서만 한다.
    // 서버 컴포넌트의 getServerSession 은 바뀐 쿠키를 저장하지 못해, 거기서 재발급하면 새 refresh token 을 잃고
    // 다음 요청이 옛 토큰을 다시 써 서버가 재사용으로 보고 모든 토큰을 끊는다
    async jwt({ token, user, trigger }) {
      if (user) {
        const tokens = user as unknown as AuthTokens;
        return {
          ...token,
          accessToken: tokens.accessToken,
          accessTokenExpiresAt: Date.parse(tokens.accessTokenExpiresAt),
          refreshToken: tokens.refreshToken,
          error: undefined,
        };
      }
      if (trigger !== "update" || Date.now() < (token.accessTokenExpiresAt as number) - 30_000) {
        return token;
      }
      const tokens = await channelAuth("refresh", { refreshToken: token.refreshToken });
      if (!tokens) {
        return { ...token, error: "RefreshFailed" };
      }
      return {
        ...token,
        accessToken: tokens.accessToken,
        accessTokenExpiresAt: Date.parse(tokens.accessTokenExpiresAt),
        refreshToken: tokens.refreshToken,
      };
    },
    async session({ session, token }) {
      return { ...session, user: { name: token.name }, error: token.error };
    },
  },
  events: {
    async signOut({ token }) {
      if (token?.refreshToken) {
        await fetch(`${CHANNEL}/api/auth/logout`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ refreshToken: token.refreshToken }),
        }).catch(() => undefined);
      }
    },
  },
};
```

- 서버 컴포넌트의 `getServerSession` 과 프록시의 `getToken` 은 쿠키를 읽기만 한다. 거기서 재발급하면 새 refresh token 을 잃고 다음 요청이 옛 토큰을 써 모든 토큰이 폐기된다.

### 멱등키

```ts
// web/src/features/accounts/idempotency.ts
import { ApiError } from "@/lib/api/errors";

// 성공했거나 업무 규칙으로 확실히 거절됐을 때만 다음 제출에 새 멱등키를 쓴다.
// 함정: 409(같은 키의 앞 요청이 아직 처리 중)·5xx·연결 오류·로그인 풀림은 앞 요청이 반영됐을 수 있다. 새 키로 보내면 이중 처리된다
export function isSettled(error: unknown): boolean {
  if (!error) {
    return true;
  }
  return (
    error instanceof ApiError &&
    error.status >= 400 &&
    error.status < 500 &&
    error.status !== 401 &&
    error.status !== 409 &&
    error.code !== "IDEMPOTENCY_KEY_REUSED"
  );
}
```

```ts
// web/src/features/accounts/use-idempotency-key.ts
import { useState } from "react";
import { isSettled } from "./idempotency";

// 제출 한 번에 키 하나. 결과를 모르면(uncertain) 키와 입력을 그대로 묶어 두고 같은 내용으로만 다시 보내게 한다
export function useIdempotencyKey() {
  const [key, setKey] = useState(() => crypto.randomUUID());
  const [uncertain, setUncertain] = useState(false);
  const renew = () => {
    setKey(crypto.randomUUID());
    setUncertain(false);
  };
  const settle = (error: unknown) => {
    if (isSettled(error)) {
      renew();
    } else {
      setUncertain(true);
    }
  };
  return { key, uncertain, settle, renew };
}
```

### 전역 에러 처리

```tsx
// web/src/lib/query.tsx
"use client";

import { QueryClient, isServer } from "@tanstack/react-query";
import { signOut } from "next-auth/react";
import { overlay } from "overlay-kit";
import { toast } from "sonner";
import { AlertModal } from "@/components/alert-modal";
import { ApiError, AuthError, NetworkError } from "./api/errors";

function makeQueryClient() {
  return new QueryClient({
    defaultOptions: {
      // 처음 불러오기 실패만 에러 바운더리(error.tsx)로 올린다. 이미 보이는 화면은 백그라운드 재조회가 실패해도 유지한다
      queries: { throwOnError: (_error, query) => query.state.data === undefined, retry: false },
      // 개별 useMutation 에 onError 가 있으면 이것 대신 그쪽이 돈다. 일부만 다르게 할 땐 그 안에서 handleMutationError 로 넘긴다
      mutations: { retry: false, onError: (error) => handleMutationError(error) },
    },
  });
}

let browserClient: QueryClient | undefined;

export function getQueryClient() {
  if (isServer) {
    return makeQueryClient();
  }
  browserClient ??= makeQueryClient();
  return browserClient;
}

// 같은 탭에서 다른 사용자가 로그인할 때 앞 사용자의 잔액이 캐시에서 보이지 않게 비운다
export function signOutAndClear() {
  getQueryClient().clear();
  return signOut({ callbackUrl: "/login" });
}

export function handleMutationError(error: unknown) {
  if (error instanceof AuthError) {
    toast.error(error.message);
    void signOutAndClear();
    return;
  }
  // 돈이 움직였는지 모른다. 실패라고 하지 않고 잔액·내역을 다시 불러와 확인하게 한다
  if (error instanceof NetworkError || (error instanceof ApiError && error.outcomeUnknown)) {
    void getQueryClient().invalidateQueries();
    overlay.open(({ isOpen, close }) => (
      <AlertModal
        open={isOpen}
        onClose={close}
        title="처리 결과를 확인하고 있어요"
        description={`${error.message}. 잔액과 거래 내역을 확인한 뒤, 반영되지 않았으면 같은 화면에서 다시 보내 주세요.`}
      />
    ));
    return;
  }
  toast.error(error instanceof ApiError ? error.message : "알 수 없는 오류가 발생했어요");
}
```

### 나머지 파일

| 파일 | 내용 |
|---|---|
| `app/api/auth/[...nextauth]/route.ts` | next-auth 핸들러 |
| `app/api/signup/route.ts` | 가입을 채널계로 넘기고 토큰은 버린 채 결과만 돌려준다. 로그인은 이어서 next-auth 로 |
| `app/(bank)/layout.tsx` | 세션 없으면 `/login`, 로그인 아이디·로그아웃 |
| `app/(bank)/error.tsx` | 처음 조회 실패 화면. `QueryErrorResetBoundary` 를 함께 리셋해야 "다시 시도"가 실제로 다시 부른다 |
| `app/(bank)/accounts/page.tsx` | 내 계좌 목록 + 계좌 열기 |
| `app/(bank)/accounts/[accountNumber]/page.tsx` | 잔액·입금·송금·최근 거래 20건. 결과 모름이면 입력을 잠그고 "거래 내역을 확인했고 새로 보낼게요"로만 새 키. 금액은 숫자·쉼표만 받고 `10000.50` 같은 붙여넣기는 거부 |
| `app/login/page.tsx`, `app/signup/page.tsx`, `components/*` | 로그인·가입 폼, 결과 모름 모달, 로그아웃 버튼 |
| `features/accounts/api.ts` | 조회 `queryOptions`, 입금·송금·개설 mutation. 성공하면 `["accounts"]` 를 무효화해 잔액·내역을 서버 값으로 다시 읽는다 |
| `lib/api/types.ts`, `lib/format.ts`, `types/next-auth.d.ts` | 응답 타입, 원 표시, 세션 타입 |
| `next.config.ts` | `cacheComponents`·`partialPrefetching` 끔 |
| `.gitignore` | `!.env.example` (기본 `.env*` 가 예시 파일까지 막았다) |
| `.env.example` | `CHANNEL_API_URL`, `NEXTAUTH_URL`, `NEXTAUTH_SECRET`(빈 값). 실제 값은 커밋하지 않는 `.env.local` |
| `package.json`, `vitest.config.ts` | 의존성, `typecheck`·`test` 스크립트, `@/` 별칭 |

## 테스트

| 테스트 | 확인하는 것 |
|---|---|
| `lib/api/errors.test.ts` (5) | 규격 실패 응답의 code·message, 결과 모름 구분, 401 → `AuthError`, HTML 500·응답 없음 → `NetworkError` |
| `features/accounts/idempotency.test.ts` (12) | 성공·잔액 부족·계좌 없음·금액 오류만 새 키. 결과 모름·409·503·500·`IDEMPOTENCY_KEY_REUSED`·연결 오류·로그인 풀림·분류 안 된 오류는 같은 키 |

## 검증

- `pnpm typecheck && pnpm lint && pnpm test && pnpm build`: 종료 코드 0 (테스트 17개)
- `./gradlew check`: 종료 코드 0 (백엔드는 바뀌지 않았다)
- 재현 → 수정
  - 경로 조작: 로그인 쿠키로 `GET /api/bank/accounts/..%2F..%2F.well-known%2Fjwks.json` 이 채널계 JWKS 를 돌려줌 → 조각 검사 뒤 404. `..%2Fauth%2Frefresh`, `accounts%2F..%2Fauth` 도 404
  - 멱등키: 409 `CONCURRENT_TRANSACTION`·503 `SERVICE_BUSY`·500·422 `IDEMPOTENCY_KEY_REUSED` 에서 키를 바꾸던 4건 실패 → 통과
- 실제 연결(docker compose 백엔드 + `pnpm start`, 사용자 2명, curl)

| 확인 | 결과 |
|---|---|
| 가입 → 로그인 | 201 → 302 |
| `GET /api/auth/session` | `{"user":{"name":...},"expires":...}`, 토큰 없음 |
| A·B 계좌 개설 | 201, 잔액 0 |
| A 입금 50,000 → B 로 20,000 송금 | 200, A 30,000 |
| 같은 키로 송금 다시 | 같은 거래번호, 잔액 그대로 |
| 잔액 넘는 송금 | 422 `INSUFFICIENT_BALANCE` "잔액이 부족합니다" |
| `Origin` 없는 POST | 403 `FORBIDDEN` |
| B 가 `X-Customer-Id` 를 위조해 A 내역 조회 | 404 `ACCOUNT_NOT_FOUND` |
| 로그인 없이 조회 | 401 `SESSION_EXPIRED` |
| 계좌 외 경로 `/api/bank/auth/logout` | 404 |
| 목록 | A 는 A 계좌만 30,000, B 는 B 계좌만 20,000 |
| A 내역 | `TRANSFER_OUT 20000`, `DEPOSIT 50000` |
| csrfToken 없이 `POST /api/auth/session` | 400 |
| 화면 `/`·`/login`·`/signup`·`/accounts`·`/accounts/{번호}` | 307·200·200·200·200 |
| 응답 헤더 | `cache-control: no-store` |

- 재발급(access token 15분 만료 뒤, curl 쿠키 파일로)

| 확인 | 결과 |
|---|---|
| 만료된 쿠키로 조회 | 401 `TOKEN_EXPIRED` (프록시가 만료 10초 전부터 채널계에 보내지 않고 재발급을 요청) |
| csrfToken 을 실어 `POST /api/auth/session` | 200, 새 쿠키 |
| 새 쿠키로 조회 | 200 |
| 새 쿠키로 한 번 더 갱신 | 200, 조회 200 (아직 유효해 재발급하지 않음) |
| 재발급 전에 복사해 둔 옛 쿠키로 갱신(잠금 없이 다른 탭이 옛 refresh 를 쓴 경우) | 세션에 `"error":"RefreshFailed"`. 채널계가 재사용으로 보고 그 사용자의 refresh 를 모두 폐기 — Web Locks 로 막으려는 상황이 실제로 로그아웃을 일으킴을 확인 |
| 폐기 뒤 새 쿠키로 조회 | 200. access token 은 만료(최대 15분)까지 유효하고 다음 재발급에서 끊긴다(22-1 설계대로) |

- Web Locks 로 탭 두 개가 줄 서는지는 브라우저에서 확인하지 않았다(curl 은 탭이 없다)

- 서브 에이전트(반례만 찾는 2개): 아래 검토 결과에 반영

## 검토 결과

- **MUST FIX (고침)**
  1. 프록시 경로 조작으로 채널계의 accounts 밖 경로 호출
  2. 멱등키를 409·503·500·`IDEMPOTENCY_KEY_REUSED` 에서도 바꿈. 프록시 10초 < 채널계 대기 12~20초라 처리 중인 송금이 결과 모름이 되고, 같은 키로 다시 보내면 앞 요청의 선점 행을 기다리다 409 → 새 키 → 이중 송금 가능
- **SHOULD IMPROVE (고침)**: 프록시 타임아웃 25초·axios 30초, 결과 모름이면 입력 잠금, 재발급 경로 타임아웃(채널계 5초·세션 갱신 10초)과 에러 변환, `Cache-Control: no-store`, 로그인·로그아웃 때 쿼리 캐시 비우기, `error.tsx` 다시 시도에 `QueryErrorResetBoundary`, 백그라운드 재조회 실패는 화면 유지, 금액 붙여넣기 거부, 없는 계좌면 입금·송금 폼 숨김
- **ALTERNATIVE**: 채널계 401 이 만료가 아닌 이유(서명 키 교체)면 재발급을 건너뛰고 로그아웃된다. 강제 재발급 플래그로 바꿀 수 있다. `MutationCache.onError` 는 로깅·Sentry 처럼 항상 돌아도 되는 일에 쓴다
- **DEFER**
  - 채널계가 잠깐 끊긴 순간 재발급하면 로그아웃된다(fetch 예외면 next-auth 가 세션 쿠키를 지우고, 5xx 면 `RefreshFailed`). 401 과 일시 장애를 구분해야 한다
  - 재발급 응답이 브라우저에 닿기 전에 끊기면(새로고침·탭 닫기) 쿠키에 옛 refresh 가 남아 다음 재발급이 재사용으로 판정된다. 서버에 직전 토큰 짧은 유예를 두는 방법이 있다
  - 탭 A 재발급 중 탭 B 로그아웃이면 A 의 Set-Cookie 가 세션을 되살릴 수 있다(코드로만 추론)
  - `useSession`·`SessionProvider` 를 붙이면 `GET /api/auth/session` 도 쿠키를 다시 써 탭 간 경쟁이 생긴다. 지금은 쓰지 않는다
  - 멱등키가 컴포넌트 state 라 결과 모름 뒤 새로고침하면 사라진다. `sessionStorage` 보관이 대안
  - `navigator.locks` 는 보안 컨텍스트(https·localhost)에서만 있다. LAN IP 로 http 접속하면 재발급이 실패한다
  - `NEXTAUTH_URL` 과 다른 호스트(`127.0.0.1:3000`)로 열면 모든 POST 가 403
  - 프록시가 `Retry-After` 를 넘기지 않는다. 금액이 JS 안전 정수(약 9천조)를 넘으면 정확하지 않다(서버 최대 잔액은 더 크다)
- **KEEP**: 브라우저에 토큰 없음, open redirect 없음(`callbackUrl` 이 같은 출처로 고정), 넘기는 헤더는 멱등키뿐, 401 재시도는 한 번(`_retried`), 서버 컴포넌트는 재발급하지 않음

## 바뀐 파일

- `ROADMAP.md`: 22 ✅, 22-3 완료와 결정
- `docs/changes/22-auth-3-web.md`: 이 문서
- `web/` 새 폴더(위 표)
- `docs/changes/22-auth-2-account-owner.md`: 로컬 실행 확인 절(앞 작업, 아직 커밋 안 함)

## 실행

```bash
docker compose --profile apps up -d      # 백엔드
cd web && cp .env.example .env.local     # NEXTAUTH_SECRET 에 openssl rand -base64 32
pnpm install && pnpm dev                 # http://localhost:3000
```

## 남은 작업

위 DEFER. 브라우저에서 직접 눌러 본 확인(토스트·모달 표시, 탭 두 개 동시 재발급)은 하지 않았다. curl 로 서버 쪽 동작만 확인했다.
