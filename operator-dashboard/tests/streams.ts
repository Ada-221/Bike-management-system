import type { Page } from "@playwright/test";
export async function fakeStreams(page: Page) {
  await page.addInitScript(() => {
    const streams: FakeSource[] = [];
    class FakeSource extends EventTarget {
      closed = false;
      onopen: (() => void) | null = null;
      onerror: (() => void) | null = null;
      constructor(readonly url: string) {
        super();
        streams.push(this);
      }
      close() {
        this.closed = true;
      }
      send(name: string) {
        if (this.closed) return;
        if (name === "open") this.onopen?.();
        else if (name === "error") this.onerror?.();
        else
          this.dispatchEvent(new MessageEvent(name, { data: "invalidation" }));
      }
    }
    Object.assign(window, {
      EventSource: FakeSource,
      emitStream: (path: string, name: string) =>
        streams
          .filter((s) => s.url.endsWith(path))
          .forEach((s) => s.send(name)),
      closedStreams: () => streams.every((s) => s.closed),
      streamCount: (path: string) =>
        streams.filter((s) => s.url.endsWith(path)).length,
      forceOldOpen: (path: string) =>
        streams.find((s) => s.url.endsWith(path))?.onopen?.(),
    });
  });
}
export const emit = (page: Page, path: string, name: string) =>
  page.evaluate(([p, n]) => (window as any).emitStream(p, n), [path, name]);
