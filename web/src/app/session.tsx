import { createContext, useContext, useEffect, type ReactNode } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, ApiError, onUnauthorized } from "../api/client";
import type { Membership, Role, SessionView } from "../api/types";

const order: Role[] = ["VIEWER", "OPERATOR", "REVIEWER", "ADMIN"];

export function atLeast(role: Role, required: Role): boolean {
  return order.indexOf(role) >= order.indexOf(required);
}

export const sessionKey = ["session"] as const;

export function useSession() {
  return useQuery({
    queryKey: sessionKey,
    queryFn: async () => {
      try {
        return await api<SessionView>("/api/auth/session");
      } catch (e) {
        if (e instanceof ApiError && e.status === 401) return null;
        throw e;
      }
    },
    staleTime: 60_000,
    retry: (count, e) => !(e instanceof ApiError && e.status < 500) && count < 2,
  });
}

/** Drops cached data and returns to sign-in when any API call reports an expired session. */
export function SessionWatcher() {
  const qc = useQueryClient();
  useEffect(
    () =>
      onUnauthorized(() => {
        qc.setQueryData(sessionKey, null);
        qc.removeQueries({ predicate: (q) => q.queryKey[0] !== "session" });
      }),
    [qc],
  );
  return null;
}

export interface WorkspaceCtx extends Membership {
  user: SessionView["user"];
  demoMode: boolean;
  can: (required: Role) => boolean;
  base: string;
}

const Ctx = createContext<WorkspaceCtx | null>(null);

export function WorkspaceProvider({ value, children }: { value: WorkspaceCtx; children: ReactNode }) {
  return <Ctx.Provider value={value}>{children}</Ctx.Provider>;
}

export function useWorkspace(): WorkspaceCtx {
  const ctx = useContext(Ctx);
  if (!ctx) throw new Error("useWorkspace outside WorkspaceProvider");
  return ctx;
}

/** API path under the current workspace. */
export function useWsPath() {
  const ws = useWorkspace();
  return (path: string) => `/api/workspaces/${ws.workspaceId}${path}`;
}
