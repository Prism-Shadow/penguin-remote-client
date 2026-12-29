import fs from "node:fs";
import vm from "node:vm";
import { expect, it } from "vitest";

const page = fs.readFileSync(new URL("../../cmd/penguin-remote/assets/app.html", import.meta.url), "utf8");

it("ignores delayed snapshots and stale poll errors after restore", async () => {
  const rendered: string[] = [];
  let reject!: (error: Error) => void;
  const pending = new Promise((_, fail) => { reject = fail; });
  const context = vm.createContext({
    api: () => pending,
    render: (s: {connectionStatus: string}) => rendered.push(s.connectionStatus),
    showError: () => rendered.push("stale error"),
  });
  vm.runInContext(page.slice(page.indexOf("let lastStatusSequence"),page.indexOf("function render(s)")),context);
  const poll = vm.runInContext("refresh()",context);
  vm.runInContext(`
    applyStatus({statusSequence: 5, connectionStatus: "reconnecting"});
    applyStatus({statusSequence: 4, connectionStatus: "connected"});
    applyStatus({statusSequence: 6, connectionStatus: "connected"});
  `,context);
  reject(new Error("old request"));
  await poll;
  expect(rendered).toEqual(["reconnecting","connected"]);
});

it("refreshes the local snapshot when a hidden window becomes visible", () => {
  const listeners: Record<string, () => void> = {};
  const document = {
    hidden: true,
    addEventListener: (event: string, callback: () => void) => { listeners[event] = callback; },
  };
  let polls = 0;
  const start = page.indexOf("document.addEventListener('visibilitychange'");
  const end = page.indexOf("window.addEventListener('focus'",start);
  vm.runInNewContext(page.slice(start,end),{
    document, refresh: () => polls++, refreshSubscription: () => undefined,
  });
  listeners.visibilitychange!();
  expect(polls).toBe(0);
  document.hidden = false;
  listeners.visibilitychange!();
  expect(polls).toBe(1);
});
