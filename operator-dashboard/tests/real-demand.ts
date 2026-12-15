import {
  expect,
  test,
  type APIRequestContext,
  type Locator,
} from "@playwright/test";
import { spawnSync } from "node:child_process";
import { appendFileSync, writeFileSync } from "node:fs";
import path from "node:path";

export function compose(...args: string[]) {
  const base: string[] = JSON.parse(process.env.FLEET_SMOKE_COMPOSE_ARGS!);
  expect(base[base.indexOf("--project-name") + 1]).toMatch(
    /^week5-real-\d+-\d+$/,
  );
  const result = spawnSync("docker", [...base, ...args], {
    cwd: process.env.WEEK5_ROOT,
    windowsHide: true,
    encoding: "utf8",
    timeout: 150000,
  });
  appendFileSync(
    path.join(process.env.WEEK5_OUTPUT!, "workflow.log"),
    [args.join(" "), result.stdout, result.stderr].join("\n") + "\n",
  );
  expect(result.status, result.stderr + result.stdout).toBe(0);
  return result.stdout.trim();
}
const fleet = "fleet-management-service";
const sql = (query: string) =>
  compose(
    "exec",
    "-T",
    "postgres",
    "psql",
    "-XAtq",
    "-U",
    "fleet",
    "-v",
    "ON_ERROR_STOP=1",
    "-c",
    query,
  );
const mcp = (...args: string[]) =>
  compose(
    "exec",
    "-T",
    "ai-mcp-service",
    "node",
    "scripts/kafka-smoke.mjs",
    ...args,
  );
