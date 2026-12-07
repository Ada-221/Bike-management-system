import { useEffect, useMemo, useRef, useState } from "react";
import { decide, getProposal, getProposals, type Proposal } from "../api/week4";
import { FleetApiError } from "../api/fleet";
import { useFleetResource } from "../hooks/useFleetResource";
import { ResourceNotice } from "./ResourceNotice";

const explain = (error: unknown) =>
  error instanceof FleetApiError
    ? `${error.message} (${error.code}${error.correlationId ? ` · ${error.correlationId}` : ""})`
    : "Unable to confirm the service response.";
import type { PlannerState } from "../hooks/usePlanner";
const empty = async () => [] as Proposal[];
export function ProposalReview({
  demo,
  operator,
  onOperatorChange,
  planner,
}: {
  demo: boolean;
  operator: string;
  onOperatorChange: (id: string) => void;
  planner: PlannerState;
}) {
  const list = useFleetResource(
    demo ? empty : getProposals,
    planner.completedRevision,
  );
  const [selected, setSelected] = useState<string | null>(null);
  const [showAll, setShowAll] = useState(false);
  const visible = list.data?.filter(
    (p) => showAll || p.status === "PENDING_APPROVAL",
  );
  const pendingCount = list.data?.filter(
    (p) => p.status === "PENDING_APPROVAL",
  ).length;
  const { run, busy, error, running, launch, retryPending } = planner;
  return (
    <section className="panel proposal-panel" aria-labelledby="proposal-title">
      <p className="eyebrow">Human-led decisions</p>
      <h2 id="proposal-title">Proposal review</h2>
      <p>
        Inspect charging and redistribution suggestions before recording a
        decision. Approval is advisory and does not execute fleet actions.
      </p>
      {demo ? (
        <p role="note">
          Proposal review requires Backend mode. Demo mode never submits
          decisions.
        </p>
      ) : (
        <>
          <div className="decision-buttons">
            <button
              className="action-button"
              disabled={busy || running}
              onClick={() => void launch()}
            >
              {busy
                ? "Submitting…"
                : retryPending
                  ? "Retry planner request"
                  : "Run mock planner"}
            </button>
            <button
              className="action-button secondary-button"
              onClick={list.refresh}
            >
              Reload proposals
            </button>
          </div>
          <p className="fine-print">
            Deterministic mock planner; no paid AI model. The service uses its
            configured demand source (synthetic in our local test stack).
          </p>
          {run && (
            <p role="status">
              Run {run.runId}: {run.status}
              {run.status === "COMPLETED" &&
                ` · ${run.proposalIds.length} proposals`}
              {run.status === "FAILED" &&
                ` · ${run.error?.code ?? "PLANNER_ERROR"}: ${run.error?.message ?? "Planning failed"}`}
            </p>
          )}
          {error && <p role="alert">{error}</p>}
          <ResourceNotice
            name="proposals"
            loading={list.loading}
            error={list.error}
            hasData={list.data !== null}
            retry={list.refresh}
          />
          {list.data && (
            <div className="proposal-filter">
              <p>
                {pendingCount} awaiting a decision · {list.data.length} total
                proposals
              </p>
              <button
                className="action-button secondary-button"
                aria-pressed={showAll}
                onClick={() => setShowAll((v) => !v)}
              >
                {showAll ? "Show pending only" : "Show all proposals"}
              </button>
            </div>
          )}
          {list.data?.length === 0 && (
            <p>
              No proposals yet. A completed run can legitimately produce no
              actions.
            </p>
          )}
          {!showAll &&
            list.data &&
            list.data.length > 0 &&
            visible?.length === 0 && (
              <p>
                No proposals are awaiting a decision. Choose Show all proposals
                to inspect recorded decisions.
              </p>
            )}
          <ul className="proposal-list">
            {visible?.map((p) => (
              <li key={p.proposalId}>
                <button
                  className="proposal-select"
                  aria-pressed={selected === p.proposalId}
                  onClick={() => setSelected(p.proposalId)}
                >
                  <strong>{p.proposalId}</strong>
                  <span>
                    {p.status.replaceAll("_", " ")} · {p.actions.length} actions
                    · {new Date(p.createdAt).toLocaleString()}
                  </span>
                </button>
              </li>
            ))}
          </ul>
          {selected && (
            <ProposalDetail
              key={selected}
              id={selected}
              onDecision={list.refresh}
              operator={operator}
              onOperatorChange={onOperatorChange}
            />
          )}
        </>
      )}
    </section>
  );
}

