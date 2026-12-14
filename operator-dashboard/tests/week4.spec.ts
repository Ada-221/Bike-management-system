import { expect, test, type Page } from "@playwright/test";
import { readFileSync } from "node:fs";
const example = JSON.parse(
  readFileSync(
    new URL(
      "../../contracts/ai-mcp/v1/examples/ai-proposal.pending.json",
      import.meta.url,
    ),
    "utf8",
  ),
);
import { apiVehicles, apiStatus } from "./fixtures";
import { isProposal } from "../src/api/week4";

const pending = () => ({
  ...structuredClone(example),
  createdAt: new Date().toISOString(),
  snapshot: { ...example.snapshot, readModelAsOf: new Date().toISOString() },
});
async function fakeStreams(page: Page) {
  await page.addInitScript(() => {
    const streams: {
      url: string;
      closed: boolean;
      send: (name: string) => void;
    }[] = [];
    class FakeSource extends EventTarget {
      closed = false;
      onopen: (() => void) | null = null;
      onerror: (() => void) | null = null;
      constructor(readonly url: string) {
        super();
        streams.push(this);
      }
      close() {
        this.closed = true;
      }
      send(name: string) {
        if (this.closed) return;
        if (name === "open") this.onopen?.();
        else if (name === "error") this.onerror?.();
        else
          this.dispatchEvent(
            new MessageEvent(name, {
              data: "malformed payload is only an invalidation",
            }),
          );
      }
    }
    Object.assign(window, {
      EventSource: FakeSource,
      emitStream: (path: string, name: string) =>
        streams
          .filter((s) => s.url.endsWith(path))
          .forEach((s) => s.send(name)),
      closedStreams: () => streams.every((s) => s.closed),
    });
  });
}
const emit = (page: Page, path: string, name: string) =>
  page.evaluate(([p, n]) => (window as any).emitStream(p, n), [path, name]);
test.beforeEach(async ({ page }) => {
  await fakeStreams(page);
  await page.route("https://tile.openstreetmap.org/**", (r) => r.abort());
  await page.route("**/api/v1/**", async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname === "/api/v1/vehicles")
      return route.fulfill({
        json: apiVehicles.filter(
          (v) =>
            !url.searchParams.has("status") ||
            v.status === url.searchParams.get("status"),
        ),
      });
    if (url.pathname === "/api/v1/fleet/status")
      return route.fulfill({ json: apiStatus });
    if (url.pathname === "/api/v1/locations")
      return route.fulfill({
        json: apiVehicles.map((v) => ({
          vehicleId: v.id,
          latitude: v.latitude,
          longitude: v.longitude,
          measuredAt: new Date().toISOString(),
          updatedAt: new Date().toISOString(),
          source: "TELEMETRY",
        })),
      });
    if (url.pathname === "/api/v1/zones") return route.fulfill({ json: [] });
    return route.fulfill({ status: 404, json: { code: "NOT_FOUND" } });
  });
});

test("SSE updates indicators, filtered membership and map without refresh; reconnect resnapshots and demo closes streams", async ({
  page,
}) => {
  let vehicles = structuredClone(apiVehicles);
  let status = structuredClone(apiStatus);
  let latitude = apiVehicles[0].latitude;
  await page.route("**/api/v1/vehicles?*", (r) => {
    const filter = new URL(r.request().url()).searchParams.get("status");
    return r.fulfill({
      json: vehicles.filter((v) => !filter || v.status === filter),
    });
  });
  await page.route("**/api/v1/fleet/status", (r) =>
    r.fulfill({ json: status }),
  );
  await page.route("**/api/v1/locations?*", (r) =>
    r.fulfill({
      json: [
        {
          vehicleId: apiVehicles[0].id,
          latitude,
          longitude: apiVehicles[0].longitude,
          measuredAt: new Date().toISOString(),
          updatedAt: new Date().toISOString(),
          source: "TELEMETRY",
        },
      ],
    }),
  );
  await page.goto("/");
  const marker = page.getByRole("button", { name: /API-BIKE-101 · 92%/ });
  await expect(marker).toBeVisible();
  await marker.focus();
  await emit(page, "/fleet/stream", "fleet.status");
  await expect(marker).toBeFocused();
  const before = await marker.getAttribute("d");
  latitude += 0.001;
  await emit(page, "/locations/stream", "location.updated");
  await expect.poll(() => marker.getAttribute("d")).not.toBe(before);
  vehicles = vehicles.map((v) =>
    v.id === "veh_101"
      ? { ...v, batteryPercent: 10, status: "MAINTENANCE_REQUIRED" }
      : v,
  );
  status = {
    ...status,
    countByStatus: {
      ...status.countByStatus,
      AVAILABLE: 1,
      MAINTENANCE_REQUIRED: 2,
    },
  };
  await emit(page, "/fleet/stream", "vehicle.updated");
  await expect(
    page.getByRole("row").filter({ hasText: "API-BIKE-101" }),
  ).toContainText("10%");
  await expect(
    page.getByRole("region", { name: "Fleet indicators" }).locator("strong"),
  ).toHaveText(["4", "1", "2", "2"]);
  await page.getByLabel("Vehicle status").selectOption("AVAILABLE");
  await page
    .getByRole("button", { name: "Apply filters", exact: true })
    .click();
  await expect(page.getByRole("rowheader")).toHaveCount(1);
  vehicles = vehicles.map((v) =>
    v.id === "veh_101" ? { ...v, batteryPercent: 90, status: "AVAILABLE" } : v,
  );
  await emit(page, "/fleet/stream", "resync");
  await expect(page.getByRole("rowheader")).toHaveCount(2);
  await emit(page, "/fleet/stream", "error");
  await expect(page.getByText(/Fleet: Reconnecting/)).toBeVisible();
  vehicles = vehicles.map((v) => ({ ...v, batteryPercent: 45 }));
  await emit(page, "/fleet/stream", "open");
  await expect(
    page.getByRole("row").filter({ hasText: "API-BIKE-101" }),
  ).toContainText("45%");
  await page.getByLabel("Data source").selectOption("demo");
  await expect
    .poll(() => page.evaluate(() => (window as any).closedStreams()))
    .toBe(true);
  await expect(page.getByText(/Fleet: Offline demo/)).toBeVisible();
});

