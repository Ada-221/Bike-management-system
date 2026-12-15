import { expect, test } from "@playwright/test";
import {
  prepareDemand,
  route,
  compose,
  audit,
  inspectPlan,
} from "./real-demand";
import { spawnSync } from "node:child_process";

test("real fleet and location SSE plus planner review work together through Docker proxies", async ({
  page,
  request,
}) => {
  const real = Boolean(process.env.WEEK5_OUTPUT);
  test.setTimeout(real ? 600000 : 240000);
  await page.route("https://tile.openstreetmap.org/**", (r) => r.abort());
  await page.goto("/");
  await expect(
    page.getByText("Fleet: Live · Locations: Live", { exact: true }),
  ).toBeVisible();
  const vehicles: any[] = [];
  for (const [label, batteryPercent, latitude, longitude] of [
    ["W4-LIVE-BIKE", 92, 48.2102, 16.3598],
    ["W4-CHARGE-CANDIDATE", 25, 48.1858, 16.3758],
    ["W4-RESERVE", 80, 48.2103, 16.36],
    ["W4-MAINTENANCE", 12, 48.2104, 16.36],
  ] as const) {
    const response = await request.post("/api/v1/vehicles", {
      data: { label, batteryPercent, latitude, longitude, type: "E_BIKE" },
    });
    expect(response.status(), await response.text()).toBe(201);
    vehicles.push(await response.json());
  }
  // No Refresh: committed DB notifications must update both streams and the UI.
  await expect(page.getByRole("rowheader")).toHaveCount(4, { timeout: 30000 });
  await expect(
    page.getByRole("region", { name: "Fleet indicators" }).locator("strong"),
  ).toHaveText(["4", "3", "0", "1"]);
  const marker = page.getByRole("button", { name: /W4-LIVE-BIKE · 92%/ });
  await expect(marker).toBeVisible({ timeout: 30000 });
  const before = await marker.getAttribute("d");
  const args: string[] = JSON.parse(
    process.env.FLEET_SMOKE_COMPOSE_ARGS ?? "[]",
  );
  expect(args[args.indexOf("--project-name") + 1]).toMatch(
    real ? /^week5-real-/ : /^frontend-week[45]-/,
  );
  const docker = process.platform === "win32" ? "docker.exe" : "docker";
  const simulation = spawnSync(
    docker,
    [
      ...args,
      "--profile",
      "telemetry",
      "run",
      "--rm",
      "--no-deps",
      "-e",
      "TELEMETRY_SIMULATOR_ENABLED=true",
      "-e",
      "TELEMETRY_SYNTHETIC_DEMAND_ENABLED=false",
      "-e",
      `TELEMETRY_SIMULATOR_VEHICLE_ID=${vehicles[0].id}`,
      "-e",
      "SPRING_MAIN_WEB_APPLICATION_TYPE=none",
      "telemetry",
    ],
    {
      cwd: process.env.WEEK5_ROOT,
      encoding: "utf8",
      timeout: 90000,
      windowsHide: true,
    },
  );
  expect(simulation.status, simulation.stderr).toBe(0);
  await expect(
    page.getByRole("row").filter({ hasText: "W4-LIVE-BIKE" }),
  ).toContainText("74%", { timeout: 30000 });
  const moved = page.getByRole("button", { name: /W4-LIVE-BIKE · 74%/ });
  await expect.poll(() => moved.getAttribute("d")).not.toBe(before);
  await expect
    .poll(
      async () =>
        (
          await (
            await request.get(`/api/v1/locations/${vehicles[0].id}`)
          ).json()
        ).latitude,
      { timeout: 30000 },
    )
    .toBe(48.2104);
  await page.screenshot({
    path: test.info().outputPath("live-map.png"),
    fullPage: true,
  });

  if (real) await prepareDemand(request, vehicles);

  // Readiness must include demand and backend events before the operator runs planning.
  const ready = spawnSync(
    docker,
    [
      ...args,
      "exec",
      "-T",
      "ai-mcp-service",
      "node",
      "-e",
      `const end=Date.now()+60000; (async()=>{while(Date.now()<end){const r=await fetch('http://127.0.0.1:8083/ready'); if(r.ok){process.exit(0)} await new Promise(r=>setTimeout(r,500))} process.exit(1)})()`,
    ],
    {
      cwd: process.env.WEEK5_ROOT,
      encoding: "utf8",
      timeout: 65000,
      windowsHide: true,
    },
  );
  expect(ready.status, ready.stderr).toBe(0);
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  await page.getByRole("button", { name: "Run mock planner" }).click();
  await expect(page.getByText(/Run run_.*: COMPLETED/)).toBeVisible({
    timeout: 60000,
  });
  const item = page.locator(".proposal-select").first();
  await expect(item).toBeVisible();
  await item.click();
  const detail = page.getByRole("article", { name: "Selected proposal" });
  await expect(
    detail.getByRole("heading", { name: /Charge vehicle/ }),
  ).toBeVisible();
  await expect(detail).toContainText(vehicles[1].id);
  const approvedId = real ? await inspectPlan(detail, request) : "";
  const beforeApproval = await (
    await request.get("/api/v1/vehicles?limit=500")
  ).json();
  await page
    .getByLabel("Operator ID", { exact: true })
    .fill("operator_frontend_lab");
  await page
    .getByLabel("Decision comment (optional)")
    .fill(
      real
        ? "Reviewed real demand."
        : "Reviewed synthetic evidence in Week 4 integration test.",
    );
  await page.getByRole("button", { name: "Approve", exact: true }).click();
  await page
    .getByRole("button", { name: "Confirm decision", exact: true })
    .click();
  await expect(
    page.getByText(/APPROVED by operator_frontend_lab/),
  ).toBeVisible();
  await expect(page.getByText(/Audit delivery: Confirmed/)).toBeVisible({
    timeout: 30000,
  });
  expect(
    await (await request.get("/api/v1/vehicles?limit=500")).json(),
  ).toEqual(beforeApproval);
  await page.screenshot({
    path: test.info().outputPath("approved-proposal.png"),
    fullPage: true,
  });
  // Week 5: recover changes committed while the browser is offline.
  await page.getByRole("button", { name: "Overview", exact: true }).click();
  await page.context().setOffline(true);
  await expect(page.getByText(/Fleet: Offline/)).toBeVisible({
    timeout: 30000,
  });
  const whileOffline = await request.post("/api/v1/vehicles", {
    data: {
      label: "W5-REGISTERED-OFFLINE",
      batteryPercent: 88,
      latitude: 48.209,
      longitude: 16.361,
      type: "E_BIKE",
    },
  });
  expect(whileOffline.status(), await whileOffline.text()).toBe(201);
  await expect(page.getByRole("rowheader")).toHaveCount(4);
  await page.context().setOffline(false);
  await expect(
    page.getByText("Fleet: Live · Locations: Live", { exact: true }),
  ).toBeVisible({ timeout: 30000 });
  await expect(page.getByRole("rowheader")).toHaveCount(5, { timeout: 30000 });
  await expect(
    page.getByRole("region", { name: "Fleet indicators" }).locator("strong"),
  ).toHaveText(["5", "4", "0", "1"]);
  await expect(
    page.getByRole("button", { name: /W5-REGISTERED-OFFLINE · 88%/ }),
  ).toBeVisible({ timeout: 30000 });
  await page.screenshot({
    path: test.info().outputPath("recovered-after-offline.png"),
    fullPage: true,
  });
  // Verify rejection through the same review UI against real proposal storage.
  await page.getByRole("button", { name: "Proposals", exact: true }).click();
  const submittedRun = page.waitForResponse(
    (r) =>
      new URL(r.url()).pathname === "/api/v1/planner/runs" &&
      r.request().method() === "POST",
  );
  await page.getByRole("button", { name: "Run mock planner" }).click();
  const nextRun = await (await submittedRun).json();
  await expect(
    page.getByText(new RegExp(`Run ${nextRun.runId}: COMPLETED`)),
  ).toBeVisible({ timeout: 60000 });
  await page.locator(".proposal-select").first().click();
  const selectedHeading = await page
    .getByRole("article", { name: "Selected proposal" })
    .getByRole("heading", { level: 3 })
    .innerText();
  const rejectedId = real ? await inspectPlan(detail, request) : "";
  const beforeReject = await (
    await request.get("/api/v1/vehicles?limit=500")
  ).json();
  if (real) compose("stop", "kafka");
  await page.getByRole("button", { name: "Reject", exact: true }).click();
  await expect(
    page.getByRole("group", { name: "Confirm decision" }),
  ).toContainText(selectedHeading);
  await page
    .getByRole("button", { name: "Confirm decision", exact: true })
    .click();
  await expect(page.getByText(/REJECTED by operator_frontend_lab/)).toBeVisible(
    { timeout: 30000 },
  );
  if (real) {
    await expect(detail).toContainText("Pending confirmation", {
      timeout: 30000,
    });
    await page.screenshot({
      path: test.info().outputPath("pending.png"),
      fullPage: true,
    });
    compose("up", "-d", "--wait", "kafka");
  }
  await expect(page.getByText(/Audit delivery: Confirmed/)).toBeVisible({
    timeout: 90000,
  });
  expect(
    await (await request.get("/api/v1/vehicles?limit=500")).json(),
  ).toEqual(beforeReject);
  if (real) {
    audit(approvedId, rejectedId);
    await route(request, vehicles[2].id);
  }
  await page.screenshot({
    path: test.info().outputPath("rejected-proposal.png"),
    fullPage: true,
  });
});
