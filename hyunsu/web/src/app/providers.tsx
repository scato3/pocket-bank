"use client";

import { QueryClientProvider } from "@tanstack/react-query";
import { OverlayProvider } from "overlay-kit";
import { Toaster } from "sonner";
import { getQueryClient } from "@/lib/query";

export function Providers({ children }: { children: React.ReactNode }) {
  const queryClient = getQueryClient();
  return (
    <QueryClientProvider client={queryClient}>
      <OverlayProvider>
        {children}
        <Toaster position="top-center" richColors />
      </OverlayProvider>
    </QueryClientProvider>
  );
}
