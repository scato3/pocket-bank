"use client";

import { useState } from "react";

type Props = {
  title: string;
  submitLabel: string;
  pending: boolean;
  onSubmit: (loginId: string, password: string) => void;
  footer: React.ReactNode;
};

export function AuthForm({ title, submitLabel, pending, onSubmit, footer }: Props) {
  const [loginId, setLoginId] = useState("");
  const [password, setPassword] = useState("");
  return (
    <main className="mx-auto mt-24 w-80">
      <h1 className="mb-6 text-2xl font-bold">{title}</h1>
      <form
        className="flex flex-col gap-3"
        onSubmit={(event) => {
          event.preventDefault();
          onSubmit(loginId, password);
        }}
      >
        <input
          className="rounded-lg border px-3 py-2"
          placeholder="아이디 (영문 소문자·숫자 4~20자)"
          value={loginId}
          onChange={(event) => setLoginId(event.target.value)}
          autoComplete="username"
        />
        <input
          className="rounded-lg border px-3 py-2"
          type="password"
          placeholder="비밀번호 (8~64자)"
          value={password}
          onChange={(event) => setPassword(event.target.value)}
          autoComplete={submitLabel === "가입하기" ? "new-password" : "current-password"}
        />
        <button className="rounded-lg bg-blue-600 py-2 text-white disabled:opacity-50" disabled={pending}>
          {submitLabel}
        </button>
      </form>
      <div className="mt-4 text-sm text-gray-600">{footer}</div>
    </main>
  );
}
