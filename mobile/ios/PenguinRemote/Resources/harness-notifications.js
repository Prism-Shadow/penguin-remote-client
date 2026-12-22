(() => {
    if (window !== window.top) return;
    const android = window.PenguinRemoteCompletion;
    const ios = window.webkit?.messageHandlers?.PenguinRemoteCompletion;
    if (!android && !ios) return;
    if (window.Notification?.name === "HarnessNotification") return;

    // Harness sends a heartbeat every 20 seconds and closes a silent socket after two.
    const socketStaleMs = 40000;
    const reconnectNoticeMs = 90000;
    const latest = new Map();
    let socket = null;
    let downSince = null;
    let lastFrame = 0;
    let lastAttemptAt = null;
    let interruptionGeneration = 0;
    const pendingIdentityProbes = new Set();
    let upgradeRequired = false;
    const noticeTop = "calc(env(safe-area-inset-top, 0px) + var(--window-band-height, env(titlebar-area-height, 0px)) + 0.75rem)";
    let observedToaster = null;
    let noticeResizeObserver = null;
    const retryEvidenceMs = 60000; // Harness retries within 30s, with a 10s handshake deadline.
    const NativeWebSocket = window.WebSocket;
    if (NativeWebSocket) {
        window.WebSocket = class extends NativeWebSocket {
            constructor(...args) {
                super(...args);
                const endpoint = new URL(this.url);
                if (endpoint.host !== location.host || endpoint.pathname !== "/api/socket") return;
                socket = this;
                // An identity response from an earlier attempt must not reset this socket.
                interruptionGeneration++;
                pendingIdentityProbes.clear();
                upgradeRequired = false;
                lastAttemptAt = Date.now();
                downSince ??= lastAttemptAt;
                this.addEventListener("message", () => {
                    if (socket !== this) return;
                    lastFrame = Date.now();
                    clearInterruption();
                    updateNotice();
                });
                this.addEventListener("close", event => {
                    if (socket !== this) return;
                    if (event.code === 4026) {
                        // Harness stops retrying when the host needs an upgrade.
                        upgradeRequired = true;
                        socket = null;
                        lastFrame = 0;
                        clearInterruption();
                    } else {
                        downSince ??= Date.now();
                    }
                    updateNotice();
                });
            }
        };
    }
    function clearInterruption() {
        downSince = null;
        lastAttemptAt = null;
        // Ignore probes still in flight from an interruption that has ended.
        interruptionGeneration++;
        pendingIdentityProbes.clear();
    }

    function recordFailedIdentityProbe(generation) {
        if (generation !== interruptionGeneration || upgradeRequired || connected()) return;
        lastAttemptAt = Date.now();
        downSince ??= lastAttemptAt;
        updateNotice();
    }

    // Harness retries GET /api/me before opening its first socket and after a
    // failed handshake. Only 401 means there is no identity; all other failed
    // responses can be retried. Observe existing requests, without adding any.
    const nativeFetch = window.fetch;
    if (nativeFetch) {
        window.fetch = function(input, init) {
            const result = nativeFetch.call(this, input, init);
            let endpoint;
            try {
                endpoint = new URL(input instanceof Request ? input.url : input, location.href);
            } catch {
                return result;
            }
            const method = init?.method ?? (input instanceof Request ? input.method : "GET");
            if (method.toUpperCase() !== "GET" || endpoint.origin !== location.origin ||
                endpoint.pathname !== "/api/me") return result;

            if (upgradeRequired) return result;
            const generation = interruptionGeneration;
            const probe = { startedAt: Date.now() };
            pendingIdentityProbes.add(probe);
            return result.then(response => {
                pendingIdentityProbes.delete(probe);
                if (generation !== interruptionGeneration || upgradeRequired) return response;
                if (response.status === 401) {
                    socket = null;
                    lastFrame = 0;
                    clearInterruption();
                    updateNotice();
                } else if (!response.ok) {
                    recordFailedIdentityProbe(generation);
                } else {
                    updateNotice();
                }
                return response;
            }, error => {
                pendingIdentityProbes.delete(probe);
                recordFailedIdentityProbe(generation);
                throw error;
            });
        };
    }
    function connected() {
        return socket?.readyState === NativeWebSocket?.OPEN && lastFrame > 0 &&
            Date.now() - lastFrame < socketStaleMs && downSince === null;
    }
    function positionNotice(notice) {
        if (!notice.isConnected) return;
        if (notice.style.colorScheme) {
            notice.style.colorScheme = document.documentElement.classList.contains("dark") ? "dark" : "light";
        }
        // Harness renders its entire toast stack in a body portal. Keep the
        // persistent status just below the stack, including multi-line toasts.
        const toaster = document.querySelector('body > section[aria-live="polite"][aria-relevant="additions text"].fixed');
        if (observedToaster !== toaster) {
            noticeResizeObserver?.disconnect();
            observedToaster = toaster;
            if (toaster && typeof ResizeObserver !== "undefined") {
                noticeResizeObserver = new ResizeObserver(() => positionNotice(notice));
                noticeResizeObserver.observe(toaster);
            }
        }
        const bounds = toaster?.getBoundingClientRect();
        notice.style.top = bounds && bounds.height > 0
            ? `max(${noticeTop}, calc(${bounds.bottom}px + 0.5rem))`
            : noticeTop;
    }

    function removeNotice(notice) {
        noticeResizeObserver?.disconnect();
        noticeResizeObserver = null;
        observedToaster = null;
        notice?.remove();
    }

    function updateNotice() {
        if (!document.body) return;
        const existing = document.getElementById("penguin-remote-disconnected");
        if (connected()) { removeNotice(existing); return; }
        if (socket && downSince === null && lastFrame && Date.now() - lastFrame >= socketStaleMs) {
            downSince = lastFrame + socketStaleMs;
        }
        // A closed socket alone cannot establish that Harness is retrying. Only
        // display the notice while subsequent connection attempts continue.
        const now = Date.now();
        const recentRetry = lastAttemptAt !== null && lastAttemptAt > downSince &&
            now - lastAttemptAt < retryEvidenceMs;
        // Harness waits for its identity fetch before scheduling another retry.
        // A later probe can still be a real retry after the usual time window,
        // but a single hanging probe without prior failure is not sufficient.
        const pendingRetry = lastAttemptAt !== null &&
            Array.from(pendingIdentityProbes).some(probe => probe.startedAt > downSince);
        const retrying = downSince !== null && (recentRetry || pendingRetry);
        if (!retrying || now - downSince < reconnectNoticeMs) {
            removeNotice(existing);
            return;
        }
        if (existing) {
            positionNotice(existing);
            return;
        }
        const notice = document.createElement("div");
        notice.id = "penguin-remote-disconnected";
        notice.setAttribute("role", "status");
        // Reuse the Harness Toaster layout and NoticeStrip theme hooks. Unlike a
        // transient toast, this status stays visible until the connection recovers.
        notice.className = "pointer-events-none fixed inset-x-0 z-toast flex flex-col items-center px-4";
        notice.style.top = noticeTop;
        const backing = document.createElement("div");
        backing.className = "max-w-lg rounded-lg bg-overlay anim-toast-in";
        const strip = document.createElement("div");
        strip.className = "ui-notice block w-full break-words rounded-md border border-line bg-tone-attention-bg text-tone-attention-fg px-3 py-2 text-left text-sm shadow-lg";
        strip.dataset.tone = "warning";
        strip.dataset.floating = "";
        const body = document.createElement("span");
        body.dataset.slot = "body";
        body.textContent = document.documentElement.lang.startsWith("zh")
            ? "\u8fde\u63a5\u5df2\u65ad\u5f00\uff0c\u6b63\u5728\u91cd\u8fde" : "Disconnected. Reconnecting\u2026";
        strip.append(body);
        backing.append(strip);
        notice.append(backing);
        document.body.append(notice);
        // Older Harness releases used a literal z-index rather than z-toast.
        // Supply the geometry and readable colors even without its UI CSS.
        const computed = getComputedStyle(notice);
        if (computed.position !== "fixed") {
            notice.style.cssText += ";position:fixed;inset-inline:0;display:flex;justify-content:center;padding-inline:1rem;pointer-events:none";
            backing.style.cssText = "max-width:32rem;border-radius:0.5rem";
            strip.style.cssText = "padding:0.5rem 0.75rem;border-radius:0.375rem;border:1px solid;font-size:0.875rem;overflow-wrap:anywhere";
        }
        if (computed.zIndex === "auto") notice.style.zIndex = "100";
        if (!getComputedStyle(strip).getPropertyValue("--ui-tone-attention-bg").trim()) {
            notice.style.colorScheme = document.documentElement.classList.contains("dark") ? "dark" : "light";
            backing.style.backgroundColor = "Canvas";
            strip.style.backgroundColor = "Canvas";
            strip.style.color = "CanvasText";
            strip.style.borderColor = "GrayText";
        }
        positionNotice(notice);
    }
    setInterval(updateNotice, 1000);
    window.PenguinRemoteCanReload = () => {
        // Harness installs a canceling beforeunload listener while forms are
        // dirty. Probe it without navigating: native WebViews may skip the
        // browser's unload dialog when loading a new URL programmatically.
        return window.dispatchEvent(new Event("beforeunload", { cancelable: true }));
    };
    window.PenguinRemoteOpenConversation = path => {
        if (!/^\/chat\/[A-Za-z0-9_-]{1,160}$/.test(path)) return false;
        if (location.pathname === path) {
            document.activeElement?.blur?.();
            return true;
        }
        if (!connected()) return false;
        document.activeElement?.blur?.();
        const notification = latest.get(path.slice(6));
        if (notification && typeof notification.onclick === "function") {
            notification.onclick();
            return true;
        }
        // The existing sidebar control invokes Harness's real navigation handler,
        // including its unsaved-form guard and agent/project context.
        const sessionId = path.slice(6);
        const row = Array.from(document.querySelectorAll('button[data-testid="session-row"][data-session-id]'))
            .find(button => button.dataset.sessionId === sessionId && !button.disabled);
        if (!row) return false;
        row.click();
        return true;
    };
    let permission = "default";
    let nextRequest = 0;
    const pending = new Map();
    if (android) android.onmessage = ({ data }) => {
        let reply;
        try { reply = JSON.parse(data); } catch { return; }
        const resolve = pending.get(reply.id);
        if (!resolve) return;
        pending.delete(reply.id);
        permission = reply.permission;
        resolve(permission);
    };

    function request(action) {
        if (ios) {
            return ios.postMessage(JSON.stringify({ action })).then((result) => {
                permission = result;
                return permission;
            }).catch(() => "default");
        }
        return new Promise((resolve) => {
            const id = ++nextRequest;
            pending.set(id, resolve);
            if (action === "status") {
                setTimeout(() => {
                    if (pending.delete(id)) resolve(permission);
                }, 10000);
            }
            android.postMessage(JSON.stringify({ id, action }));
        });
    }

    // Harness owns account opt-in and completion tracking. Keep its click handler for
    // warm notification taps so the router and current agent follow the target session.
    class HarnessNotification {
        static get permission() {
            return permission;
        }

        static requestPermission(callback) {
            const result = navigator.userActivation.isActive
                ? request("permission")
                : Promise.resolve(permission);
            if (typeof callback === "function") void result.then(callback);
            return result;
        }

        constructor(_title, { tag, body } = {}) {
            if (permission !== "granted" || typeof tag !== "string") return;
            if (tag.length > 180) return;
            const text = typeof body === "string" ? body.trim() : "";
            const normalized = text.replace(/^\u300c\s*\u300d/, "\u300c\u4f1a\u8bdd\u300d").replace(/^"\s*"/, '"Conversation"');
            // Keep the completion suffix even for very long titles.
            const suffix = normalized.match(/\u300d\u5df2\u5b8c\u6210\uff0c\u70b9\u51fb\u67e5\u770b$|" has finished \u2014 click to view$/)?.[0] ?? "";
            const bounded = Array.from(normalized).length > 180
                ? Array.from(normalized.slice(0, normalized.length - suffix.length)).slice(0, 150).join("") + "\u2026" + suffix
                : normalized;
            const payload = JSON.stringify({ action: "notify", tag, body: bounded.replace(/[\u0000-\u001f]/g, " ") });
            if (typeof TextEncoder !== "undefined" && new TextEncoder().encode(payload).length > 2048) return;
            if (tag.startsWith("penguin-task-")) {
                latest.set(tag.slice("penguin-task-".length), this);
                if (latest.size > 100) latest.delete(latest.keys().next().value);
            }
            if (ios) void ios.postMessage(payload).catch(() => {});
            else android.postMessage(payload);
        }
    }

    HarnessNotification.prototype.close = function () {};
    window.Notification = HarnessNotification;
    window.PenguinRemoteRefreshNotifications = () => {
        previousSetting = null;
        syncSetting();
        void request("status");
    };
    let previousSetting = null;
    function syncSetting() {
        let enabled;
        try { enabled = localStorage.getItem("penguin.notifications") === "1"; } catch { return; }
        if (enabled === previousSetting) return;
        previousSetting = enabled;
        const payload = JSON.stringify({action: "settings", enabled});
        if (ios) void ios.postMessage(payload).then(result => {
            if (result !== "settings-synced") previousSetting = null;
        }).catch(() => { previousSetting = null; });
        else android.postMessage(payload);
    }
    setInterval(syncSetting, 1000);
    syncSetting();
    void request("status");
    window.addEventListener("focus", () => { void request("status"); });
    document.addEventListener("visibilitychange", () => {
        if (!document.hidden) void request("status");
    });
})();
