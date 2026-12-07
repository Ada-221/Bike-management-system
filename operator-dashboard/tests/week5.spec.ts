import { expect, test, type Page } from "@playwright/test";
import { readFileSync } from "node:fs";
import { apiVehicles, apiStatus } from "./fixtures";
import { fakeStreams, emit } from "./streams";
import { proposalReference } from "../src/components/proposalLabels";
const example = JSON.parse(
  readFileSync(
    new URL(
      "../../contracts/ai-mcp/v1/examples/ai-proposal.pending.json",
      import.meta.url,
    ),
    "utf8",
  ),
);
const proposals = [1, 2].map((n) => ({
  ...structuredClone(example),
  proposalId: `proposal_week5_000${n}`,
  snapshot: { ...example.snapshot, readModelAsOf: new Date().toISOString() },
}));
test.beforeEach(async ({ page }) => {
  await fakeStreams(page);
  await page.route("https://tile.openstreetmap.org/**", (r) => r.abort());
  await page.route("**/api/v1/**", (r) => {
    const path = new URL(r.request().url()).pathname;
    if (path === "/api/v1/vehicles") return r.fulfill({ json: apiVehicles });
    if (path.startsWith("/api/v1/vehicles/"))
      return r.fulfill({
        json: apiVehicles.find((v) => v.id === path.split("/").at(-1)),
      });
    if (path === "/api/v1/fleet/status") return r.fulfill({ json: apiStatus });
    if (path === "/api/v1/locations")
      return r.fulfill({
        json: apiVehicles.map((v) => ({
          vehicleId: v.id,
          latitude: 48.21,
          longitude: 16.36,
          measuredAt: new Date().toISOString(),
          updatedAt: new Date().toISOString(),
          source: "TELEMETRY",
        })),
      });
    if (path === "/api/v1/zones" || path === "/api/v1/maintenance")
      return r.fulfill({ json: [] });
    if (path === "/api/v1/proposals") return r.fulfill({ json: proposals });
    if (path.startsWith("/api/v1/proposals/"))
      return r.fulfill({
        json: proposals.find((p) => p.proposalId === path.split("/").at(-1)),
        headers: { "Proposal-Audit-Status": "PENDING" },
      });
    return r.fulfill({ status: 404, json: { code: "NOT_FOUND" } });
  });
});
const openReview = async (page: Page, n = 1) => {
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await page
    .getByRole("button", { name: new RegExp(`proposal_week5_000${n}`) })
    .click();
  await expect(
    page
      .getByRole("article", { name: "Selected proposal" })
      .getByRole("heading", { level: 3 }),
  ).toBeFocused();
};