export function audit(approved: string, rejected: string) {
  expect(approved).not.toBe(rejected);
  mcp("audit", approved, rejected);
}
export async function inspectPlan(detail: Locator, request: APIRequestContext) {
  await detail.getByText("Trace and validation", { exact: true }).click();
  const trace = detail.locator(".trace-facts dd");
  const id = await trace.first().innerText();
  const plan = await (await request.get("/api/v1/proposals/" + id)).json();
  expect(plan.planner.mode).toBe("DETERMINISTIC_MOCK");
  expect(await trace.allTextContents()).toEqual(
    expect.arrayContaining([
      plan.runId,
      plan.snapshot.snapshotId,
      plan.audit.correlationId,
      plan.audit.outputSha256,
    ]),
  );
  expect(
    plan.actions.some(
      (a: { type: string; targetAreaId?: string }) =>
        a.type === "REDISTRIBUTE" && a.targetAreaId === "area_south",
    ),
  ).toBeTruthy();
  for (const summary of await detail
    .locator(".proposal-action-evidence summary")
    .all())
    await summary.click();
  await expect(
    detail.getByText(/area_south=4 requested trips/).first(),
  ).toBeVisible();
  await detail
    .page()
    .screenshot({ path: test.info().outputPath(id + ".png"), fullPage: true });
  return id;
}
export async function prepareDemand(
  request: APIRequestContext,
  vehicles: { id: string }[],
) {
  const [bike, , reserve] = vehicles;
  const start = async (key: string, id: string, status: number) => {
    const response = await request.post("/api/v1/rentals", {
      headers: { "Idempotency-Key": "week5-" + key },
      data: { vehicleId: id, riderId: "rider-" + key },
    });
    expect(response.status(), await response.text()).toBe(status);
    return response.json();
  };
  const finish = async (id: string) => {
    const response = await request.post("/api/v1/rentals/" + id + "/return", {
      data: { latitude: 48.2102, longitude: 16.3598 },
    });
    expect((await response.json()).status).toBe("COMPLETED");
  };
  expect(sql("select count(*) from demand_cutover")).toBe("0");
  // Keep the seed and both manual runs in the same UTC hour.
  const remaining = 3600000 - (Date.now() % 3600000);
  if (remaining < 180000)
    await new Promise((resolve) => setTimeout(resolve, remaining + 1000));
  const cross = await start("cross", bike.id, 201);
  sql(`insert into rentals (id,vehicle_id,rider_id,status,started_at,ended_at,start_latitude,start_longitude,end_latitude,end_longitude,start_battery_percent,end_battery_percent,idempotency_key)
 select 'rnt_hist'||i,'${reserve.id}','rider-history','COMPLETED',ts,ts+interval '1 minute',48.1858,16.3758,48.21,16.36,88,85,'history-'||i
 from generate_series(1,6) i cross join lateral (select case when i=6 then now()-interval '8 days' when i=5 then now()-interval '6 days'
 else date_trunc('hour',now())-i*interval '10 minutes' end ts) t`);
  compose("stop", fleet);
  for (const scenario of ["duplicate-event", "out-of-order"]) {
    compose(
      "--profile",
      "telemetry",
      "run",
      "--rm",
      "--no-deps",
      "-e",
      "TELEMETRY_SIMULATOR_ENABLED=true",
      "-e",
      "TELEMETRY_SIMULATOR_SCENARIO=" + scenario,
      "-e",
      "TELEMETRY_SIMULATOR_VEHICLE_ID=" + reserve.id,
      "-e",
      "SPRING_MAIN_WEB_APPLICATION_TYPE=none",
      "telemetry",
    );
  }
  compose("up", "-d", "--no-deps", "--wait", fleet);
  await expect
    .poll(
      async () =>
        (await (await request.get("/api/v1/vehicles/" + reserve.id)).json())
          .batteryPercent,
      { timeout: 45000 },
    )
    .toBe(73);
  const completed = () =>
    sql(
      "select count(*) from demand_cutover where backfill_done_at is not null",
    );
  await expect.poll(completed, { timeout: 90000 }).toBe("1");
  expect(
    JSON.parse(sql("select zone_snapshot from demand_cutover")),
  ).toContainEqual(
    expect.objectContaining({
      id: "zone_stage",
      centerLatitude: 48.25,
      centerLongitude: 16.42,
      radiusMeters: 300,
    }),
  );
  for (let i = 0; i < 2; i++)
    expect((await start("busy", bike.id, 409)).code).toBe(
      "VEHICLE_NOT_AVAILABLE",
    );
  await finish(cross.id);
  await finish(cross.id);
  const live = await start("live", bike.id, 201);
  expect((await start("live", bike.id, 200)).id).toBe(live.id);
  await finish(live.id);
  // Registration automatically puts depleted bikes in maintenance. Exercise the safety-net branch separately.
  sql(`update vehicles set battery_percent=9 where id='${reserve.id}'`);
  try {
    for (let i = 0; i < 2; i++)
      expect((await start("low", reserve.id, 409)).code).toBe(
        "BATTERY_TOO_LOW",
      );
  } finally {
    sql(`update vehicles set battery_percent=73 where id='${reserve.id}'`);
  }
  expect(
    sql(
      "select count(*) from rentals,demand_cutover where idempotency_key='week5-cross' and started_at < cutover_at and ended_at >= cutover_at",
    ),
  ).toBe("1");
  const observations = () =>
    sql(
      "select json_agg(json_build_array(observation_id,pickup_zone_id,outcome,floor(extract(epoch from requested_at)*1000)) order by observation_id) from demand_observations",
    );
  const rows = observations();
  expect(
    sql(
      "select string_agg(replace(idempotency_key,'week5-','')||':'||outcome,',' order by replace(idempotency_key,'week5-','')) from demand_observations",
    ),
  ).toBe(
    "busy:UNSERVED,cross:COMPLETED,history-1:COMPLETED,history-2:COMPLETED,history-3:COMPLETED,history-4:COMPLETED,history-5:COMPLETED,live:COMPLETED,low:UNSERVED",
  );
  sql("update demand_cutover set backfill_done_at=null");
  await expect.poll(completed, { timeout: 90000 }).toBe("1");
  expect(observations()).toBe(rows);
  mcp("real-demand", rows);
}

export async function route(request: APIRequestContext, vehicleId: string) {
  const config = path.join(process.env.WEEK5_OUTPUT!, "route.yaml");
  writeFileSync(
    config,
    JSON.stringify({
      services: {
        telemetry: {
          environment: {
            TELEMETRY_SIMULATOR_SCENARIO: "route-following",
            TELEMETRY_SIMULATOR_ENABLED: "true",
            TELEMETRY_SIMULATOR_VEHICLE_ID: vehicleId,
            TELEMETRY_LOG_FORMAT: "logstash",
          },
        },
      },
    }),
  );
  const args = ["-f", config, "--profile", "telemetry"];
  compose(...args, "up", "--no-deps", "-d", "telemetry");
  const location = async () =>
    (await (await request.get("/api/v1/locations/" + vehicleId)).json())
      .latitude;
  for (const lat of [48.2102, 48.2104])
    await expect.poll(location, { timeout: 45000, intervals: [300] }).toBe(lat);
  const metric = compose(
    "exec",
    "-T",
    "ai-mcp-service",
    "node",
    "-e",
    "fetch('http://telemetry:8080/actuator/metrics/telemetry.simulator.readings?tag=result:success').then(r=>r.text()).then(console.log)",
  );
  expect(JSON.parse(metric).measurements[0].value).toBeGreaterThanOrEqual(2);
  compose(...args, "logs", "--no-color", "telemetry");
  compose(...args, "stop", "telemetry");
}
