(() => {
    const bridge = window.webkit?.messageHandlers?.PenguinRemoteConnection ?? window.PenguinRemoteConnection;
    const installed = "data-penguin-remote-menu-installed";
    const entryMarker = "data-penguin-remote-connection";
    if (!bridge || document.documentElement.hasAttribute(installed)) return;
    document.documentElement.setAttribute(installed, "");

    function rowLabel(row) {
        // Penguin UI renders the label separately from the status text and trailing version.
        const label = row.querySelector(":scope > span > span.block.truncate");
        return (label ?? row).textContent.trim();
    }

    function accountRows(menu) {
        const rows = Array.from(menu.querySelectorAll('button[role="menuitem"]'))
            .filter(row => row.closest('[role="menu"]') === menu);
        const settings = rows.find(row => /^(\u8bbe\u7f6e|Settings)$/.test(rowLabel(row)));
        const appInfo = rows.find(row => /^(\u5e94\u7528\u4fe1\u606f|About|App info|App information)\s*(?:v\d|$)/i.test(rowLabel(row)));
        return settings && appInfo && menu.getClientRects().length ? settings : null;
    }

    function addEntry(trigger) {
        if (trigger.getAttribute("aria-expanded") !== "true") return;
        const controlled = trigger.getAttribute("aria-controls");
        const associated = controlled ? document.getElementById(controlled) : null;
        const wrapper = trigger.closest(".relative") ?? trigger.parentElement;
        let candidates = associated
            ? [associated, ...associated.querySelectorAll('[role="menu"]')].filter(menu => menu.matches('[role="menu"]'))
            : Array.from(wrapper?.querySelectorAll('[role="menu"]') ?? []);
        // New account buttons may be wrapped one level deeper. Portaled menus
        // are only considered when there is a single expanded menu trigger.
        if (!associated && !candidates.length) {
            candidates = Array.from(wrapper?.parentElement?.querySelectorAll('[role="menu"]') ?? []);
        }
        const accountAvatar = trigger.querySelector('[data-default-avatar="user"], img.rounded-full.object-cover');
        if (!associated && !candidates.length && accountAvatar &&
            document.querySelectorAll('button[aria-haspopup="menu"][aria-expanded="true"]').length === 1) {
            candidates = Array.from(document.querySelectorAll('[role="menu"]'));
        }
        const menus = candidates.filter(accountRows);
        if (menus.length !== 1) return;
        const menu = menus[0];
        if (menu.querySelector("[" + entryMarker + "]")) return;
        const settings = accountRows(menu);

        const entry = document.createElement("button");
        entry.type = "button";
        entry.setAttribute("role", "menuitem");
        entry.setAttribute(entryMarker, "");
        entry.className = settings.className;
        const label = document.createElement("span");
        label.className = settings.firstElementChild?.className ?? "";
        label.textContent = rowLabel(settings) === "\u8bbe\u7f6e" ? "\u8fdc\u7a0b\u8fde\u63a5" : "Remote connection";
        entry.append(label);
        entry.addEventListener("click", event => {
            if (!event.isTrusted) return;
            trigger.click();
            bridge.postMessage("open");
        });
        settings.after(entry);
    }

    document.addEventListener("click", event => {
        const trigger = event.target instanceof Element
            ? event.target.closest('button[aria-haspopup="menu"]')
            : null;
        if (trigger) requestAnimationFrame(() => addEntry(trigger));
    }, true);
    function syncMenu() {
        const expanded = document.querySelectorAll('button[aria-haspopup="menu"][aria-expanded="true"]');
        if (expanded.length === 1) addEntry(expanded[0]);
    }
    let syncScheduled = false;
    new MutationObserver(() => {
        if (syncScheduled) return;
        syncScheduled = true;
        requestAnimationFrame(() => {
            syncScheduled = false;
            syncMenu();
        });
    }).observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ["aria-expanded"] });
    syncMenu();

    // Match only the mobile navigation drawer's own safe-area wrapper.
    const style = document.createElement("style");
    style.textContent = '.anim-drawer-left > div:has(> .h-full.bg-surface-muted) { background: var(--ui-surface-muted); }';
    document.head.append(style);
})();
