(() => {
    const devices = navigator.mediaDevices;
    const bridge = window.PenguinRemoteMicrophone;
    if (!devices?.getUserMedia || !bridge) return;
    const original = devices.getUserMedia.bind(devices);
    const denied = () => new DOMException("Microphone access is not available from this frame.", "NotAllowedError");

    // WebChromeClient exposes an origin, not the requesting frame. Require
    // a main-frame bridge acknowledgement before starting audio capture.
    if (window !== window.top) {
        devices.getUserMedia = async () => { throw denied(); };
        return;
    }
    let next = 0;
    let pending;
    bridge.onmessage = ({ data }) => {
        if (!pending || data !== `allowed:${pending.id}` && data !== `denied:${pending.id}`) return;
        const request = pending;
        pending = null;
        clearTimeout(request.timer);
        request.resolve(data.startsWith("allowed:"));
    };
    let capturing = false;
    devices.getUserMedia = async constraints => {
        if (!constraints?.audio || constraints.video || capturing) throw denied();
        capturing = true;
        const id = String(++next);
        try {
            const allowed = await new Promise(resolve => {
                const timer = setTimeout(() => {
                    if (pending?.id !== id) return;
                    pending = null;
                    resolve(false);
                }, 5000);
                pending = { id, resolve, timer };
                bridge.postMessage(`prepare:${id}`);
            });
            if (!allowed) throw denied();
            return await original(constraints);
        } finally {
            capturing = false;
            bridge.postMessage(`release:${id}`);
        }
    };
})();
