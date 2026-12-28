import { useQuery } from "@tanstack/react-query";
import { api } from "../api/client";
import type { WorkspaceSettings } from "../api/types";
import { useWorkspace } from "./session";

/** Workspace settings, cached for the session (currencies, limits, members). */
export function useSettings() {
  const ws = useWorkspace();
  return useQuery({
    queryKey: ["settings", ws.workspaceId],
    queryFn: () => api<WorkspaceSettings>(`/api/workspaces/${ws.workspaceId}/settings`),
    staleTime: 300_000,
  });
}

/** Minor-unit scale for a currency code; defaults to 2 until settings load. */
export function useScale() {
  const settings = useSettings();
  return (code: string) => settings.data?.currencies.find((c) => c.code === code)?.scale ?? 2;
}
