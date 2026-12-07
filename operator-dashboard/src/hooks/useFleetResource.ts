import { useEffect, useRef, useState } from "react";
import { FleetApiError } from "../api/fleet";

type Loader<T> = (signal?: AbortSignal) => Promise<T>;
interface Resource<T> {
  data: T | null;
  error: FleetApiError | null;
  loading: boolean;
  updatedAt: string | null;
}
const empty = { data: null, error: null, loading: true, updatedAt: null };

/** Independent resources let the list remain useful if only the summary fails. */
export function useFleetResource<T>(loader: Loader<T>, revision = 0) {
  const [attempt, setAttempt] = useState(0);
  const invalidate = useRef<() => void>(() => {});
  const lastRevision = useRef(revision);
  const [state, setState] = useState<Resource<T> & { loader: Loader<T> }>({
    ...empty,
    loader,
  });
  useEffect(() => {
    const controller = new AbortController();
    let running = false;
    let queued = false;
    const load = async () => {
      if (running) {
        queued = true;
        return;
      }
      running = true;
      do {
        queued = false;
        setState((previous) => ({
          ...(previous.loader === loader ? previous : empty),
          loader,
          error: null,
          loading: true,
        }));
        try {
          const data = await loader(controller.signal);
          if (!controller.signal.aborted)
            setState({
              data,
              error: null,
              loading: false,
              updatedAt: new Date().toISOString(),
              loader,
            });
        } catch (error) {
          if (!controller.signal.aborted)
            setState((previous) => ({
              ...previous,
              loading: false,
              error:
                error instanceof FleetApiError
                  ? error
                  : new FleetApiError(
                      "Unable to load data. Try again.",
                      "UNKNOWN_ERROR",
                    ),
            }));
        }
        // A slow request is allowed to finish. Events queue one follow-up instead
        // of continually aborting it and starving the UI under steady telemetry.
      } while (queued && !controller.signal.aborted);
      running = false;
    };
    invalidate.current = () => {
      void load();
    };
    lastRevision.current = revision;
    void load();
    return () => controller.abort();
  }, [loader, attempt]);
  useEffect(() => {
    if (lastRevision.current !== revision) {
      lastRevision.current = revision;
      invalidate.current();
    }
  }, [revision]);
  // Never label the previous source's data as belonging to a newly selected source.
  return {
    ...(state.loader === loader ? state : empty),
    refresh: () => setAttempt((value) => value + 1),
  };
}
