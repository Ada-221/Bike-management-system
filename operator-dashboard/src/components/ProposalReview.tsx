import { useEffect, useMemo, useRef, useState } from "react";
import { decide, getProposal, getProposals, type Proposal } from "../api/week4";
import { FleetApiError, fleetApi } from "../api/fleet";
import type { Vehicle } from "../contracts/fleet";
import { useFleetResource } from "../hooks/useFleetResource";
import type { PlannerState } from "../hooks/usePlanner";
import { ResourceNotice } from "./ResourceNotice";
import {
  actionSummary,
  proposalReference,
  proposalStatus,
  proposalSummary,
} from "./proposalLabels";

const explain = (error: unknown) =>
  error instanceof FleetApiError
    ? `${error.message} (${error.code}${error.correlationId ? ` · ${error.correlationId}` : ""})`
    : "Unable to confirm the service response.";
const empty = async () => [] as Proposal[];
const emptyVehicles = async () => [] as Vehicle[];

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
  const vehicles = useFleetResource(
    demo ? emptyVehicles : fleetApi.listVehicles,
  );
  const labels = useMemo(
    () => new Map(vehicles.data?.map((v) => [v.id, v.label]) ?? []),
    [vehicles.data],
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
      <p className="eyebrow">Operator decisions</p>
      <h2 id="proposal-title">Proposal review</h2>
      <p>
        Select a proposal, review its actions, then record your decision. Each
        proposal is a complete plan: approval or rejection applies to all of its
        actions together.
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
            Mock planning uses the service's configured data. Recording approval
            does not move or charge vehicles automatically.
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
          {vehicles.error && (
            <p className="fine-print">
              Vehicle names could not be loaded. Vehicle IDs are shown instead.
            </p>
          )}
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
          <div className="proposal-workbench">
            <section className="proposal-inbox" aria-label="Choose a proposal">
              <h3>1. Choose a proposal</h3>
              <ul className="proposal-list">
                {visible?.map((p) => (
                  <li key={p.proposalId}>
                    <button
                      className="proposal-select"
                      aria-label={`Review ${proposalSummary(p)} (${p.proposalId})`}
                      aria-pressed={selected === p.proposalId}
                      aria-controls="selected-proposal"
                      onClick={() => {
                        setSelected(p.proposalId);
                        if (selected === p.proposalId)
                          document
                            .getElementById("selected-proposal-heading")
                            ?.focus();
                      }}
                    >
                      <span className="proposal-card-reference">
                        Proposal #{proposalReference(p.proposalId)}
                      </span>
                      <strong>{proposalSummary(p)}</strong>
                      <span>
                        {proposalStatus[p.status]} · {p.actions.length}{" "}
                        {p.actions.length === 1 ? "action" : "actions"}
                      </span>
                      <span className="proposal-card-time">
                        Created {new Date(p.createdAt).toLocaleString()}
                      </span>
                      <span className="proposal-open-label">
                        {selected === p.proposalId
                          ? "Reviewing this proposal →"
                          : "Review this proposal →"}
                      </span>
                    </button>
                  </li>
                ))}
              </ul>
            </section>
            {selected ? (
              <ProposalDetail
                key={selected}
                id={selected}
                labels={labels}
                onDecision={list.refresh}
                operator={operator}
                onOperatorChange={onOperatorChange}
              />
            ) : (
              <div className="proposal-selection-prompt">
                <h3>2. Review and decide</h3>
                <p>
                  Choose “Review this proposal” to see exactly which vehicles
                  and actions are included.
                </p>
                <p>
                  You will enter your operator ID before approving or rejecting
                  the complete proposal.
                </p>
              </div>
            )}
          </div>
        </>
      )}
    </section>
  );
}

