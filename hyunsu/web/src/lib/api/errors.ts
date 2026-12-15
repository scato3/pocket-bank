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
