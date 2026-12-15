import { FleetApiError } from "./fleet";
import type { Zone } from "../contracts/fleet";

export const object = (v: unknown): v is Record<string, unknown> =>
  typeof v === "object" && v !== null && !Array.isArray(v);
export const text = (v: unknown): v is string =>
  typeof v === "string" && v.trim().length > 0;
export const time = (v: unknown): v is string =>
  text(v) && v.endsWith("Z") && Number.isFinite(Date.parse(v));
const number = (v: unknown): v is number =>
  typeof v === "number" && Number.isFinite(v);
export interface Location {
  vehicleId: string;
  latitude: number;
  longitude: number;
  measuredAt: string;
  source: string;
  updatedAt: string;
}
export interface Evidence {
  toolName: string;
  readModelAsOf: string;
  vehicleIds?: string[];
  areaIds?: string[];
  observation?: string;
}
export interface Action {
  actionId: string;
  type: "CHARGE" | "REDISTRIBUTE";
  priority: string;
  vehicleId?: string;
  vehicleIds?: string[];
  currentAreaId?: string;
  sourceAreaId?: string;
  targetAreaId?: string;
  targetBatteryPercent?: number;
  rationale: string;
  sourceEvidence: Evidence[];
  warnings: string[];
}
export interface Proposal {
  schemaVersion: "1.0";
  proposalId: string;
  runId: string;
  createdAt: string;
  status: "PENDING_APPROVAL" | "APPROVED" | "REJECTED";
  effectPolicy: "HUMAN_APPROVAL_REQUIRED";
  operationalStateChanged: false;
  snapshot: {
    snapshotId: string;
    readModelAsOf: string;
    sources: {
      toolName: string;
      readModelAsOf: string;
      resultSha256: string;
    }[];
  };
  planner: {
    plannerVersion: string;
    mode: string;
    modelProvider: string;
    modelId: string;
    temperature: number;
  };
  actions: Action[];
  audit: {
    correlationId: string;
    createdBy: string;
    promptTemplateVersion: string;
    outputSha256: string;
    validation: Record<string, string>;
  };
  approval: {
    required: true;
    decision?: {
      outcome: "APPROVED" | "REJECTED";
      operatorId: string;
      decidedAt: string;
      comment?: string;
    };
  };
}
export interface PlannerRun {
  runId: string;
  correlationId: string;
  mode: string;
  status: "QUEUED" | "RUNNING" | "COMPLETED" | "FAILED";
  proposalIds: string[];
  error?: { code: string; message: string; retryable: boolean } | null;
}
const strings = (v: unknown): v is string[] =>
  Array.isArray(v) && v.every(text);
const tools = [
  "list_low_battery_vehicles",
  "get_vehicle_availability_by_area",
  "get_demand_by_area",
];
const hash = (v: unknown) => text(v) && /^[a-f0-9]{64}$/.test(v);
const evidence = (v: unknown) =>
  object(v) &&
  text(v.toolName) &&
  tools.includes(v.toolName) &&
  time(v.readModelAsOf) &&
  (v.vehicleIds === undefined || strings(v.vehicleIds)) &&
  (v.areaIds === undefined || strings(v.areaIds)) &&
  (v.observation === undefined || text(v.observation));
