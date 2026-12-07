import { useEffect, useRef, useState } from "react";
import { getRun, startRun, type PlannerRun } from "../api/week4";
import { FleetApiError } from "../api/fleet";

/** App owns this state so navigation cannot lose a pending request's identity. */
export function usePlanner(enabled: boolean) {
  const [run, setRun] = useState<PlannerRun | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [completedRevision, setCompletedRevision] = useState(0);
  const key = useRef<string | null>(null);
  const lock = useRef(false);
  const mounted = useRef(true);
  const running = run?.status === "QUEUED" || run?.status === "RUNNING";
  const explain = (e: unknown) =>
    e instanceof FleetApiError
      ? `${e.message} (${e.code})`
      : "Unable to confirm the planner response.";
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);
  const receive = (next: PlannerRun) => {
    setRun(next);
    setError("");
    if (["COMPLETED", "FAILED"].includes(next.status)) {
      key.current = null;
      setCompletedRevision((v) => v + 1);
    }
  };
  useEffect(() => {
    if (!enabled || !running || !run) return;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    const poll = async () => {
      try {
        const result = await getRun(run.runId, controller.signal);
        if (controller.signal.aborted) return;
        receive(result.data);
        if (["QUEUED", "RUNNING"].includes(result.data.status))
          timer = setTimeout(poll, 1500);
      } catch (e) {
        if (!controller.signal.aborted) {
          setError(explain(e));
          timer = setTimeout(poll, 5000);
        }
      }
    };
    timer = setTimeout(poll, 1500);
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [enabled, running, run?.runId]);
  const launch = async () => {
    if (!enabled || lock.current || running) return;
    lock.current = true;
    setBusy(true);
    setError("");
    key.current ??= crypto.randomUUID();
    try {
      const response = await startRun(key.current);
      if (mounted.current) receive(response.data);
    } catch (e) {
      if (mounted.current)
        setError(`${explain(e)} Retry uses the same idempotency key.`);
    } finally {
      lock.current = false;
      if (mounted.current) setBusy(false);
    }
  };
  return {
    run,
    busy,
    error,
    running,
    completedRevision,
    retryPending: !!key.current && !run,
    launch,
  };
}
export type PlannerState = ReturnType<typeof usePlanner>;
