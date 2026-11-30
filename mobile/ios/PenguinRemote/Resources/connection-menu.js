(() => {
    const bridge = window.webkit?.messageHandlers?.PenguinRemoteConnection ?? window.PenguinRemoteConnection;
    const installed = "data-penguin-remote-menu-installed";
    const entryMarker = "data-penguin-remote-connection";
    if (!bridge || document.documentElement.hasAttribute(installed)) return;
    document.documentElement.setAttribute(installed, "");

    function addEntry(trigger) {
        if (trigger.getAttribute("aria-expanded") !== "true") return;
        const menus = trigger.parentElement?.querySelectorAll('[role="menu"]') ?? [];
        for (const menu of menus) {
            if (menu.querySelector("[" + entryMarker + "]")) continue;
            const rows = Array.from(menu.querySelectorAll(':scope > button[role="menuitem"]'));
            const settings = rows.find(row => /^(设置|Settings)$/.test(row.textContent.trim()));
            const appInfo = rows.find(row => /^(应用信息|App info|App information)\s*(?:v\d|$)/i.test(row.textContent.trim()));
            if (!settings || !appInfo) continue;

            const entry = document.createElement("button");
            entry.type = "button";
            entry.setAttribute("role", "menuitem");
            entry.setAttribute(entryMarker, "");
            entry.className = settings.className;
            const label = document.createElement("span");
            label.className = settings.firstElementChild?.className ?? "";
            label.textContent = settings.textContent.trim() === "设置" ? "远程连接" : "Remote connection";
            entry.append(label);
            entry.addEventListener("click", event => {
                if (!event.isTrusted) return;
                trigger.click();
                bridge.postMessage("open");
            });
            settings.after(entry);
        }
    }

    document.addEventListener("click", event => {
        const trigger = event.target instanceof Element
            ? event.target.closest('button[aria-haspopup="menu"]')
            : null;
        if (trigger) requestAnimationFrame(() => addEntry(trigger));
    }, true);
    document.querySelectorAll('button[aria-haspopup="menu"][aria-expanded="true"]').forEach(addEntry);
})();
