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
