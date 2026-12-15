import { useEffect, useState } from "react";

/** SSE is an invalidation channel: REST remains the validated source of truth.
 * Coalesce bursts; resnapshot on open/resync because neither service replays events.
 */
export function useLiveUpdates(
  enabled: boolean,
  path: string,
  events: string[],
) {
  const [revision, setRevision] = useState(0);
  const [status, setStatus] = useState("Connecting");
  const [attempt, setAttempt] = useState(0);
  const names = events.join(",");
  useEffect(() => {
    if (!enabled) return;
    let stream: EventSource | undefined;
    let disposed = false;
    let pending: ReturnType<typeof setTimeout> | undefined;
    let heard = Date.now();
    const invalidate = () => {
      heard = Date.now();
      if (pending === undefined)
        pending = setTimeout(() => {
          pending = undefined;
          setRevision((value) => value + 1);
        }, 250);
    };
    const connect = () => {
      heard = Date.now();
      if (!navigator.onLine) {
        setStatus("Offline · data may be stale");
        return;
      }
      setStatus("Connecting");
      const current = new EventSource(`/api/v1${path}`);
      stream = current;
      const active = () => !disposed && stream === current;
      current.onopen = () => {
        if (!active()) return;
        setStatus("Live");
        invalidate();
      };
      current.onerror = () => {
        if (active()) setStatus("Reconnecting · data may be stale");
      };
      current.addEventListener("heartbeat", () => {
        if (active()) heard = Date.now();
      });
      for (const name of names.split(","))
        current.addEventListener(name, () => {
          if (active()) invalidate();
        });
      current.addEventListener("resync", () => {
        if (active()) invalidate();
      });
    };
    connect();
    // Detect a silent connection too; the services promise a heartbeat every 15s.
    const watchdog = setInterval(() => {
      if (navigator.onLine && Date.now() - heard > 45000) {
        stream?.close();
        stream = undefined;
        connect();
      }
    }, 5000);
    const resume = () => {
      stream?.close();
      stream = undefined;
      clearTimeout(pending);
      pending = undefined;
      connect();
    };
    const visibility = () => {
      if (document.visibilityState === "visible") resume();
    };
    const offline = () => {
      stream?.close();
      stream = undefined;
      clearTimeout(pending);
      pending = undefined;
      setStatus("Offline · data may be stale");
    };
    window.addEventListener("online", resume);
    window.addEventListener("offline", offline);
    document.addEventListener("visibilitychange", visibility);
    return () => {
      disposed = true;
      stream?.close();
      window.removeEventListener("online", resume);
      window.removeEventListener("offline", offline);
      document.removeEventListener("visibilitychange", visibility);
      clearInterval(watchdog);
      clearTimeout(pending);
    };
  }, [enabled, path, names, attempt]);
  return {
    revision,
    status: enabled ? status : "Offline demo",
    reconnect: () => setAttempt((v) => v + 1),
  };
}
