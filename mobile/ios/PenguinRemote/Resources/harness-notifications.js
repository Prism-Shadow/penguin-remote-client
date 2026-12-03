(() => {
    if (window !== window.top) return;
    const android = window.PenguinRemoteCompletion;
    const ios = window.webkit?.messageHandlers?.PenguinRemoteCompletion;
    if ((!android && !ios) || (android && typeof window.Notification !== "undefined")) return;
    if (window.Notification?.name === "HarnessNotification") return;

    let permission = "default";
    let nextRequest = 0;
    const pending = new Map();
    if (android) android.onmessage = ({ data }) => {
        const reply = JSON.parse(data);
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
            android.postMessage(JSON.stringify({ id, action }));
        });
    }

    // Harness owns the account opt-in and completion tracking. The app handles these notices
    // and opens the conversation from the system notification without a renderer callback.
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

        constructor(_title, { tag } = {}) {
            if (permission !== "granted" || typeof tag !== "string") return;
            const payload = JSON.stringify({ action: "notify", tag });
            if (ios) void ios.postMessage(payload).catch(() => {});
            else android.postMessage(payload);
        }
    }

    window.Notification = HarnessNotification;
    void request("status");
    window.addEventListener("focus", () => { void request("status"); });
    document.addEventListener("visibilitychange", () => {
        if (!document.hidden) void request("status");
    });
})();