function ProposalDetail({
  id,
  labels,
  onDecision,
  operator,
  onOperatorChange,
}: {
  id: string;
  labels: Map<string, string>;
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
  const validOperator = /^operator_[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/.test(
    operator.trim(),
  );
  const valid = validOperator && comment.trim().length <= 1000;
  const disabled =
    busy ||
    resource.loading ||
    !!resource.error ||
    uncertain ||
    !valid ||
    proposal?.status !== "PENDING_APPROVAL";
  const blockedReason = busy
    ? "Saving your decision…"
    : resource.loading
      ? "Loading the latest proposal details…"
      : resource.error
        ? "Reload the proposal details before recording a decision."
        : uncertain
          ? "Check the recorded decision before trying again."
          : !operator.trim()
            ? "Enter an operator ID above to enable Approve and Reject. For this demo, you can use operator_lab."
            : !validOperator
              ? "Use operator_ followed by 3–64 letters, numbers, underscores or hyphens, for example operator_lab."
              : !valid
                ? "Keep the comment within 1,000 characters."
                : "Ready: your decision applies to every action in this proposal.";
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
    <article
      id="selected-proposal"
      className="proposal-detail proposal-review-sheet"
      aria-label="Selected proposal"
    >
      <ResourceNotice
        name="proposal details"
        loading={resource.loading}
        error={resource.error}
        hasData={data !== null}
        retry={resource.refresh}
      />
      {proposal && (
        <>
          <div className="review-sheet-heading">
            <p className="eyebrow">2. Reviewing this proposal</p>
            <h3 ref={heading} id="selected-proposal-heading" tabIndex={-1}>
              Proposal #{proposalReference(id)}
            </h3>
            <p className="review-plan-title">{proposalSummary(proposal)}</p>
            <span
              className={`review-status review-status-${proposal.status.toLowerCase()}`}
            >
              {proposalStatus[proposal.status]}
            </span>
          </div>
          <section
            className="review-plan-overview"
            aria-label="Actions included in this proposal"
          >
            <h4>
              {proposal.actions.length}{" "}
              {proposal.actions.length === 1 ? "action" : "actions"} included in
              this proposal
            </h4>
            <ol>
              {proposal.actions.map((a) => (
                <li key={a.actionId}>{actionSummary(a, labels)}</li>
              ))}
            </ol>
            <p>
              <strong>Your decision covers this complete proposal.</strong>{" "}
              Individual actions cannot be approved separately.
            </p>
            {proposal.actions.some((a) => a.warnings.length > 0) && (
              <div className="review-warning">
                <strong>Warnings to review before deciding</strong>
                <ul>
                  {[
                    ...new Set(proposal.actions.flatMap((a) => a.warnings)),
                  ].map((w) => (
                    <li key={w}>{w}</li>
                  ))}
                </ul>
              </div>
            )}
          </section>
          <p className="review-evidence-age">
            Evidence as of{" "}
            {new Date(proposal.snapshot.readModelAsOf).toLocaleString()} ·{" "}
            {Math.max(0, Math.floor(age / 60000))} minutes old.
          </p>
          {expired && (
            <p className="review-warning" role="note">
              Evidence is at least 24 hours old. Approval is disabled; rejection
              remains available. The server makes the final expiry check.
            </p>
          )}
          {age < -60000 && (
            <p role="note">
              Evidence time is ahead of this device. Check the device clock.
            </p>
          )}
          {proposal.approval.decision ? (
            <section className="proposal-recorded-decision" role="status">
              <h4>Recorded decision for Proposal #{proposalReference(id)}</h4>
              <p>
                <strong>{proposal.approval.decision.outcome}</strong> by{" "}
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
            </section>
          ) : (
            <section
              className="decision-form proposal-decision-card"
              aria-label={`Your decision for Proposal ${proposalReference(id)}`}
            >
              <h4>3. Decide on Proposal #{proposalReference(id)}</h4>
              <p>
                Approve or reject the complete plan shown above. This records
                your review; it does not dispatch vehicles.
              </p>
              <label htmlFor="review-operator">
                Operator ID <span className="required-label">(required)</span>
              </label>
              <input
                id="review-operator"
                aria-label="Operator ID"
                aria-describedby="operator-help decision-help"
                aria-invalid={operator.trim().length > 0 && !validOperator}
                value={operator}
                onChange={(e) => onOperatorChange(e.target.value)}
                placeholder="operator_lab"
                autoComplete="off"
                maxLength={73}
                disabled={busy}
              />
              <p id="operator-help" className="fine-print">
                Use your assigned ID, or operator_lab for this local demo. Your
                operator ID is kept while this page is open and cleared when you
                reload.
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
              <p
                id="decision-help"
                className={`decision-guidance ${!valid ? "decision-guidance-required" : ""}`}
                role="status"
              >
                {blockedReason}
              </p>
              <div className="decision-buttons">
                <button
                  className="action-button"
                  disabled={disabled || expired}
                  aria-describedby="decision-help"
                  onClick={() => setChoice("approve")}
                >
                  Approve
                </button>
                <button
                  className="action-button secondary-button"
                  disabled={disabled}
                  aria-describedby="decision-help"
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
                  <h4>
                    {choice === "approve" ? "Approve" : "Reject"} Proposal #
                    {proposalReference(id)}?
                  </h4>
                  <p>
                    <strong>{proposalSummary(proposal)}</strong>
                  </p>
                  <ol>
                    {proposal.actions.map((a) => (
                      <li key={a.actionId}>{actionSummary(a, labels)}</li>
                    ))}
                  </ol>
                  <p>
                    This {choice === "approve" ? "approval" : "rejection"}{" "}
                    covers {proposal.actions.length}{" "}
                    {proposal.actions.length === 1 ? "action" : "actions"} and
                    will be recorded as {operator.trim()}. The decision is
                    permanent and advisory.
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
            </section>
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
          <section
            className="proposal-action-evidence"
            aria-label="Action rationale and evidence"
          >
            <h4>Action details and evidence</h4>
            {proposal.actions.map((a, index) => (
              <section key={a.actionId} className="proposal-action">
                <h4>
                  {index + 1}.{" "}
                  {a.type === "CHARGE"
                    ? "Charge vehicle"
                    : "Redistribute vehicles"}{" "}
                  · {a.priority}
                </h4>
                <p>{actionSummary(a, labels)}</p>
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
          </section>
          <details className="proposal-technical-trace">
            <summary>Trace and validation</summary>
            <dl className="trace-facts">
              <dt>Full proposal ID</dt>
              <dd>{id}</dd>
              <dt>Run</dt>
              <dd>{proposal.runId}</dd>
              <dt>Snapshot</dt>
              <dd>{proposal.snapshot.snapshotId}</dd>
              <dt>Correlation</dt>
              <dd>{proposal.audit.correlationId}</dd>
              <dt>Planner</dt>
              <dd>
                {proposal.planner.mode} · {proposal.planner.modelId}
              </dd>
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
        </>
      )}
    </article>
  );
}
