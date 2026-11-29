import { setTimeout as delay } from "node:timers/promises";
import { fingerprint } from "./events.js";
import { validate } from "./contract.js";
import { ServiceError } from "./errors.js";

export const AUDIT_TOPIC = "fleet.proposal";
const types = { PENDING_APPROVAL: "Created", APPROVED: "Approved", REJECTED: "Rejected" };
const reviewSchema = {
  type: "object", additionalProperties: false, required: ["operatorId"],
  properties: {
    operatorId: { type: "string", pattern: "^operator_[A-Za-z0-9][A-Za-z0-9_-]{2,63}$" },
    comment: { type: "string", minLength: 1, maxLength: 1000 },
  },
};

export function enqueueAudit(state, proposal, status = proposal.status, reconstructed = false) {
  const eventType = `RebalancingProposal${types[status]}`;
  const eventId = `evt_${fingerprint([proposal.proposalId, eventType]).slice(0, 32)}`;
  const decision = status === "PENDING_APPROVAL" ? undefined : proposal.approval.decision;
  const event = {
    schemaVersion: "1.0", eventId, eventType, producer: "ai-mcp-service", proposalId: proposal.proposalId,
    runId: proposal.runId, correlationId: proposal.audit.correlationId, status, createdAt: proposal.createdAt,
    ...(decision && { decidedAt: decision.decidedAt, operatorId: decision.operatorId }), reconstructed,
  };
  const outbox = state.outbox ??= {};
  outbox[eventId] ??= { event, acknowledgedAt: null };
}

export function createAudit({ store, publish, clock = () => new Date(), pollMs = 100 }) {
  const abort = new AbortController();
  let worker;
  async function init() {
    await store.update((state) => {
      for (const proposal of Object.values(state.proposals)) {
        enqueueAudit(state, proposal, "PENDING_APPROVAL", true);
        if (proposal.status !== "PENDING_APPROVAL") enqueueAudit(state, proposal, proposal.status, true);
      }
    });
  }
  async function work() {
    while (!abort.signal.aborted) {
      try {
        // Entries are inserted in creation-before-decision order inside store transactions.
        const entries = Object.values((await store.read()).outbox ?? {});
        const next = entries.find((entry) => !entry.acknowledgedAt);
        if (next) {
          await publish(next.event);
          await store.update((state) => { state.outbox[next.event.eventId].acknowledgedAt = clock().toISOString(); });
          continue;
        }
      } catch (error) {
        console.error(`Proposal audit delivery pending: ${error.message}`);
        await delay(1000, undefined, { signal: abort.signal }).catch(() => {});
      }
      await delay(pollMs, undefined, { signal: abort.signal }).catch(() => {});
    }
  }
  async function detail(id) {
    const state = await store.read();
    if (!Object.hasOwn(state.proposals, id)) return null;
    const proposal = state.proposals[id];
    const eventId = `evt_${fingerprint([id, `RebalancingProposal${types[proposal.status]}`]).slice(0, 32)}`;
    return { proposal, auditStatus: state.outbox?.[eventId]?.acknowledgedAt ? "CONFIRMED" : "PENDING" };
  }
  return {
    init,
    start() { if (publish) worker ??= work(); },
    async stop() { abort.abort(); await worker; },
    detail,
    async decide(id, outcome, body) {
      if (validate(body, reviewSchema).length || (body.comment !== undefined && !body.comment.trim())) throw new ServiceError("INVALID_ARGUMENT", "A valid operatorId and optional nonblank comment are required");
      const exists = await store.update((state) => {
        if (!Object.hasOwn(state.proposals, id)) return false;
        const proposal = state.proposals[id];
        if (proposal.status === outcome) return true;
        if (proposal.status !== "PENDING_APPROVAL") throw new ServiceError("PROPOSAL_ALREADY_DECIDED", "Proposal already has the opposite decision");
        const now = clock();
        if (outcome === "APPROVED" && now.getTime() - Date.parse(proposal.snapshot.readModelAsOf) >= 86_400_000) {
          throw new ServiceError("PROPOSAL_EXPIRED", "The proposal snapshot is at least 24 hours old");
        }
        enqueueAudit(state, proposal, "PENDING_APPROVAL", true);
        proposal.status = outcome;
        proposal.approval.decision = { outcome, operatorId: body.operatorId, decidedAt: now.toISOString(), ...(body.comment !== undefined && { comment: body.comment }) };
        enqueueAudit(state, proposal);
        return true;
      });
      if (!exists) return null;
      const deadline = performance.now() + 2000;
      let result = await detail(id);
      while (publish && result.auditStatus === "PENDING" && performance.now() < deadline && !abort.signal.aborted) {
        await delay(Math.min(pollMs, Math.max(0, deadline - performance.now())));
        result = await detail(id);
      }
      return result;
    },
  };
}
