import { expect, test } from "@playwright/test";
import { USERS, WS, signIn } from "./helpers";

/*
 * Captures the screenshots in docs/screenshots from the running app (real data from the seeded
 * sandbox, no mock-ups). Run with: npm run screenshots
 */

const viewports = [
  { name: "1440x900", width: 1440, height: 900 },
  { name: "1280x800", width: 1280, height: 800 },
  { name: "1024x768", width: 1024, height: 768 },
  { name: "390x844", width: 390, height: 844 },
];

const pages: { slug: string; path: string; ready: string }[] = [
  { slug: "overview", path: "/overview", ready: "Ledger integrity" },
  { slug: "accounts", path: "/accounts", ready: "Harbor Street Pottery" },
  { slug: "transfers", path: "/transfers", ready: "SBX-TRF-" },
  { slug: "journal", path: "/journal", ready: "Integrity check" },
  { slug: "risk", path: "/risk", ready: "Review queue" },
  { slug: "reconciliation", path: "/reconciliation", ready: "Imports" },
  { slug: "events", path: "/events", ready: "Broker and consumer lag" },
  { slug: "settings", path: "/settings", ready: "Limits" },
];

const out = "../docs/screenshots";

for (const vp of viewports) {
  test(`screens at ${vp.name}`, async ({ page }) => {
    await page.setViewportSize({ width: vp.width, height: vp.height });
    await page.goto("/sign-in");
    await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();
    await page.screenshot({ path: `${out}/${vp.name}-sign-in.png` });
    await signIn(page, USERS.admin);
    for (const p of pages) {
      await page.goto(`${WS}${p.path}`);
      await expect(page.getByText(p.ready).first()).toBeVisible();
      await page.waitForLoadState("networkidle");
      await page.screenshot({ path: `${out}/${vp.name}-${p.slug}.png` });
    }
    // A transfer trace: the most recent posted transfer.
    await page.goto(`${WS}/transfers?state=POSTED`);
    await page.locator("tbody a.ref").first().click();
    await expect(page.getByRole("heading", { name: "Lifecycle" })).toBeVisible();
    await page.waitForLoadState("networkidle");
    await page.screenshot({ path: `${out}/${vp.name}-transfer-trace.png` });
  });
}
