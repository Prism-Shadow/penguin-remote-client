(() => {
    if (window !== window.top) return;
    if (window.penguinRemoteRefreshSelection) {
        window.penguinRemoteRefreshSelection();
        return;
    }

    const style = document.createElement("style");
    const theme = window.matchMedia("(prefers-color-scheme: dark)");
    let lastDark;
    function darkPage() {
        const html = document.documentElement;
        if (location.hostname === "qying.site") return false;
        if (html.hasAttribute("data-penguin-ui")) {
            return html.classList.contains("dark");
        }
        // Login providers may use an explicit background without setting color-scheme.
        for (const element of [document.body, html]) {
            if (!element) continue;
            const color = getComputedStyle(element).backgroundColor;
            const rgb = color.match(/^rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?\)$/);
            if (rgb && (rgb[4] === undefined || Number(rgb[4]) >= 0.9)) {
                return 0.2126 * Number(rgb[1]) + 0.7152 * Number(rgb[2]) + 0.0722 * Number(rgb[3]) < 128;
            }
        }
        const scheme = getComputedStyle(html).colorScheme;
        return scheme === "dark" || (scheme.includes("dark") && theme.matches);
    }

    function sync(force = false) {
        if (!document.documentElement) return;
        const dark = darkPage();
        if (!force && dark === lastDark) return;
        lastDark = dark;
        const selection = dark ? "#8bbcff" : "#2462ab";
        const foreground = dark ? "#10243d" : "#ffffff";
        style.textContent = `
            ::selection { background-color: ${selection} !important; color: ${foreground} !important; }
            input, textarea, [contenteditable="true"] { caret-color: ${selection} !important; }
        `;
        (document.head ?? document.documentElement).append(style);
        window.webkit?.messageHandlers?.PenguinRemoteSelection?.postMessage(dark ? "dark" : "light");
    }

    let scheduled = false;
    function schedule() {
        if (scheduled) return;
        scheduled = true;
        requestAnimationFrame(() => {
            scheduled = false;
            sync();
        });
    }
    const observer = new MutationObserver(schedule);
    function start() {
        if (!document.documentElement) return;
        observer.observe(document.documentElement, {
            attributes: true,
            attributeFilter: ["class", "style", "data-theme", "data-color-scheme"]
        });
        if (document.body) observer.observe(document.body, { attributes: true, attributeFilter: ["class", "style"] });
        sync(true);
    }
    window.penguinRemoteRefreshSelection = () => sync(true);
    start();
    document.addEventListener("DOMContentLoaded", start, { once: true });
    window.addEventListener("load", schedule, true);
    theme.addEventListener("change", schedule);
})();
