"use client";

import { useMutation } from "@tanstack/react-query";
import axios from "axios";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { signIn } from "next-auth/react";
import { AuthForm } from "@/components/auth-form";
import { toAppError } from "@/lib/api/errors";
import { getQueryClient } from "@/lib/query";

export default function SignupPage() {
  const router = useRouter();
  const signup = useMutation({
    mutationFn: async ({ loginId, password }: { loginId: string; password: string }) => {
      try {
        await axios.post("/api/signup", { loginId, password });
      } catch (error) {
        throw toAppError(error);
      }
      await signIn("credentials", { loginId, password, redirect: false });
    },
    onSuccess: () => {
      getQueryClient().clear();
      router.replace("/accounts");
      router.refresh();
    },
  });
  return (
    <AuthForm
      title="가입"
      submitLabel="가입하기"
      pending={signup.isPending}
      onSubmit={(loginId, password) => signup.mutate({ loginId, password })}
      footer={<Link href="/login">이미 가입했으면 로그인</Link>}
    />
  );
}
