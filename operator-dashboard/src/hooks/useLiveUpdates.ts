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
  const names = events.join(",");
  useEffect(() => {
    if (!enabled) return;
    let stream: EventSource;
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
      setStatus("Connecting");
      stream = new EventSource(`/api/v1${path}`);
      stream.onopen = () => {
        setStatus("Live");
        invalidate();
      };
      stream.onerror = () => setStatus("Reconnecting · data may be stale");
      stream.addEventListener("heartbeat", () => {
        heard = Date.now();
      });
      for (const name of names.split(","))
        stream.addEventListener(name, invalidate);
      stream.addEventListener("resync", invalidate);
    };
    connect();
    // Detect a silent connection too; the services promise a heartbeat every 15s.
    const watchdog = setInterval(() => {
      if (Date.now() - heard > 45000) {
        stream.close();
        connect();
      }
    }, 5000);
    return () => {
      stream.close();
      clearInterval(watchdog);
      clearTimeout(pending);
    };
  }, [enabled, path, names]);
  return { revision, status: enabled ? status : "Offline demo" };
}