export function isProposal(v: unknown): v is Proposal {
  if (
    !object(v) ||
    !object(v.snapshot) ||
    !object(v.planner) ||
    !object(v.audit) ||
    !object(v.approval)
  )
    return false;
  const decision = v.approval.decision;
  return (
    v.schemaVersion === "1.0" &&
    text(v.proposalId) &&
    text(v.runId) &&
    time(v.createdAt) &&
    ["PENDING_APPROVAL", "APPROVED", "REJECTED"].includes(String(v.status)) &&
    v.effectPolicy === "HUMAN_APPROVAL_REQUIRED" &&
    v.operationalStateChanged === false &&
    text(v.snapshot.snapshotId) &&
    time(v.snapshot.readModelAsOf) &&
    Array.isArray(v.snapshot.sources) &&
    v.snapshot.sources.length > 0 &&
    v.snapshot.sources.every(
      (s) => evidence(s) && object(s) && hash(s.resultSha256),
    ) &&
    text(v.planner.plannerVersion) &&
    ["DETERMINISTIC_MOCK", "LLM"].includes(String(v.planner.mode)) &&
    text(v.planner.modelProvider) &&
    text(v.planner.modelId) &&
    number(v.planner.temperature) &&
    v.planner.temperature >= 0 &&
    v.planner.temperature <= 2 &&
    (v.planner.mode !== "DETERMINISTIC_MOCK" ||
      (v.planner.temperature === 0 &&
        Number.isInteger(v.planner.seed) &&
        Number(v.planner.seed) >= 0)) &&
    Array.isArray(v.actions) &&
    v.actions.length > 0 &&
    v.actions.length <= 100 &&
    new Set(v.actions.map((a) => (object(a) ? a.actionId : undefined))).size ===
      v.actions.length &&
    v.actions.every(
      (a) =>
        object(a) &&
        text(a.actionId) &&
        ["LOW", "MEDIUM", "HIGH", "CRITICAL"].includes(String(a.priority)) &&
        text(a.rationale) &&
        strings(a.warnings) &&
        Array.isArray(a.sourceEvidence) &&
        a.sourceEvidence.length > 0 &&
        a.sourceEvidence.every(evidence) &&
        (a.type === "CHARGE"
          ? text(a.vehicleId) &&
            text(a.currentAreaId) &&
            number(a.targetBatteryPercent) &&
            Number.isInteger(a.targetBatteryPercent) &&
            a.targetBatteryPercent >= 1 &&
            a.targetBatteryPercent <= 100
          : a.type === "REDISTRIBUTE" &&
            strings(a.vehicleIds) &&
            a.vehicleIds.length > 0 &&
            text(a.sourceAreaId) &&
            text(a.targetAreaId) &&
            a.sourceAreaId !== a.targetAreaId),
    ) &&
    text(v.audit.correlationId) &&
    v.audit.createdBy === "ai-planner" &&
    text(v.audit.promptTemplateVersion) &&
    hash(v.audit.outputSha256) &&
    object(v.audit.validation) &&
    ["schema", "knownIdGrounding", "hardRules", "approvalSafety"].every(
      (k) =>
        v.audit &&
        object(v.audit) &&
        object(v.audit.validation) &&
        v.audit.validation[k] === "PASSED",
    ) &&
    v.approval.required === true &&
    (v.status === "PENDING_APPROVAL"
      ? decision === undefined
      : object(decision) &&
        decision.outcome === v.status &&
        text(decision.operatorId) &&
        /^operator_[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/.test(decision.operatorId) &&
        time(decision.decidedAt) &&
        (decision.comment === undefined || text(decision.comment)))
  );
}
const isRun = (v: unknown): v is PlannerRun =>
  object(v) &&
  text(v.runId) &&
  text(v.correlationId) &&
  text(v.mode) &&
  ["QUEUED", "RUNNING", "COMPLETED", "FAILED"].includes(String(v.status)) &&
  strings(v.proposalIds) &&
  (v.error == null ||
    (object(v.error) &&
      text(v.error.code) &&
      text(v.error.message) &&
      typeof v.error.retryable === "boolean"));

export async function request<T>(
  path: string,
  validate: (v: unknown) => v is T,
  options: RequestInit = {},
) {
  const timeout = AbortSignal.timeout(10000);
  try {
    const response = await fetch(`/api/v1${path}`, {
      ...options,
      cache: "no-store",
      signal: options.signal
        ? AbortSignal.any([options.signal, timeout])
        : timeout,
      headers: {
        Accept: "application/json",
        "X-Correlation-Id": crypto.randomUUID(),
        ...(options.body ? { "Content-Type": "application/json" } : {}),
        ...options.headers,
      },
    });
    const body: unknown = await response.json().catch(() => null);
    if (!response.ok) {
      const code = object(body) && text(body.code) ? body.code : "HTTP_ERROR";
      const messages: Record<string, string> = {
        PROPOSAL_EXPIRED:
          "This proposal has expired. Reload its recorded state; rejection is still available.",
        PROPOSAL_ALREADY_DECIDED:
          "Another decision is already recorded. Reload to see the final outcome.",
        PLANNER_DISABLED:
          "The planner is not enabled in this service configuration.",
        IDEMPOTENCY_CONFLICT:
          "This request key is already associated with a different planner request.",
        INVALID_ARGUMENT:
          "The service could not accept these values. Check the operator ID and comment.",
        NOT_FOUND: "This resource is no longer available. Reload the list.",
      };
      throw new FleetApiError(
        messages[code] ?? "The service could not complete this request.",
        code,
        response.status,
        object(body) && text(body.correlationId)
          ? body.correlationId
          : undefined,
      );
    }
    if (!validate(body))
      throw new FleetApiError(
        "The service returned an unexpected response. Decisions are unavailable.",
        "INVALID_RESPONSE",
      );
    return {
      data: body,
      audit: response.headers.get("Proposal-Audit-Status"),
      status: response.status,
    };
  } catch (error) {
    if (error instanceof FleetApiError || options.signal?.aborted) throw error;
    throw new FleetApiError(
      "Cannot confirm the service response. Check the connection and reload.",
      timeout.aborted ? "TIMEOUT" : "NETWORK_ERROR",
    );
  }
}
export const getLocations = async (signal?: AbortSignal) =>
  (
    await request(
      "/locations?limit=500",
      (v): v is Location[] =>
        Array.isArray(v) &&
        new Set(v.map((p) => p.vehicleId)).size === v.length &&
        v.every(
          (p) =>
            object(p) &&
            text(p.vehicleId) &&
            number(p.latitude) &&
            Math.abs(p.latitude) <= 90 &&
            number(p.longitude) &&
            Math.abs(p.longitude) <= 180 &&
            time(p.measuredAt) &&
            time(p.updatedAt) &&
            ["REGISTRATION", "TELEMETRY", "RETURN"].includes(String(p.source)),
        ),
      { signal },
    )
  ).data;
export const getZones = async (signal?: AbortSignal) =>
  (
    await request(
      "/zones",
      (v): v is Zone[] =>
        Array.isArray(v) &&
        v.every(
          (z) =>
            object(z) &&
            text(z.id) &&
            text(z.name) &&
            number(z.centerLatitude) &&
            Math.abs(z.centerLatitude) <= 90 &&
            number(z.centerLongitude) &&
            Math.abs(z.centerLongitude) <= 180 &&
            number(z.radiusMeters) &&
            z.radiusMeters > 0,
        ),
      { signal },
    )
  ).data;
export const getProposals = async (signal?: AbortSignal) =>
  (
    await request(
      "/proposals",
      (v): v is Proposal[] => Array.isArray(v) && v.every(isProposal),
      { signal },
    )
  ).data;
export const getProposal = (id: string, signal?: AbortSignal) =>
  request(
    `/proposals/${encodeURIComponent(id)}`,
    (v): v is Proposal => isProposal(v) && v.proposalId === id,
    { signal },
  );
export const decide = (
  id: string,
  outcome: "approve" | "reject",
  operatorId: string,
  comment: string,
) =>
  request(
    `/proposals/${encodeURIComponent(id)}/${outcome}`,
    (v): v is Proposal =>
      isProposal(v) &&
      v.proposalId === id &&
      v.status === (outcome === "approve" ? "APPROVED" : "REJECTED"),
    {
      method: "POST",
      body: JSON.stringify({
        operatorId,
        ...(comment.trim() ? { comment: comment.trim() } : {}),
      }),
    },
  );
export const startRun = (key: string) =>
  request("/planner/runs", isRun, {
    method: "POST",
    headers: { "Idempotency-Key": key },
    body: JSON.stringify({ mode: "MOCK" }),
  });
export const getRun = (id: string, signal?: AbortSignal) =>
  request(
    `/planner/runs/${encodeURIComponent(id)}`,
    (v): v is PlannerRun => isRun(v) && v.runId === id,
    { signal },
  );
