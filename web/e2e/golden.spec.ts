import { expect, test } from "@playwright/test";
import { USERS, WS, apiCall, fillTransfer, provisionAccounts, signIn, signOut, uniqueMemo, workspaceIdOf } from "./helpers";

/*
 * The golden path from the spec, driven through the UI against the real API, database and broker.
 * Tests that move money first create and fund their own accounts, so the suite can run repeatedly
 * against a seeded sandbox without a reset and without tripping per-account risk rules.
 */

test("sign-in shows a balanced ledger and the sandbox banner", async ({ page }) => {
  await signIn(page, USERS.admin);
  await expect(page.getByRole("note")).toContainText("No real money moves");
  await expect(page.getByRole("heading", { name: "Ledger integrity" })).toBeVisible();
  await expect(page.getByText("Balanced", { exact: true })).toBeVisible();
});

test("post a transfer, see its balanced journal and delivered events, then reverse it once", async ({ page }) => {
  const memo = uniqueMemo("E2E transfer");
  await signIn(page, USERS.admin);
  const workspaceId = await workspaceIdOf(page);
  const [a, b] = await provisionAccounts(page, workspaceId, 2);
  await page.goto(`${WS}/transfers`);
  await page.getByRole("button", { name: "New transfer" }).click();
  await fillTransfer(page, a!.code, b!.code, "12.34", memo);
  const drawer = page.getByRole("dialog");
  await expect(drawer.getByText("Will post immediately")).toBeVisible();
  await drawer.getByRole("button", { name: "Submit transfer" }).click();
  await expect(drawer.getByText("A balanced journal debited")).toBeVisible();
  await drawer.getByRole("link", { name: "Open trace" }).click();

  await expect(page.getByRole("heading", { level: 1 })).toContainText("SBX-TRF-");
  await expect(page.getByText("Balanced · USD")).toBeVisible();
  // The outbox relay and consumer run asynchronously; the trace polls until both are done.
  await expect(page.getByText("Events delivered")).toBeVisible({ timeout: 30_000 });

  await page.getByRole("button", { name: "Reverse" }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByLabel("Reason").fill("E2E reversal check");
  await dialog.getByRole("button", { name: "Post reversal" }).click();
  await expect(page.getByText("Reversed by a compensating journal")).toBeVisible();
  await expect(page.getByRole("button", { name: "Reverse" })).toHaveCount(0);

  // A second reversal is refused by the API, not only hidden in the UI.
  const transferId = page.url().split("/").pop()!;
  const again = await apiCall<{ code: string }>(page, `/api/workspaces/${workspaceId}/transfers/${transferId}/reverse`, {
    method: "POST",
    body: { reason: "second attempt" },
  });
  expect(again.status).toBe(409);

  // The source balance is back where it started.
  await page.goto(`${WS}/accounts/${a!.id}`);
  await expect(page.getByText("50,000.00").first()).toBeVisible();
});

test("same idempotency key replays; same key with a different body is a conflict", async ({ page }) => {
  await signIn(page, USERS.admin);
  const workspaceId = await workspaceIdOf(page);
  const [a, b] = await provisionAccounts(page, workspaceId, 2);
  const key = `e2e-idem-${Date.now()}`;
  const body = { sourceAccountId: a!.id, destinationAccountId: b!.id, currency: "USD", amountMinor: "1500", memo: "E2E idempotency" };
  const url = `/api/workspaces/${workspaceId}/transfers`;

  const first = await apiCall<{ id: string }>(page, url, { method: "POST", body, headers: { "Idempotency-Key": key } });
  expect(first.status).toBe(201);
  expect(first.headers["idempotent-replayed"]).toBe("false");

  const replay = await apiCall<{ id: string }>(page, url, { method: "POST", body, headers: { "Idempotency-Key": key } });
  expect(replay.status).toBe(200);
  expect(replay.headers["idempotent-replayed"]).toBe("true");
  expect(replay.body.id).toBe(first.body.id);

  const conflict = await apiCall<{ code: string }>(page, url, { method: "POST", body: { ...body, amountMinor: "1501" }, headers: { "Idempotency-Key": key } });
  expect(conflict.status).toBe(409);
  expect(conflict.body.code).toBe("IDEMPOTENCY_KEY_REUSED");

  await page.goto(`${WS}/transfers/${first.body.id}`);
  await expect(page.getByText(/Replayed 1× with the same key/)).toBeVisible();
  // One posting only: 50,000.00 minus 15.00.
  await page.goto(`${WS}/accounts/${a!.id}`);
  await expect(page.getByText("49,985.00").first()).toBeVisible();
});

test("a large transfer is held for review; the requester cannot decide it; another reviewer approves", async ({ page }) => {
  const memo = uniqueMemo("E2E review");
  await signIn(page, USERS.admin);
  const workspaceId = await workspaceIdOf(page);
  const [a, b] = await provisionAccounts(page, workspaceId, 2);
  await page.goto(`${WS}/transfers`);
  await page.getByRole("button", { name: "New transfer" }).click();
  await fillTransfer(page, a!.code, b!.code, "10500.00", memo);
  const drawer = page.getByRole("dialog");
  await expect(drawer.getByText("Will be held for risk review")).toBeVisible();
  await drawer.getByRole("button", { name: "Submit transfer" }).click();
  await expect(drawer.getByText("Held for risk review")).toBeVisible();
  const reference = (await drawer.locator(".ref").first().textContent())!.trim();
  await drawer.getByRole("link", { name: "Open trace" }).click();
  await expect(page.getByText("Funds held")).toBeVisible();

  // The hold is real: available drops by the held amount while posted is unchanged.
  await page.goto(`${WS}/accounts/${a!.id}`);
  await expect(page.getByText("39,500.00").first()).toBeVisible();

  // Separation of duty: the requester sees why they cannot decide.
  await page.goto(`${WS}/transfers?q=${encodeURIComponent(reference)}`);
  await page.getByRole("link", { name: reference }).click();
  await page.getByRole("link", { name: "Open risk case" }).click();
  await expect(page.getByText("You created this transfer; another reviewer must decide it.")).toBeVisible();
  await expect(page.getByRole("button", { name: "Approve and post" })).toHaveCount(0);
  await signOut(page);

  await signIn(page, USERS.reviewer);
  await page.goto(`${WS}/risk`);
  await page.getByRole("button", { name: reference }).first().click();
  await page.getByLabel("Reason").fill("Verified with the requester by phone");
  await page.getByRole("button", { name: "Approve and post" }).click();
  await expect(page.getByText(`${reference} approved`)).toBeVisible();

  await page.goto(`${WS}/transfers?q=${encodeURIComponent(reference)}`);
  await expect(page.getByRole("row", { name: new RegExp(reference) }).getByText("Posted", { exact: true }).filter({ visible: true })).toBeVisible();
});

test("statement import keeps ambiguous lines as exceptions until an audited manual match", async ({ page }) => {
  // The generated statement covers the most recent unmatched postings, and an identical file is
  // refused as a duplicate import. Post two transfers with the same amount on the same day, so this
  // run's statement is new and its unreferenced line has two plausible matches.
  await signIn(page, USERS.admin);
  const workspaceId = await workspaceIdOf(page);
  const [a, b] = await provisionAccounts(page, workspaceId, 2);
  const amountMinor = String(10_000 + (Date.now() % 9_000));
  for (const [from, to] of [
    [a!, b!],
    [b!, a!],
  ]) {
    const seed = await apiCall<{ state: string }>(page, `/api/workspaces/${workspaceId}/transfers`, {
      method: "POST",
      headers: { "Idempotency-Key": `e2e-recon-${from!.code}-${Date.now()}` },
      body: { sourceAccountId: from!.id, destinationAccountId: to!.id, currency: "USD", amountMinor, memo: "E2E statement seed" },
    });
    expect(seed.status).toBe(201);
    expect(seed.body.state).toBe("POSTED");
  }
  await signOut(page);

  await signIn(page, USERS.operator);
  await page.goto(`${WS}/reconciliation`);
  await page.getByRole("button", { name: "Import generated sample" }).click();
  await expect(page.getByRole("heading", { level: 1 })).toContainText("sandbox-clearing-");
  const ambiguous = page.getByRole("row").filter({ hasText: "No reference ambiguous" });
  await expect(ambiguous).toHaveCount(1);
  await ambiguous.getByRole("button", { name: "Resolve" }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByRole("radio", { name: /^Match to SBX-TRF-/ }).first().check();
  await dialog.getByLabel("Reason").fill("Partner confirmed the payout by e-mail");
  await dialog.getByRole("button", { name: "Match line" }).click();
  await expect(page.getByText(/Line \d+ matched/)).toBeVisible();
  await expect(page.getByRole("row").filter({ hasText: "No reference ambiguous" })).toHaveCount(0);

  await page.getByRole("tab", { name: /Matched/ }).click();
  await expect(page.getByText("Partner confirmed the payout by e-mail")).toBeVisible();
});

test("a viewer sees data but no money-moving controls, and the API refuses them", async ({ page }) => {
  await signIn(page, USERS.viewer);
  await page.goto(`${WS}/transfers`);
  await expect(page.getByRole("table")).toBeVisible();
  await expect(page.getByRole("button", { name: "New transfer" })).toHaveCount(0);
  const workspaceId = await workspaceIdOf(page);
  const res = await apiCall<{ code: string }>(page, `/api/workspaces/${workspaceId}/transfers`, {
    method: "POST",
    body: { sourceAccountId: workspaceId, destinationAccountId: workspaceId, currency: "USD", amountMinor: "100" },
    headers: { "Idempotency-Key": `e2e-viewer-${Date.now()}` },
  });
  expect(res.status).toBe(403);
});

test("a user of another workspace cannot open this one", async ({ page }) => {
  await signIn(page, USERS.reviewer);
  const aldermoorId = await workspaceIdOf(page);
  await signOut(page);
  await signIn(page, USERS.otherTenant);
  await expect(page).toHaveURL(/kestrel-labs-sandbox/);
  await page.goto(`${WS}/accounts`);
  await expect(page).not.toHaveURL(/aldermoor-sandbox\/accounts/);
  const me = await apiCall<{ memberships: { workspaceId: string }[] }>(page, "/api/auth/session");
  expect(me.body.memberships.some((m) => m.workspaceId === aldermoorId)).toBe(false);
  const res = await apiCall(page, `/api/workspaces/${aldermoorId}/accounts`);
  expect([403, 404]).toContain(res.status);
});
