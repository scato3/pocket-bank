import { getServerSession } from "next-auth";
import Link from "next/link";
import { redirect } from "next/navigation";
import { LogoutButton } from "@/components/logout-button";
import { authOptions } from "@/lib/auth/options";

export default async function BankLayout({ children }: { children: React.ReactNode }) {
  const session = await getServerSession(authOptions);
  if (!session || session.error) {
    redirect("/login");
  }
  return (
    <div className="mx-auto max-w-xl p-6">
      <header className="mb-6 flex items-center justify-between">
        <Link href="/accounts" className="text-xl font-bold">
          pocket-bank
        </Link>
        <div className="flex items-center gap-3 text-sm">
          <span>{session.user?.name}</span>
          <LogoutButton />
        </div>
      </header>
      {children}
    </div>
  );
}
