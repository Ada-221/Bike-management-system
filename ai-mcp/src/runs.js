import { randomUUID } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";
import { HOUR_MS } from "./demand.js";
import { fingerprint } from "./events.js";
import { enqueueAudit } from "./audit.js";
import { ServiceError } from "./errors.js";

function newRun(id, mode, now, slot) {
  return {
    runId: `run_${id}`, correlationId: `corr_${id}`, mode, status: "QUEUED",
    queuedAt: now.toISOString(), startedAt: null, finishedAt: null, proposalIds: [], error: null,
    ...(slot && { scheduledFor: slot }),
  };
}

export function createRuns({ store, plan, nightlyMode, scheduledReady = () => true, clock = () => new Date(), pollMs = 100 }) {
  const abort = new AbortController();
  let worker;

  async function schedule() {
    const now = clock();
    const slot = new Date(Math.floor((now.getTime() - 2 * HOUR_MS) / (24 * HOUR_MS)) * 24 * HOUR_MS + 2 * HOUR_MS).toISOString();
    const { nightlySlot } = await store.read();
    if (nightlySlot && nightlySlot >= slot) return;
    await store.update((state) => {
      if (state.nightlySlot || now.toISOString() === slot) {
        const run = newRun(fingerprint(["nightly", slot]).slice(0, 24), nightlyMode, now, slot);
        (state.runs ??= {})[run.runId] ??= run;
      }
      state.nightlySlot = slot;
    });
  }

  async function step() {
    if (nightlyMode) await schedule();
    if (!plan) return false;
    const queued = Object.values((await store.read()).runs ?? {}).find((run) => run.status === "QUEUED" && (!run.scheduledFor || scheduledReady()));
    if (!queued) return false;
    const run = await store.update((state) => {
      const current = state.runs[queued.runId];
      current.status = "RUNNING";
      current.startedAt = clock().toISOString();
      return current;
    });
    let proposal, failure;
    try {
      proposal = await plan(run, (record) => store.update((state) => {
        (state.runEvidence ??= {})[run.runId] = { ...record, validation: "IN_PROGRESS" };
      }));
    } catch (error) {
      failure = { code: error.code ?? "INTERNAL_ERROR", message: error.code ? error.message : "The planner could not complete the run", retryable: error.retryable ?? false };
      if (!error.code) console.error(error);
    }
    const finalize = (state) => {
      const current = state.runs[run.runId];
      current.finishedAt = clock().toISOString();
      current.status = failure ? "FAILED" : "COMPLETED";
      current.error = failure ?? null;
      const record = (state.runEvidence ??= {})[run.runId] ??= {};
      record.validation = failure ? "FAILED" : proposal ? "PASSED" : "NO_PROPOSAL";
      if (proposal) {
        state.proposals[proposal.proposalId] = proposal;
        current.proposalIds = [proposal.proposalId];
        record.proposal = proposal;
        enqueueAudit(state, proposal);
      }
    };
    // Retry a transient replacement failure with the computed result so the
    // provider is never called a second time for the same execution.
    for (;;) {
      try { await store.update(finalize); break; }
      catch (error) {
        if (abort.signal.aborted) throw error;
        console.error(`Planner result persistence pending: ${error.message}`);
        await delay(1000, undefined, { signal: abort.signal }).catch(() => {});
      }
    }
    return true;
  }

  return {
    async init() {
      await store.update((state) => {
        for (const run of Object.values(state.runs ?? {})) {
          if (run.status !== "RUNNING") continue;
          run.status = "FAILED";
          run.finishedAt = clock().toISOString();
          run.error = { code: "RUN_INTERRUPTED", message: "The planner restarted during this run", retryable: true };
          ((state.runEvidence ??= {})[run.runId] ??= {}).validation = "FAILED";
        }
      });
      if (nightlyMode) await schedule();
    },
    async submit(key, body) {
      if (typeof key !== "string" || !/^[!-~]{1,200}$/.test(key) || key.includes(",")) throw new ServiceError("INVALID_ARGUMENT", "A single Idempotency-Key of 1–200 visible ASCII characters is required");
      if (!body || typeof body !== "object" || Array.isArray(body) || Object.keys(body).some((field) => field !== "mode") ||
        (Object.hasOwn(body, "mode") && !["MOCK", "LLM"].includes(body.mode))) throw new ServiceError("INVALID_ARGUMENT", "Run mode must be MOCK or LLM");
      const mode = body.mode ?? "MOCK";
      return store.update((state) => {
        const keys = state.runKeys ??= {};
        const runs = state.runs ??= {};
        const hash = fingerprint(key);
        if (keys[hash]) {
          const existing = runs[keys[hash]];
          if (existing.mode !== mode) throw new ServiceError("IDEMPOTENCY_CONFLICT", "This key is already associated with a different planner mode");
          return existing;
        }
        if (!plan) throw new ServiceError("PLANNER_DISABLED", "Configure demand and planner areas to enable runs");
        const run = newRun(randomUUID(), mode, clock());
        keys[hash] = run.runId;
        runs[run.runId] = run;
        return run;
      });
    },
    async get(id) {
      const { runs } = await store.read();
      return runs && Object.hasOwn(runs, id) ? runs[id] : null;
    },
    start() {
      if (!plan || worker) return;
      worker = (async () => {
        while (!abort.signal.aborted) {
          try { if (await step()) continue; }
          catch (error) {
            console.error(`Planner worker: ${error.message}`);
            await delay(1000, undefined, { signal: abort.signal }).catch(() => {});
          }
          await delay(pollMs, undefined, { signal: abort.signal }).catch(() => {});
        }
      })();
    },
    async stop() { abort.abort(); await worker; },
  };
}