test("operator ID survives proposal/navigation changes, comments do not leak, reload clears identity", async ({
  page,
}) => {
  await page.goto("/");
  await openReview(page);
  await page.getByLabel("Operator ID", { exact: true }).fill("operator_week5");
  await page
    .getByLabel("Decision comment (optional)")
    .fill("Only for the first proposal");
  await page.getByRole("button", { name: /proposal_week5_0002/ }).click();
  await expect(page.getByLabel("Operator ID", { exact: true })).toHaveValue(
    "operator_week5",
  );
  await expect(page.getByLabel("Decision comment (optional)")).toHaveValue("");
  await page.getByRole("button", { name: "Fleet", exact: true }).click();
  await openReview(page);
  await expect(page.getByLabel("Operator ID", { exact: true })).toHaveValue(
    "operator_week5",
  );
  await page.reload();
  await openReview(page);
  await expect(page.getByLabel("Operator ID", { exact: true })).toHaveValue("");
});
test("proposal evidence and confirmation fit a 320px screen", async ({
  page,
}) => {
  await page.setViewportSize({ width: 320, height: 740 });
  await page.goto("/");
  await openReview(page);
  await page.getByText("Trace and validation", { exact: true }).click();
  await page.getByLabel("Operator ID", { exact: true }).fill("operator_week5");
  await page.getByRole("button", { name: "Reject", exact: true }).click();
  await expect(
    page.getByRole("button", { name: "Confirm decision", exact: true }),
  ).toBeVisible();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth,
    ),
  ).toBe(true);
  await page.screenshot({
    path: test.info().outputPath("proposal-320.png"),
    fullPage: true,
  });
});
test("overlapping markers offer each vehicle and tile failure leaves data usable", async ({
  page,
}) => {
  await page.goto("/");
  await expect(
    page.getByText(/Some background map tiles could not load/),
  ).toBeVisible();
  await page.getByRole("button", { name: /API-BIKE-101 · 92%/ }).focus();
  await page.keyboard.press("Enter");
  await expect(
    page.getByText("4 vehicles overlap at this zoom. Select a vehicle:"),
  ).toBeVisible();
  await page
    .getByRole("button", { name: "Inspect API-SCOOTER-102", exact: true })
    .click();
  await expect(page.getByRole("dialog")).toContainText("API-SCOOTER-102");
  await page.keyboard.press("Escape");
  await page.getByRole("button", { name: "Retry background map" }).click();
  await expect(page.getByRole("rowheader")).toHaveCount(4);
});
test("manual reconnect replaces streams and ignores late callbacks from closed connections", async ({
  page,
}) => {
  await page.goto("/");
  await emit(page, "/fleet/stream", "open");
  await emit(page, "/locations/stream", "open");
  await emit(page, "/fleet/stream", "error");
  await page.getByRole("button", { name: "Reconnect live updates" }).click();
  expect(
    await page.evaluate(() => (window as any).streamCount("/fleet/stream")),
  ).toBe(2);
  await page.evaluate(() => (window as any).forceOldOpen("/fleet/stream"));
  await expect(
    page.getByText("Fleet: Connecting · Locations: Connecting", {
      exact: true,
    }),
  ).toBeVisible();
  await emit(page, "/fleet/stream", "open");
  await emit(page, "/locations/stream", "open");
  await expect(
    page.getByText("Fleet: Live · Locations: Live", { exact: true }),
  ).toBeVisible();
});
test("silent stream watchdog replaces stalled connections and online resumes promptly", async ({
  page,
}) => {
  await page.clock.install();
  await page.goto("/");
  await expect(page.getByRole("rowheader")).toHaveCount(4);
  await page.clock.fastForward(50000);
  expect(
    await page.evaluate(() => (window as any).streamCount("/fleet/stream")),
  ).toBe(2);
  await page.evaluate(() => window.dispatchEvent(new Event("online")));
  expect(
    await page.evaluate(() => (window as any).streamCount("/fleet/stream")),
  ).toBe(3);
});
test("planner retry identity survives navigation and completed retries allow a fresh run", async ({
  page,
}) => {
  const keys: string[] = [];
  await page.route("**/api/v1/planner/runs", (r) => {
    keys.push(r.request().headers()["idempotency-key"]);
    return keys.length === 1
      ? r.abort()
      : r.fulfill({
          status: 202,
          json: {
            runId: "run_week5_finished",
            correlationId: "corr_week5_test",
            mode: "MOCK",
            status: "COMPLETED",
            proposalIds: [],
            error: null,
          },
        });
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await page.getByRole("button", { name: "Run mock planner" }).click();
  await expect(
    page.getByRole("button", { name: "Retry planner request" }),
  ).toBeVisible();
  await page.getByRole("button", { name: "Fleet", exact: true }).click();
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await page.getByRole("button", { name: "Retry planner request" }).click();
  await expect(
    page.getByText(/Run run_week5_finished: COMPLETED/),
  ).toBeVisible();
  await page.getByRole("button", { name: "Run mock planner" }).click();
  await expect.poll(() => keys.length).toBe(3);
  expect(keys[0]).toBe(keys[1]);
  expect(keys[2]).not.toBe(keys[1]);
});
test("location outage is visible, fleet remains usable, and resync recovers positions", async ({
  page,
}) => {
  let failed = true;
  await page.route("**/api/v1/locations?*", (r) =>
    failed
      ? r.fulfill({
          status: 503,
          json: {
            code: "SERVICE_BUSY",
            correlationId: "location-test-reference",
          },
        })
      : r.fulfill({ json: [] }),
  );
  await page.goto("/");
  await expect(page.getByRole("alert")).toContainText(
    "location-test-reference",
  );
  await expect(page.getByRole("rowheader")).toHaveCount(4);
  failed = false;
  await emit(page, "/locations/stream", "resync");
  await expect(page.getByRole("alert")).toHaveCount(0);
  await expect(
    page.getByText(/0 of 4 loaded matching vehicles positioned/),
  ).toBeVisible();
});

test("pending proposals are the default and Show all exposes recorded decisions", async ({
  page,
}) => {
  const decided = {
    ...structuredClone(proposals[1]),
    status: "APPROVED",
    approval: {
      required: true,
      decision: {
        outcome: "APPROVED",
        operatorId: "operator_other",
        decidedAt: new Date().toISOString(),
      },
    },
  };
  await page.route("**/api/v1/proposals", (r) =>
    r.fulfill({ json: [proposals[0], decided] }),
  );
  await page.goto("/");
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await expect(
    page.getByText("1 awaiting a decision · 2 total proposals"),
  ).toBeVisible();
  await expect(page.locator(".proposal-select")).toHaveCount(1);
  await page
    .getByRole("button", { name: "Show all proposals", exact: true })
    .click();
  await expect(page.locator(".proposal-select")).toHaveCount(2);
  await page
    .getByRole("button", { name: "Show pending only", exact: true })
    .click();
  await expect(page.locator(".proposal-select")).toHaveCount(1);
});

test("Demo pauses planner polling and Backend resumes the existing run", async ({
  page,
}) => {
  await page.clock.install();
  let polls = 0;
  const run = {
    runId: "run_week5_paused",
    correlationId: "corr_week5_test",
    mode: "MOCK",
    status: "QUEUED",
    proposalIds: [],
    error: null,
  };
  await page.route("**/api/v1/planner/runs", (r) =>
    r.fulfill({ status: 202, json: run }),
  );
  await page.route("**/api/v1/planner/runs/*", (r) => {
    polls++;
    return r.fulfill({ json: { ...run, status: "COMPLETED" } });
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await page.getByRole("button", { name: "Run mock planner" }).click();
  await expect(page.getByText(/Run run_week5_paused: QUEUED/)).toBeVisible();
  await page.getByLabel("Data source").selectOption("demo");
  await page.clock.fastForward(5000);
  expect(polls).toBe(0);
  await page.getByLabel("Data source").selectOption("api");
  await page.clock.runFor(1600);
  await expect(page.getByText(/Run run_week5_paused: COMPLETED/)).toBeVisible();
  expect(polls).toBe(1);
});

test("review identifies the selected plan, explains disabled decisions and submits only the confirmed plan", async ({
  page,
}) => {
  const plans = structuredClone(proposals);
  plans[0].actions[0].vehicleId = "veh_101";
  plans[1].actions[0].vehicleId = "veh_103";
  const posts: { id: string; body: unknown }[] = [];
  await page.route("**/api/v1/proposals", (r) => r.fulfill({ json: plans }));
  await page.route("**/api/v1/proposals/*", (r) =>
    r.fulfill({
      json: plans.find(
        (p) =>
          p.proposalId ===
          new URL(r.request().url()).pathname.split("/").at(-1),
      ),
      headers: { "Proposal-Audit-Status": "CONFIRMED" },
    }),
  );
  await page.route("**/api/v1/proposals/*/reject", (r) => {
    const id = new URL(r.request().url()).pathname.split("/").at(-2)!;
    posts.push({ id, body: r.request().postDataJSON() });
    const plan = plans.find((p) => p.proposalId === id)!;
    plan.status = "REJECTED";
    plan.approval = {
      required: true,
      decision: {
        outcome: "REJECTED",
        operatorId: "operator_lab",
        decidedAt: new Date().toISOString(),
      },
    };
    return r.fulfill({
      json: plan,
      headers: { "Proposal-Audit-Status": "CONFIRMED" },
    });
  });
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.goto("/");
  await openReview(page);
  const detail = page.getByRole("article", { name: "Selected proposal" });
  await expect(detail.getByRole("heading", { level: 3 })).toHaveText(
    `Proposal #${proposalReference(plans[0].proposalId)}`,
  );
  await expect(
    detail.getByRole("region", { name: "Actions included in this proposal" }),
  ).toContainText("Charge API-BIKE-101 to 80%");
  await expect(
    detail.getByText(/Enter an operator ID above to enable Approve and Reject/),
  ).toBeVisible();
  await expect(
    page.getByRole("button", { name: "Approve", exact: true }),
  ).toBeDisabled();
  await page.getByLabel("Operator ID", { exact: true }).fill("ada");
  await expect(page.getByLabel("Operator ID", { exact: true })).toHaveAttribute(
    "aria-invalid",
    "true",
  );
  await page.getByLabel("Operator ID", { exact: true }).fill("operator_lab");
  await expect(
    page.getByRole("button", { name: "Approve", exact: true }),
  ).toBeEnabled();
  await page.getByRole("button", { name: "Approve", exact: true }).click();
  await expect(
    page.getByRole("group", { name: "Confirm decision" }),
  ).toContainText(`Proposal #${proposalReference(plans[0].proposalId)}`);
  await page.getByRole("button", { name: /proposal_week5_0002/ }).click();
  await expect(
    page.getByRole("group", { name: "Confirm decision" }),
  ).toHaveCount(0);
  await page.getByRole("button", { name: "Reject", exact: true }).click();
  const confirmation = page.getByRole("group", { name: "Confirm decision" });
  await expect(confirmation).toContainText(
    `Proposal #${proposalReference(plans[1].proposalId)}`,
  );
  await expect(confirmation).toContainText("Charge API-BIKE-103 to 80%");
  expect(posts).toHaveLength(0);
  await page
    .getByRole("button", { name: "Confirm decision", exact: true })
    .click();
  await expect(detail).toContainText("REJECTED by operator_lab");
  expect(posts).toEqual([
    { id: plans[1].proposalId, body: { operatorId: "operator_lab" } },
  ]);
});
