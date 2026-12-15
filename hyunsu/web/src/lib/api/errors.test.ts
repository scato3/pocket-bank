import { AxiosError, AxiosHeaders } from "axios";
import { describe, expect, it } from "vitest";
import { ApiError, AuthError, NetworkError, toAppError } from "./errors";

function axiosErrorWith(status: number, data: unknown) {
  const config = { headers: new AxiosHeaders() };
  return new AxiosError("failed", "ERR_BAD_RESPONSE", config, null, {
    status,
    statusText: "",
    headers: {},
    config,
    data,
  });
}

describe("toAppError", () => {
  it("서버 규격 실패 응답은 code·message 를 그대로 싣는다", () => {
    const error = toAppError(
      axiosErrorWith(422, { code: "INSUFFICIENT_BALANCE", message: "잔액이 부족합니다", data: null }),
    );

    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({ status: 422, code: "INSUFFICIENT_BALANCE", message: "잔액이 부족합니다" });
  });

  it("결과 모름은 실패와 구분된다", () => {
    const error = toAppError(
      axiosErrorWith(503, { code: "OUTCOME_UNKNOWN", message: "처리 결과를 확인하지 못했습니다", data: null }),
    );

    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).outcomeUnknown).toBe(true);
  });

  it("401 은 로그인 오류다", () => {
    const error = toAppError(axiosErrorWith(401, { code: "SESSION_EXPIRED", message: "다시 로그인해 주세요", data: null }));

    expect(error).toBeInstanceOf(AuthError);
  });

  it("규격이 아닌 응답(프록시의 HTML 500 등)은 결과를 모르는 연결 오류다", () => {
    expect(toAppError(axiosErrorWith(500, "<html>error</html>"))).toBeInstanceOf(NetworkError);
  });

  it("응답이 없으면 연결 오류다", () => {
    expect(toAppError(new AxiosError("timeout", "ECONNABORTED"))).toBeInstanceOf(NetworkError);
  });
});
