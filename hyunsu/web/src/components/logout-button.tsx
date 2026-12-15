"use client";

import { signOutAndClear } from "@/lib/query";

export function LogoutButton() {
  return (
    <button className="rounded border px-2 py-1" onClick={() => signOutAndClear()}>
      로그아웃
    </button>
  );
}
