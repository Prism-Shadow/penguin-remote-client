(() => {
    if (window.top !== window || location.protocol !== "https:" || window.__penguinRemoteDownloads) return;
    const android = window.PenguinRemoteDownload;
    const ios = window.webkit?.messageHandlers?.PenguinRemoteDownload;
    if (!android && !ios) return;
    window.__penguinRemoteDownloads = true;

    const chunkSize = 64 * 1024;
    const idleTimeout = 60_000;
    let waiting;
    let running = false;
    let lastBusyNotice = -Infinity;
    if (android) {
        android.onmessage = ({ data }) => waiting?.(data);
    }

    function send(message) {
        if (ios) return ios.postMessage(message);
        return new Promise((resolve, reject) => {
            const timer = setTimeout(() => {
                waiting = undefined;
                reject(new Error("Download bridge timed out"));
            }, idleTimeout);
            waiting = (reply) => {
                clearTimeout(timer);
                waiting = undefined;
                resolve(reply);
            };
            android.postMessage(JSON.stringify(message));
        });
    }

    function reportBusy() {
        const now = performance.now();
        if (now - lastBusyNotice < 2000) return;
        lastBusyNotice = now;
        const message = { op: "busy" };
        if (ios) void ios.postMessage(message).catch(() => {});
        else android.postMessage(JSON.stringify(message));
    }

    function decodeName(value) {
        try { return decodeURIComponent(value); } catch { return value; }
    }

    function encodeChunk(bytes) {
        let binary = "";
        for (let offset = 0; offset < bytes.length; offset += 8192) {
            binary += String.fromCharCode(...bytes.subarray(offset, offset + 8192));
        }
        return btoa(binary);
    }

    function responseName(response) {
        const header = response.headers.get("content-disposition") ?? "";
        const encoded = /(?:^|;)\s*filename\*\s*=\s*UTF-8'[^']*'([^;]+)/i.exec(header)?.[1]?.trim();
        if (encoded) return decodeName(encoded);
        const plain = /(?:^|;)\s*filename\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^;]+))/i.exec(header);
        return (plain?.[1]?.replace(/\\(.)/g, "$1") ?? plain?.[2]?.trim()) || "";
    }

    // Keep the Blob reachable across Harness's synchronous click/remove/revoke sequence.
    const blobs = new Map();
    const createObjectURL = URL.createObjectURL;
    const revokeObjectURL = URL.revokeObjectURL;
    URL.createObjectURL = function (object) {
        const url = createObjectURL.call(this, object);
        if (object instanceof Blob) blobs.set(url, object);
        return url;
    };
    URL.revokeObjectURL = function (url) {
        revokeObjectURL.call(this, url);
        blobs.delete(String(url));
    };

    async function transfer(url, hint, blob) {
        const id = crypto.randomUUID();
        const controller = new AbortController();
        let timer;
        let reader;
        function refreshTimeout() {
            clearTimeout(timer);
            timer = setTimeout(() => controller.abort(), idleTimeout);
        }
        try {
            refreshTimeout();
            // Start before the first await, including for blob URLs created outside this page.
            const response = blob ? new Response(blob) : await fetch(url, {
                credentials: "same-origin",
                redirect: "error",
                signal: controller.signal,
            });
            if (response.status !== 200 || !response.body) throw new Error("Download response failed");
            const mime = response.headers.get("content-type")?.split(";")[0]?.trim() ?? "";
            const nameFromHeader = responseName(response);
            if (url.protocol === "https:" && !nameFromHeader &&
                /^(text\/html|application\/json)$/i.test(mime)) {
                throw new Error("Download payload missing");
            }
            const name = nameFromHeader || hint ||
                (url.protocol === "blob:" ? "download" : decodeName(url.pathname.split("/").pop())) || "download";
            reader = response.body.getReader();
            const started = await send({ op: "begin", id, name, mime });
            if (started === "busy") return;
            if (started !== "ok") throw new Error("Could not start download");
            while (true) {
                refreshTimeout();
                const { done, value } = await reader.read();
                if (done) break;
                for (let offset = 0; offset < value.length; offset += chunkSize) {
                    const data = encodeChunk(value.subarray(offset, offset + chunkSize));
                    if (await send({ op: "chunk", id, data }) !== "ok") throw new Error("Could not write file");
                }
            }
            if (await send({ op: "finish", id }) !== "ok") throw new Error("Could not save file");
        } catch {
            await send({ op: "error", id }).catch(() => {});
        } finally {
            clearTimeout(timer);
            controller.abort();
            if (reader) void reader.cancel().catch(() => {});
            running = false;
        }
    }

    window.addEventListener("click", (event) => {
        const anchor = event.target instanceof Element ? event.target.closest("a[download][href]") : null;
        if (!anchor || event.defaultPrevented) return;
        const url = new URL(anchor.href, location.href);
        if (url.origin !== location.origin || !["https:", "blob:"].includes(url.protocol)) return;
        event.preventDefault();
        if (running) {
            reportBusy();
            return;
        }
        running = true;
        void transfer(url, anchor.download, blobs.get(url.href));
    }, true);
})();