function ProposalDetail({
  id,
  onDecision,
  operator,
  onOperatorChange,
}: {
  id: string;
  onDecision: () => void;
  operator: string;
  onOperatorChange: (id: string) => void;
}) {
  const loader = useMemo(
    () => (signal?: AbortSignal) => getProposal(id, signal),
    [id],
  );
  const resource = useFleetResource(loader);
  const [comment, setComment] = useState("");
  const [choice, setChoice] = useState<"approve" | "reject" | null>(null);
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState("");
  const [now, setNow] = useState(Date.now());
  const data = resource.data;
  const proposal = data?.data;
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    if (proposal) heading.current?.focus();
  }, [!!proposal]);
  useEffect(() => {
    if (proposal?.approval.decision) {
      setUncertain(false);
      setError("");
    }
  }, [proposal]);
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 30000);
    return () => clearInterval(timer);
  }, []);
  useEffect(() => {
    if (
      !data ||
      data.data.status === "PENDING_APPROVAL" ||
      data.audit === "CONFIRMED"
    )
      return;
    const timer = setTimeout(resource.refresh, 3000);
    return () => clearTimeout(timer);
  }, [data, resource.error]);
  const age = proposal ? now - Date.parse(proposal.snapshot.readModelAsOf) : 0;
  const expired = age >= 24 * 60 * 60 * 1000;
  const valid =
    /^operator_[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/.test(operator.trim()) &&
    comment.trim().length <= 1000;
  const disabled =
    busy ||
    resource.loading ||
    !!resource.error ||
    uncertain ||
    !valid ||
    proposal?.status !== "PENDING_APPROVAL";
  const submit = async () => {
    if (
      !choice ||
      disabled ||
      lock.current ||
      (choice === "approve" && expired)
    )
      return;
    lock.current = true;
    setBusy(true);
    setError("");
    try {
      await decide(id, choice, operator.trim(), comment);
      setChoice(null);
      resource.refresh();
      onDecision();
    } catch (e) {
      setChoice(null);
      // A lost response may follow a committed decision. Never automatically repeat POST.
      setUncertain(true);
      setError(
        `${explain(e)} Reload the recorded decision before attempting anything else.`,
      );
      resource.refresh();
      onDecision();
    } finally {
      lock.current = false;
      setBusy(false);
    }
  };
  return (
    <article className="proposal-detail" aria-label="Selected proposal">
      <ResourceNotice
        name="proposal details"
        loading={resource.loading}
        error={resource.error}
        hasData={data !== null}
        retry={resource.refresh}
      />
      {proposal && (
        <>
          <h3 ref={heading} tabIndex={-1}>
            {proposal.proposalId}
          </h3>
          <p>
            <strong>{proposal.status.replaceAll("_", " ")}</strong> ·{" "}
            {proposal.planner.mode} · {proposal.planner.modelId}
          </p>
          <p>
            Evidence as of{" "}
            {new Date(proposal.snapshot.readModelAsOf).toLocaleString()} ·{" "}
            {Math.max(0, Math.floor(age / 60000))} minutes old.
          </p>
          {expired && (
            <p role="note">
              Evidence is at least 24 hours old. Approval is disabled; rejection
              remains available. The server makes the final expiry check.
            </p>
          )}
          {age < -60000 && (
            <p role="note">
              Evidence time is ahead of this device. Check the device clock.
            </p>
          )}
          {proposal.actions.map((a) => (
            <section key={a.actionId} className="proposal-action">
              <h4>
                {a.type === "CHARGE"
                  ? "Charge vehicle"
                  : "Redistribute vehicles"}{" "}
                · {a.priority}
              </h4>
              <p>
                {a.type === "CHARGE"
                  ? `${a.vehicleId} · ${a.currentAreaId} · Target ${a.targetBatteryPercent}% battery`
                  : `${a.vehicleIds?.join(", ")} · ${a.sourceAreaId} → ${a.targetAreaId}`}
              </p>
              <p>{a.rationale}</p>
              {a.warnings.length ? (
                <ul aria-label="Warnings">
                  {a.warnings.map((w, i) => (
                    <li key={i}>{w}</li>
                  ))}
                </ul>
              ) : (
                <p>No warnings supplied.</p>
              )}
              <details>
                <summary>Supporting evidence</summary>
                {a.sourceEvidence.map((e, i) => (
                  <p key={i}>
                    {e.toolName} · {e.readModelAsOf}
                    <br />
                    {e.vehicleIds?.join(", ")} {e.areaIds?.join(", ")}
                    <br />
                    {e.observation}
                  </p>
                ))}
              </details>
            </section>
          ))}
          <details>
            <summary>Trace and validation</summary>
            <dl className="trace-facts">
              <dt>Run</dt>
              <dd>{proposal.runId}</dd>
              <dt>Snapshot</dt>
              <dd>{proposal.snapshot.snapshotId}</dd>
              <dt>Correlation</dt>
              <dd>{proposal.audit.correlationId}</dd>
              <dt>Output SHA-256</dt>
              <dd>{proposal.audit.outputSha256}</dd>
              <dt>Planner / prompt version</dt>
              <dd>
                {proposal.planner.plannerVersion} /{" "}
                {proposal.audit.promptTemplateVersion}
              </dd>
              <dt>Validation</dt>
              <dd>
                {Object.entries(proposal.audit.validation)
                  .map(([k, v]) => `${k}: ${v}`)
                  .join(" · ")}
              </dd>
            </dl>
            {proposal.snapshot.sources.map((s, i) => (
              <p className="hash" key={i}>
                {s.toolName} · {s.readModelAsOf}
                <br />
                SHA-256: {s.resultSha256}
              </p>
            ))}
          </details>
          {proposal.approval.decision ? (
            <div role="status">
              <h4>Recorded decision</h4>
              <p>
                {proposal.approval.decision.outcome} by{" "}
                {proposal.approval.decision.operatorId} ·{" "}
                {new Date(
                  proposal.approval.decision.decidedAt,
                ).toLocaleString()}
              </p>
              <p>{proposal.approval.decision.comment}</p>
              <p>
                Audit delivery:{" "}
                {data.audit === "CONFIRMED"
                  ? "Confirmed"
                  : "Pending confirmation; decision is saved"}
                . No fleet action was executed.
              </p>
            </div>
          ) : (
            <div className="decision-form">
              <label>
                Operator ID
                <input
                  value={operator}
                  onChange={(e) => onOperatorChange(e.target.value)}
                  placeholder="operator_yourname"
                  autoComplete="off"
                  maxLength={73}
                  disabled={busy}
                />
              </label>
              <p className="fine-print">
                Use your assigned ID: operator_ followed by 3–64 letters,
                numbers, underscores or hyphens. This identifies the decision;
                it is not a login.
              </p>
              <p className="fine-print">
                Your operator ID is kept while this page is open and cleared
                when you reload.
              </p>
              <label>
                Decision comment (optional)
                <textarea
                  value={comment}
                  onChange={(e) => setComment(e.target.value)}
                  maxLength={1000}
                  disabled={busy}
                />
              </label>
              <div className="decision-buttons">
                <button
                  className="action-button"
                  disabled={disabled || expired}
                  onClick={() => setChoice("approve")}
                >
                  Approve
                </button>
                <button
                  className="action-button secondary-button"
                  disabled={disabled}
                  onClick={() => setChoice("reject")}
                >
                  Reject
                </button>
              </div>
              {choice && (
                <div
                  className="confirmation"
                  role="group"
                  aria-label="Confirm decision"
                >
                  <p>
                    Confirm {choice} for {id} as {operator.trim()}? This
                    decision is permanent and advisory.
                  </p>
                  <button
                    className="action-button"
                    disabled={disabled || (choice === "approve" && expired)}
                    onClick={() => void submit()}
                  >
                    {busy ? "Saving…" : "Confirm decision"}
                  </button>
                  <button
                    className="action-button secondary-button"
                    disabled={busy}
                    onClick={() => setChoice(null)}
                  >
                    Cancel
                  </button>
                </div>
              )}
            </div>
          )}
          {error && <p role="alert">{error}</p>}
          {uncertain && (
            <button
              className="action-button secondary-button"
              disabled={resource.loading}
              onClick={async () => {
                try {
                  const latest = await getProposal(id);
                  resource.refresh();
                  onDecision();
                  if (latest.data.status === "PENDING_APPROVAL") {
                    setUncertain(false);
                    setError("");
                  }
                } catch (e) {
                  setError(explain(e));
                }
              }}
            >
              Check recorded decision
            </button>
          )}
        </>
      )}
    </article>
  );
}
