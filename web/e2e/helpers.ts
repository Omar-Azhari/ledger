/// <reference lib="dom" />
import { expect, type Page } from "@playwright/test";

/** Sandbox password for the seeded demo users. Never a real credential; see README. */
export const DEMO_PASSWORD = process.env.LEDGER_DEMO_PASSWORD ?? "sandbox-demo-2026";

export const USERS = {
  admin: "ada.okafor@aldermoor.test",
  reviewer: "ravi.menon@aldermoor.test",
  operator: "lena.fischer@aldermoor.test",
  viewer: "sam.ortiz@aldermoor.test",
  otherTenant: "mira.kowalski@kestrel.test",
} as const;

export const WS = "/w/aldermoor-sandbox";

export async function signIn(page: Page, email: string): Promise<void> {
  await page.goto("/sign-in");
  await page.getByLabel("E-mail").fill(email);
  await page.getByLabel("Password").fill(DEMO_PASSWORD);
  await page.getByRole("button", { name: "Sign in", exact: true }).click();
  await expect(page.getByRole("heading", { level: 1 })).toBeVisible();
  await expect(page).toHaveURL(/\/w\/[a-z-]+\/overview/);
}

export async function signOut(page: Page): Promise<void> {
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page).toHaveURL(/\/sign-in/);
}

/** Calls the API from inside the signed-in page, with the session cookie and the CSRF header. */
export async function apiCall<T = unknown>(
  page: Page,
  path: string,
  init: { method?: string; body?: unknown; headers?: Record<string, string> } = {},
): Promise<{ status: number; headers: Record<string, string>; body: T }> {
  return page.evaluate(
    async ({ path, init }) => {
      const xsrf = document.cookie
        .split("; ")
        .find((c) => c.startsWith("XSRF-TOKEN="))
        ?.slice("XSRF-TOKEN=".length);
      const res = await fetch(path, {
        method: init.method ?? "GET",
        credentials: "same-origin",
        headers: {
          Accept: "application/json",
          ...(init.body !== undefined ? { "Content-Type": "application/json" } : {}),
          ...(xsrf ? { "X-XSRF-TOKEN": decodeURIComponent(xsrf) } : {}),
          ...(init.headers ?? {}),
        },
        body: init.body !== undefined ? JSON.stringify(init.body) : undefined,
      });
      const text = await res.text();
      const headers: Record<string, string> = {};
      res.headers.forEach((v, k) => (headers[k] = v));
      return { status: res.status, headers, body: text ? JSON.parse(text) : null };
    },
    { path, init },
  ) as Promise<{ status: number; headers: Record<string, string>; body: T }>;
}

export function uniqueMemo(prefix: string): string {
  return `${prefix} ${Date.now().toString(36)}`;
}

/** Opens the new transfer drawer and fills it. Account options are matched by their code. */
export async function fillTransfer(page: Page, from: string, to: string, amount: string, memo: string): Promise<void> {
  const drawer = page.getByRole("dialog", { name: "New transfer" });
  await expect(drawer).toBeVisible();
  await selectByCode(drawer.getByLabel("From"), from);
  await selectByCode(drawer.getByLabel("To"), to);
  await drawer.getByLabel("Amount").fill(amount);
  await drawer.getByLabel("Memo").fill(memo);
}

async function selectByCode(select: ReturnType<Page["getByLabel"]>, code: string): Promise<void> {
  // Options arrive with the accounts query; wait for the one we need before reading values.
  await expect(select.locator("option", { hasText: code })).toHaveCount(1);
  const value = await select.locator("option").evaluateAll(
    (options, code) => (options as HTMLOptionElement[]).find((o) => o.textContent?.includes(code))?.value ?? null,
    code,
  );
  if (!value) throw new Error(`No account option with code ${code}`);
  await select.selectOption(value);
}

export interface TestAccount {
  id: string;
  code: string;
  name: string;
}

/**
 * Creates and funds fresh USD customer accounts through the API (the caller must be an admin).
 * Fresh accounts keep each run independent of the risk rules' per-account history (velocity,
 * new counterparty) left by earlier runs.
 */
export async function provisionAccounts(page: Page, workspaceId: string, count: number, fundMinor = "5000000"): Promise<TestAccount[]> {
  const run = Date.now().toString(36);
  const out: TestAccount[] = [];
  for (let i = 0; i < count; i++) {
    const created = await apiCall<TestAccount>(page, `/api/workspaces/${workspaceId}/accounts`, {
      method: "POST",
      body: { name: `E2E ${run} account ${i + 1}`, currency: "USD" },
    });
    expect(created.status).toBe(201);
    const funded = await apiCall(page, `/api/workspaces/${workspaceId}/accounts/${created.body.id}/fund`, {
      method: "POST",
      headers: { "Idempotency-Key": `e2e-fund-${run}-${i}` },
      body: { amountMinor: fundMinor, memo: "E2E opening balance" },
    });
    expect([200, 201]).toContain(funded.status);
    out.push(created.body);
  }
  return out;
}

export async function workspaceIdOf(page: Page): Promise<string> {
  const me = await apiCall<{ memberships: { workspaceId: string; slug: string }[] }>(page, "/api/auth/session");
  const slug = new URL(page.url()).pathname.split("/")[2];
  const m = me.body.memberships.find((x) => x.slug === slug);
  if (!m) throw new Error(`No membership for ${slug}`);
  return m.workspaceId;
}
