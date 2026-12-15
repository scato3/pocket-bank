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
