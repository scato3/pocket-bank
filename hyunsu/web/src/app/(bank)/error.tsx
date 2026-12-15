"use client";

import { useQueryErrorResetBoundary } from "@tanstack/react-query";
import { AuthError } from "@/lib/api/errors";
import { signOutAndClear } from "@/lib/query";

export default function BankError({ error, reset }: { error: Error; reset: () => void }) {
  const queryReset = useQueryErrorResetBoundary();
  const auth = error instanceof AuthError || error.name === "AuthError";
  return (
    <div className="rounded-xl bg-white p-6 shadow">
      <p className="mb-4">{error.message || "화면을 불러오지 못했어요"}</p>
      <button
        className="rounded-lg bg-blue-600 px-4 py-2 text-white"
        onClick={() => {
          if (auth) {
            void signOutAndClear();
            return;
          }
          queryReset.reset();
          reset();
        }}
      >
        {auth ? "다시 로그인" : "다시 시도"}
      </button>
    </div>
  );
}
