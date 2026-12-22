import { readFileSync } from "node:fs";
import { createContext, runInContext } from "node:vm";
import { describe, expect, it } from "vitest";

const script = readFileSync(new URL("../../mobile/ios/PenguinRemote/Resources/harness-notifications.js", import.meta.url), "utf8");

function bridge(platform: "android" | "ios") {
  const messages: Record<string, unknown>[] = [];
  const intervals: (() => void)[] = [];
  let value: string | null = null;
  let unavailable = false;
  let acknowledgment = "settings-synced";
  const postMessage = (raw: string) => {
    const message = JSON.parse(raw);
    messages.push(message);
    return Promise.resolve(message.action === "settings" ? acknowledgment : "granted");
  };
  const window = {
    addEventListener() {},
    ...(platform === "android"
      ? { PenguinRemoteCompletion: { postMessage } }
      : { webkit: { messageHandlers: { PenguinRemoteCompletion: { postMessage } } } }),
  };
  Object.assign(window, { top: window });
  const context = createContext({
    window,
    document: { addEventListener() {} },
    localStorage: {
      getItem(key: string) {
        expect(key).toBe("penguin.notifications");
        if (unavailable) throw new Error("storage blocked");
        return value;
      },
    },
    setInterval(callback: () => void) { intervals.push(callback); },
    setTimeout() {},
  });
  return {
    run() { runInContext(script, context); },
    tick() { for (const interval of intervals) interval(); },
    set(valueToStore: string | null) { value = valueToStore; },
    blockStorage() { unavailable = true; },
    rejectAcknowledgment() { acknowledgment = "default"; },
    refresh() { runInContext("window.PenguinRemoteRefreshNotifications()", context); },
    messages,
    settings: () => messages.filter(message => message.action === "settings"),
  };
}

describe("mobile completion preference bridge", () => {
  it.each(["android", "ios"] as const)("synchronizes %s opt-in and opt-out", async platform => {
    const web = bridge(platform);
    web.run();
    await Promise.resolve();
    expect(web.settings()).toEqual([{ action: "settings", enabled: false }]);
    web.set("1");
    web.tick();
    await Promise.resolve();
    web.tick();
    expect(web.settings()).toHaveLength(2);
    web.set("0");
    web.tick();
    expect(web.settings().at(-1)).toEqual({ action: "settings", enabled: false });
    web.refresh();
    expect(web.settings()).toHaveLength(4);
  });

  it("keeps requesting notification status when storage is unavailable", () => {
    const web = bridge("android");
    web.blockStorage();
    web.run();
    expect(web.settings()).toHaveLength(0);
    expect(web.messages.some(message => message.action === "status")).toBe(true);
  });

  it("retries iOS settings if the page was not ready for the bridge", async () => {
    const web = bridge("ios");
    web.rejectAcknowledgment();
    web.run();
    await Promise.resolve();
    web.tick();
    expect(web.settings()).toHaveLength(2);
  });
});


describe("native push lifecycle wiring", () => {
  const android = readFileSync(new URL("../../mobile/android/app/src/main/java/ooo/penguin/remote/RemotePush.kt", import.meta.url), "utf8");
  const activity = readFileSync(new URL("../../mobile/android/app/src/main/java/ooo/penguin/remote/MainActivity.kt", import.meta.url), "utf8");
  const local = readFileSync(new URL("../../mobile/android/app/src/main/java/ooo/penguin/remote/CompletionNotifications.kt", import.meta.url), "utf8");
  const ios = readFileSync(new URL("../../mobile/ios/PenguinRemote/CompletionNotifications.swift", import.meta.url), "utf8");

  it("keeps Android delivery and account retirement on the same monitor", () => {
    expect(android).toMatch(/@Synchronized fun display\(/);
    expect(android).toMatch(/@Synchronized fun authLost\(/);
    expect(android).toMatch(/@Synchronized fun login\(/);
    expect(android).toMatch(/@Synchronized private fun retireBinding\([\s\S]*?cancelDisplayed\(context\)/);
    expect(android).toMatch(/private fun cancelDisplayed\([\s\S]*?CompletionNotifications\.clearForAccount/);
    expect(android).toMatch(/@Synchronized fun display\([\s\S]*?RemotePushPolicy\.canReceive\([\s\S]*?manager.notify\(/);
  });

  it("bounds Android provider readiness and renews only near expiry", () => {
    expect(android).toContain("minOf(capabilityReadyUntil, providerReadyUntil)");
    expect(android).toContain('response.optLong("leaseExpiresAt", 0L)');
    expect(android).toContain("leaseExpiresAt - 86_400_000");
    expect(android).toMatch(/private fun refreshBinding\([\s\S]*?write\("status"[\s\S]*?clearProvider\(\)[\s\S]*?scheduleRecovery\(context\)/);
    expect(android).toContain("retryDelay = (retryDelay * 2).coerceAtMost(300_000)");
  });

  it("separates persistent receipt authorization from volatile provider readiness", () => {
    const clearProvider = android.match(/private fun clearProvider\(\) \{([^}]+)\}/)?.[1];
    expect(clearProvider).not.toContain("preferences");
    expect(android).toMatch(/BindingStatus\.UNAVAILABLE -> \{\s*clearProvider\(\)\s*scheduleRecovery\(context\)/);
    expect(android).toMatch(/BindingStatus\.ACCOUNT_LOST -> \{\s*authLost\(context\)/);
    expect(android).toMatch(/BindingStatus\.BINDING_LOST -> \{\s*clearReceiveAuthorization\(context\)/);
    expect(android).toMatch(/@Synchronized fun beginProbe\([\s\S]*?invalidateChangedSession\(context\)/);
    expect(android).toMatch(/@Synchronized fun display\([\s\S]*?invalidateChangedSession\(context\)/);
  });

  it("routes native and FCM presentation through the same Activity focus lifecycle", () => {
    expect(activity).toContain("RemotePush.activityResumed(false, false)");
    expect(activity).toContain("RemotePush.activityResumed(true, hasWindowFocus())");
    expect(activity).toContain("RemotePush.windowFocusChanged(hasFocus)");
    expect(local).toContain("RemotePush.displayLocalCompletion");
    expect(android).toContain("RemotePushPolicy.shouldDisplayLocalNotification(activityResumed, windowFocused, ready)");
    expect(android).toContain("RemotePushPolicy.shouldDisplaySystemNotification(activityResumed, windowFocused)");
  });

  it("bounds iOS provider readiness independently and checks binding status", () => {
    expect(ios).toContain("min(providerUntil, capabilityUntil)");
    expect(ios).toContain('response["leaseExpiresAt"] as? NSNumber');
    expect(ios).toContain("lease.addingTimeInterval(-86_400)");
    expect(ios).toMatch(/private func refreshBinding\([\s\S]*?writePush\("status"[\s\S]*?clearProvider\(\)[\s\S]*?scheduleRecovery\(\)/);
    expect(ios).toContain("retryDelay = min(retryDelay * 2, 300)");
  });
});
