import { spawnSync } from "node:child_process";
import { mkdirSync, writeFileSync, existsSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import assert from "node:assert/strict";
import { createServer } from "vite";

const root = fileURLToPath(new URL("..", import.meta.url));
const milestone = process.argv.includes("--week5") ? "week5" : "week4";
const project = `frontend-${milestone}-${Date.now()}-${process.pid}`;
const evidence = path.join(root, "test-results", project);
mkdirSync(evidence, { recursive: true });
const pins = {
  fleet: "69b618a962dfdb602a5ca169a80806ddde6bce2c",
  mcp: "ea44ed2a0104f91febb4b7c0da93d089e1143b1d",
};
function run(command, args, capture = false, extra = {}) {
  const result = spawnSync(command, args, {
    cwd: root,
    windowsHide: true,
    encoding: "utf8",
    stdio: capture ? "pipe" : "inherit",
    maxBuffer: 30 * 1024 * 1024,
    ...extra,
  });
  if (result.error) throw result.error;
  if (result.status !== 0)
    throw new Error(
      `${command} ${args[0]} failed (${result.status}). ${result.stderr ?? ""}`,
    );
  return result.stdout?.trim();
}
for (const [service, commit] of Object.entries(pins)) {
  const target = path.join(root, "test-results", "service-sources", commit);
  if (!existsSync(path.join(target, "compose.yaml"))) {
    mkdirSync(target, { recursive: true });
    const archive = path.join(evidence, `${service}.tar`);
    run(
      "git",
      ["archive", "--format=tar", `--output=${archive}`, commit],
      false,
      { cwd: path.dirname(root) },
    );
    run("tar", ["-xf", archive, "-C", target]);
  }
  process.env[`WEEK4_${service.toUpperCase()}_SOURCE`] = target.replaceAll(
    "\\",
    "/",
  );
}
writeFileSync(
  path.join(evidence, "source-pins.json"),
  JSON.stringify(pins, null, 2),
);
const docker = process.platform === "win32" ? "docker.exe" : "docker";
const args = [
  "compose",
  "--project-name",
  project,
  ...[
    "compose.smoke.yaml",
    "compose.telemetry-smoke.yaml",
    "compose.week4-smoke.yaml",
  ].flatMap((file) => ["--file", path.join(root, file)]),
];
const compose = (command, capture = false) =>
  run(docker, [...args, ...command], capture);
let success = false;
try {
  compose(["--profile", "telemetry", "config", "--quiet"]);
  compose(["--profile", "telemetry", "build"]);
  compose(["up", "--detach", "--wait", "--wait-timeout", "300"]);
  // Dedicated synthetic staging circle; confined to this test's location DB.
  compose([
    "exec",
    "-T",
    "location-postgres",
    "psql",
    "-v",
    "ON_ERROR_STOP=1",
    "-U",
    "location",
    "-d",
    "location",
    "-c",
    "INSERT INTO zones (id,name,center_latitude,center_longitude,radius_meters) VALUES ('zone_stage','Smoke staging',48.25,16.42,300)",
  ]);
  compose(["--profile", "telemetry", "up", "--detach", "telemetry"]);
  const address = compose(["port", "operator-dashboard", "80"], true);
  assert.match(address, /^127\.0\.0\.1:\d+$/);
  const url = `http://${address}`;
  run(
    process.execPath,
    [
      path.join(root, "node_modules", "@playwright", "test", "cli.js"),
      "test",
      "--config",
      "playwright.week4-live.config.ts",
      "--output",
      path.join(evidence, "browser"),
    ],
    false,
    {
      env: {
        ...process.env,
        FLEET_LIVE_DASHBOARD_URL: url,
        FLEET_SMOKE_COMPOSE_ARGS: JSON.stringify(args),
      },
    },
  );
  const before = {
    FLEET_API_TARGET: process.env.FLEET_API_TARGET,
    LOCATION_API_TARGET: process.env.LOCATION_API_TARGET,
    PLANNER_API_TARGET: process.env.PLANNER_API_TARGET,
  };
  for (const key of Object.keys(before)) process.env[key] = url;
  let dev;
  try {
    dev = await createServer({
      root,
      configFile: path.join(root, "vite.config.ts"),
      server: { host: "127.0.0.1", port: 0 },
    });
  } finally {
    for (const [key, value] of Object.entries(before)) {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    }
  }
  try {
    await dev.listen();
    const address = dev.httpServer.address();
    assert(address && typeof address !== "string");
    for (const route of [
      "/fleet/status",
      "/locations?limit=500",
      "/zones",
      "/proposals",
    ])
      assert.equal(
        (await fetch(`http://127.0.0.1:${address.port}/api/v1${route}`)).status,
        200,
        route,
      );
    console.log("PASS: Vite fleet, location, zone and planner proxies.");
  } finally {
    await dev.close();
  }
  success = true;
} catch (error) {
  console.error(error);
  process.exitCode = 1;
} finally {
  const logs = spawnSync(docker, [...args, "logs", "--no-color"], {
    cwd: root,
    encoding: "utf8",
    windowsHide: true,
    maxBuffer: 30 * 1024 * 1024,
  });
  writeFileSync(
    path.join(evidence, "compose.log"),
    `${logs.stdout ?? ""}\n${logs.stderr ?? ""}`,
  );
  writeFileSync(
    path.join(evidence, "result.txt"),
    `${success ? "PASS" : "FAIL"}\n${project}\n${new Date().toISOString()}\n`,
  );
  try {
    compose([
      "--profile",
      "telemetry",
      "down",
      "--volumes",
      "--remove-orphans",
    ]);
  } catch (error) {
    console.error(error);
    process.exitCode = 1;
  }
  console.log(`Evidence: ${path.relative(root, evidence)}`);
}
