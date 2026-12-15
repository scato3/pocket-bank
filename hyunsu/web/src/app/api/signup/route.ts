const CHANNEL = process.env.CHANNEL_API_URL ?? "http://127.0.0.1:8080";

// 가입은 채널계가 토큰까지 주지만 브라우저에는 결과만 돌려준다. 로그인은 이어서 next-auth 로 한다
export async function POST(request: Request) {
  try {
    const response = await fetch(`${CHANNEL}/api/auth/signup`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: await request.text(),
      cache: "no-store",
    });
    const body = await response.json();
    return Response.json({ code: body.code, message: body.message, data: null }, { status: response.status });
  } catch {
    return Response.json({ code: "SERVICE_BUSY", message: "지금은 가입할 수 없습니다", data: null }, { status: 503 });
  }
}