test("explicit approval shows evidence and a saved pending audit, then confirms delivery", async ({
  page,
}) => {
  let proposal: any = pending();
  let audit = "PENDING";
  const posts: any[] = [];
  await page.route("**/api/v1/proposals", (r) =>
    r.fulfill({ json: [proposal] }),
  );
  await page.route("**/api/v1/proposals/*", (r) =>
    r.fulfill({ json: proposal, headers: { "Proposal-Audit-Status": audit } }),
  );
  await page.route("**/api/v1/proposals/*/approve", async (r) => {
    posts.push(r.request().postDataJSON());
    proposal = {
      ...proposal,
      status: "APPROVED",
      approval: {
        required: true,
        decision: {
          outcome: "APPROVED",
          operatorId: "operator_lab",
          decidedAt: new Date().toISOString(),
          comment: "Checked evidence",
        },
      },
    };
    await r.fulfill({
      status: 202,
      json: proposal,
      headers: { "Proposal-Audit-Status": "PENDING" },
    });
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await page
    .getByRole("button", { name: new RegExp(proposal.proposalId) })
    .click();
  await expect(
    page.getByRole("button", { name: "Approve", exact: true }),
  ).toBeDisabled();
  await page.getByLabel("Operator ID", { exact: true }).fill("operator_lab");
  await page.getByLabel("Decision comment (optional)").fill("Checked evidence");
  await page.getByText("Supporting evidence", { exact: true }).first().click();
  await expect(
    page.getByRole("article", { name: "Selected proposal" }),
  ).toContainText(proposal.actions[0].sourceEvidence[0].toolName);
  await page.getByRole("button", { name: "Approve", exact: true }).click();
  expect(posts).toHaveLength(0);
  await page.getByRole("button", { name: "Cancel", exact: true }).click();
  await page.getByRole("button", { name: "Approve", exact: true }).click();
  await page
    .getByRole("button", { name: "Confirm decision", exact: true })
    .click();
  await expect(
    page.getByText(/Pending confirmation; decision is saved/),
  ).toBeVisible();
  expect(posts).toEqual([
    { operatorId: "operator_lab", comment: "Checked evidence" },
  ]);
  audit = "CONFIRMED";
  await expect(page.getByText(/Audit delivery: Confirmed/)).toBeVisible();
  await expect(
    page.getByText("No fleet action was executed.", { exact: false }),
  ).toBeVisible();
});

test("expired evidence permits rejection only and malformed approval safety fails closed", async ({
  page,
}) => {
  let proposal: any = pending();
  proposal.snapshot.readModelAsOf = new Date(
    Date.now() - 25 * 3600000,
  ).toISOString();
  await page.route("**/api/v1/proposals", (r) =>
    r.fulfill({ json: [proposal] }),
  );
  await page.route("**/api/v1/proposals/*", (r) =>
    r.fulfill({ json: proposal }),
  );
  await page.goto("/");
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await page
    .getByRole("button", { name: new RegExp(proposal.proposalId) })
    .click();
  await page.getByLabel("Operator ID", { exact: true }).fill("operator_lab");
  await expect(
    page.getByRole("button", { name: "Approve", exact: true }),
  ).toBeDisabled();
  await expect(
    page.getByRole("button", { name: "Reject", exact: true }),
  ).toBeEnabled();
  proposal = { ...proposal, operationalStateChanged: true };
  await page.getByRole("button", { name: "Reload proposals" }).click();
  await expect(page.getByRole("alert")).toContainText("unexpected response");
});

test("lost decision response reads back the committed outcome without repeating POST", async ({
  page,
}) => {
  let proposal: any = pending();
  let posts = 0;
  await page.route("**/api/v1/proposals", (r) =>
    r.fulfill({ json: [proposal] }),
  );
  await page.route("**/api/v1/proposals/*", (r) =>
    r.fulfill({
      json: proposal,
      headers: { "Proposal-Audit-Status": "CONFIRMED" },
    }),
  );
  await page.route("**/api/v1/proposals/*/reject", (r) => {
    posts++;
    proposal = {
      ...proposal,
      status: "REJECTED",
      approval: {
        required: true,
        decision: {
          outcome: "REJECTED",
          operatorId: "operator_lab",
          decidedAt: new Date().toISOString(),
        },
      },
    };
    return r.abort();
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await page
    .getByRole("button", { name: new RegExp(proposal.proposalId) })
    .click();
  await page.getByLabel("Operator ID", { exact: true }).fill("operator_lab");
  await page.getByRole("button", { name: "Reject", exact: true }).click();
  await page
    .getByRole("button", { name: "Confirm decision", exact: true })
    .click();
  await expect(page.getByText(/REJECTED by operator_lab/)).toBeVisible();
  expect(posts).toBe(1);
});

test("planner request retries use one key and poll to completion", async ({
  page,
}) => {
  const keys: string[] = [];
  let polls = 0;
  await page.route("**/api/v1/proposals", (r) => r.fulfill({ json: [] }));
  const run = {
    runId: "run_frontend_test",
    correlationId: "corr_frontend_test",
    mode: "MOCK",
    status: "QUEUED",
    proposalIds: [],
    error: null,
  };
  await page.route("**/api/v1/planner/runs", (r) => {
    keys.push(r.request().headers()["idempotency-key"]);
    expect(r.request().postDataJSON()).toEqual({ mode: "MOCK" });
    return keys.length === 1
      ? r.abort()
      : r.fulfill({ status: 202, json: run });
  });
  await page.route("**/api/v1/planner/runs/*", (r) => {
    polls++;
    return r.fulfill({ json: { ...run, status: "COMPLETED" } });
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await page.getByRole("button", { name: "Run mock planner" }).click();
  await page.getByRole("button", { name: "Retry planner request" }).click();
  await expect(
    page.getByText(/Run run_frontend_test: COMPLETED/),
  ).toBeVisible();
  expect(keys).toHaveLength(2);
  expect(keys[0]).toBe(keys[1]);
  expect(polls).toBeGreaterThan(0);
});

test("unsafe or untraceable proposals cannot enter the review flow", () => {
  expect(isProposal(pending())).toBe(true);
  for (const change of [
    { actions: [] },
    { operationalStateChanged: true },
    { effectPolicy: "AUTO_EXECUTE" },
    { approval: { required: false } },
    { audit: { ...example.audit, outputSha256: "missing-hash" } },
    { status: "APPROVED", approval: { required: true } },
    { planner: { ...example.planner, temperature: 1 } },
  ])
    expect(isProposal({ ...pending(), ...change })).toBe(false);
});

test("a superseded REST snapshot cannot roll back a newer SSE refresh", async ({
  page,
}) => {
  await page.goto("/");
  await expect(page.getByRole("rowheader")).toHaveCount(4);
  let release!: () => void;
  let started!: () => void;
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  const firstStarted = new Promise<void>((resolve) => {
    started = resolve;
  });
  let requests = 0;
  await page.route("**/api/v1/vehicles?*", async (r) => {
    const first = ++requests === 1;
    if (first) {
      started();
      await gate;
    }
    await r
      .fulfill({
        json: apiVehicles.map((v) => ({
          ...v,
          batteryPercent: first ? 7 : 33,
        })),
      })
      .catch(() => {});
  });
  await emit(page, "/fleet/stream", "vehicle.updated");
  await firstStarted;
  const cancelled = page.waitForEvent("requestfailed", {
    predicate: (r) => new URL(r.url()).pathname === "/api/v1/vehicles",
  });
  await emit(page, "/fleet/stream", "resync");
  await cancelled;
  await expect(
    page.getByRole("row").filter({ hasText: "API-BIKE-101" }),
  ).toContainText("33%");
  release();
  await expect(
    page.getByRole("row").filter({ hasText: "API-BIKE-101" }),
  ).toContainText("33%");
});
