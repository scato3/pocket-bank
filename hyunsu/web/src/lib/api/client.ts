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
