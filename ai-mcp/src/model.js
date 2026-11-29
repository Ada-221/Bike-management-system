import { ServiceError } from "./errors.js";

export function modelConfig(env, source, request = fetch) {
  if (env.MCP_LLM_ENABLED !== "true") return undefined;
  if (source !== "SYNTHETIC" || env.MCP_LLM_SYNTHETIC_EVIDENCE_APPROVED !== "true") {
    throw new Error("LLM mode requires SYNTHETIC demand and explicit approval of synthetic fleet evidence");
  }
  const { MCP_LLM_API_KEY: key, MCP_LLM_MODEL: modelId } = env;
  let endpoint;
  try { endpoint = new URL(env.MCP_LLM_BASE_URL?.replace(/\/+$/, "") + "/chat/completions"); }
  catch { throw new Error("Configure MCP_LLM_BASE_URL with an OpenAI-compatible API base URL"); }
  if (endpoint.protocol !== "https:" || endpoint.username || endpoint.password || endpoint.search || endpoint.hash ||
    !key?.trim() || !modelId?.trim() || modelId.length > 200) throw new Error("Configure an HTTPS LLM endpoint, API key and model ID");
  const timeout = Number(env.MCP_LLM_TIMEOUT_MS ?? 10_000);
  if (!Number.isInteger(timeout) || timeout < 1 || timeout > 60_000) throw new Error("MCP_LLM_TIMEOUT_MS must be between 1 and 60000");
  return {
    identity: { plannerVersion: "2.0.0", mode: "LLM", modelProvider: "openai-compatible", modelId, temperature: 0 },
    async select(evidence) {
      const signal = AbortSignal.timeout(timeout);
      let body;
      try {
        const response = await request(endpoint, {
          method: "POST", redirect: "error", signal, headers: { authorization: `Bearer ${key}`, "content-type": "application/json" },
          body: JSON.stringify({ model: modelId, temperature: 0, response_format: { type: "json_object" }, messages: [
            { role: "system", content: 'Select, order and explain supplied candidate actions for human review. Base explanations only on the supplied evidence. Return JSON {"actions":[{"actionId":"...","priority":"LOW|MEDIUM|HIGH|CRITICAL","rationale":"..."}]}. Use an empty array to abstain.' },
            { role: "user", content: JSON.stringify(evidence) },
          ] }),
        });
        if (!response.ok) throw new Error("Provider HTTP error");
        body = await response.json();
      } catch {
        if (signal.aborted) throw new ServiceError("MODEL_TIMEOUT", "The model provider timed out", true);
        throw new ServiceError("MODEL_PROVIDER_ERROR", "The model provider request failed", true);
      }
      try { return JSON.parse(body.choices[0].message.content); }
      catch { throw new ServiceError("MODEL_OUTPUT_INVALID", "Model response did not contain a JSON selection"); }
    },
  };
}
