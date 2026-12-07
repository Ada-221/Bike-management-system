import { defineConfig, loadEnv } from "vite";

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), ["FLEET_", "LOCATION_", "PLANNER_"]);
  const proxy = {
    "/api/v1/locations": {
      target: env.LOCATION_API_TARGET || "http://127.0.0.1:8084",
      changeOrigin: true,
      timeout: 0,
    },
    "/api/v1/proposals": {
      target: env.PLANNER_API_TARGET || "http://127.0.0.1:8083",
      changeOrigin: true,
    },
    "/api/v1/planner": {
      target: env.PLANNER_API_TARGET || "http://127.0.0.1:8083",
      changeOrigin: true,
    },
    "/api/v1": {
      target: env.FLEET_API_TARGET || "http://127.0.0.1:8080",
      changeOrigin: true,
      timeout: 0,
    },
  };
  return { server: { proxy }, preview: { proxy } };
});
