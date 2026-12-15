import type { NextAuthOptions } from "next-auth";
import CredentialsProvider from "next-auth/providers/credentials";

const CHANNEL = process.env.CHANNEL_API_URL ?? "http://127.0.0.1:8080";

type AuthTokens = {
  accessToken: string;
  accessTokenExpiresAt: string;
  refreshToken: string;
  refreshTokenExpiresAt: string;
};

async function channelAuth(path: string, body: unknown): Promise<AuthTokens | null> {
  const response = await fetch(`${CHANNEL}/api/auth/${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    cache: "no-store",
    signal: AbortSignal.timeout(5_000),
  });
  if (!response.ok) {
    return null;
  }
  return (await response.json()).data as AuthTokens;
}

// 토큰은 암호화된 세션 쿠키(JWT)에만 둔다. session 콜백으로 브라우저에 내보내지 않는다
export const authOptions: NextAuthOptions = {
  session: { strategy: "jwt", maxAge: 14 * 24 * 60 * 60 },
  pages: { signIn: "/login" },
  providers: [
    CredentialsProvider({
      credentials: { loginId: {}, password: {} },
      async authorize(credentials) {
        const tokens = await channelAuth("login", {
          loginId: credentials?.loginId,
          password: credentials?.password,
        });
        return tokens ? { id: credentials!.loginId, name: credentials!.loginId, ...tokens } : null;
      },
    }),
  ],
  callbacks: {
    // 함정: 재발급은 trigger === "update"(브라우저가 POST /api/auth/session 으로 부른 경우)에서만 한다.
    // 서버 컴포넌트의 getServerSession 은 바뀐 쿠키를 저장하지 못해, 거기서 재발급하면 새 refresh token 을 잃고
    // 다음 요청이 옛 토큰을 다시 써 서버가 재사용으로 보고 모든 토큰을 끊는다
    async jwt({ token, user, trigger }) {
      if (user) {
        const tokens = user as unknown as AuthTokens;
        return {
          ...token,
          accessToken: tokens.accessToken,
          accessTokenExpiresAt: Date.parse(tokens.accessTokenExpiresAt),
          refreshToken: tokens.refreshToken,
          error: undefined,
        };
      }
      if (trigger !== "update" || Date.now() < (token.accessTokenExpiresAt as number) - 30_000) {
        return token;
      }
      const tokens = await channelAuth("refresh", { refreshToken: token.refreshToken });
      if (!tokens) {
        return { ...token, error: "RefreshFailed" };
      }
      return {
        ...token,
        accessToken: tokens.accessToken,
        accessTokenExpiresAt: Date.parse(tokens.accessTokenExpiresAt),
        refreshToken: tokens.refreshToken,
      };
    },
    async session({ session, token }) {
      return { ...session, user: { name: token.name }, error: token.error };
    },
  },
  events: {
    async signOut({ token }) {
      if (token?.refreshToken) {
        await fetch(`${CHANNEL}/api/auth/logout`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ refreshToken: token.refreshToken }),
        }).catch(() => undefined);
      }
    },
  },
};
