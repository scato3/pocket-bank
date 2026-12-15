import { describe, expect, it } from "vitest";
import { ApiError, AuthError, NetworkError } from "@/lib/api/errors";
import { isSettled } from "./idempotency";

describe("isSettled: 다음 제출에 새 멱등키를 써도 되는가", () => {
  it.each([
    ["성공", undefined],
    ["잔액 부족", new ApiError(422, "INSUFFICIENT_BALANCE", "잔액이 부족합니다")],
    ["계좌 없음", new ApiError(404, "ACCOUNT_NOT_FOUND", "계좌를 찾을 수 없습니다")],
    ["금액 오류", new ApiError(400, "INVALID_AMOUNT", "금액을 확인해 주세요")],
  ])("%s 면 처리가 끝났다", (_name, error) => {
    expect(isSettled(error)).toBe(true);
  });

  it.each([
    ["결과 모름", new ApiError(503, "OUTCOME_UNKNOWN", "")],
    ["앞 요청이 아직 처리 중(같은 키 선점 대기)", new ApiError(409, "CONCURRENT_TRANSACTION", "")],
    ["일시적으로 처리 불가", new ApiError(503, "SERVICE_BUSY", "")],
    ["서버 오류", new ApiError(500, "INTERNAL_ERROR", "")],
    ["결과 모름 뒤 내용을 바꿔 같은 키로 보냄", new ApiError(422, "IDEMPOTENCY_KEY_REUSED", "")],
    ["연결 오류", new NetworkError()],
    ["로그인 풀림", new AuthError()],
    ["분류 안 된 오류", new Error("x")],
  ])("%s 면 같은 키를 유지한다", (_name, error) => {
    expect(isSettled(error)).toBe(false);
  });
});
