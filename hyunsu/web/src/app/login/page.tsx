"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { signIn } from "next-auth/react";
import { useState } from "react";
import { toast } from "sonner";
import { AuthForm } from "@/components/auth-form";
import { getQueryClient } from "@/lib/query";

export default function LoginPage() {
  const router = useRouter();
  const [pending, setPending] = useState(false);
  return (
    <AuthForm
      title="로그인"
      submitLabel="로그인"
      pending={pending}
      onSubmit={async (loginId, password) => {
        setPending(true);
        const result = await signIn("credentials", { loginId, password, redirect: false });
        setPending(false);
        if (!result?.ok) {
          toast.error("아이디 또는 비밀번호를 확인해 주세요");
          return;
        }
        getQueryClient().clear();
        router.replace("/accounts");
        router.refresh();
      }}
      footer={<Link href="/signup">처음이면 가입하기</Link>}
    />
  );
}
