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
