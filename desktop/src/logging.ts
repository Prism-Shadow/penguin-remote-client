import fs from "node:fs/promises";

export const MAX_LOG_BYTES = 2 * 1024 * 1024;

export async function appendDesktopLog(filePath: string, message: string): Promise<void> {
  const line = "[" + new Date().toISOString() + "] " + message + "\n";
  if (Buffer.byteLength(line) > MAX_LOG_BYTES) return;
  const size = await fs.stat(filePath).then(stat => stat.size, error => {
    if (error.code !== "ENOENT") throw error;
    return 0;
  });
  if (size + Buffer.byteLength(line) > MAX_LOG_BYTES) {
    await fs.rm(filePath + ".1", { force: true });
    await fs.rename(filePath, filePath + ".1");
  }
  await fs.appendFile(filePath, line, "utf8");
}

export function desktopLogSink(append: (message: string) => Promise<void>) {
  const queue: string[] = [];
  let dropped = 0;
  let busy = false;
  async function drain() {
    busy = true;
    while (queue.length || dropped) {
      let message = queue.shift();
      if (message === undefined) {
        message = JSON.stringify({ event: "diagnostic_events_dropped", droppedEvents: dropped });
        dropped = 0;
      }
      try { await append(message); } catch { /* Disk errors cannot stop the bridge. */ }
    }
    busy = false;
  }
  return (message: string) => {
    if (queue.length >= 256 || message.length > 8192) { dropped++; return; }
    queue.push(message);
    if (!busy) void drain();
  };
}

const fields = new Set([
  "attempt", "work", "connection", "retry", "durationMs", "pongAgeMs", "pingScheduledAgeMs", "pingWrittenAgeMs",
  "consecutiveWorkFailures", "dataPlaneSequence",
  "droppedEvents", "sequence", "heartbeatIntervalSeconds", "heartbeatTimeoutSeconds", "muxKeepaliveSeconds",
  "tcpMux", "retryable", "bytesRead", "bytesWritten", "readIdleMs", "writeIdleMs",
]);

const nativeEvents = new Set([
  "transport_settings", "transport_link", "transport_connect_failed", "transport_open",
  "transport_read_failed", "transport_write_failed", "transport_write_slow", "transport_closed",
  "transport_close_requested", "client_control_close_requested", "diagnostic_events_dropped",
  "connect_attempt", "connect_failed", "connection_established", "proxy_registered", "proxy_failed",
  "authorization_rejected", "control_closed", "control_read_failed", "control_write_failed",
  "heartbeat_scheduled", "heartbeat_write_started", "heartbeat_write_completed", "heartbeat_pong_received",
  "heartbeat_rejected", "heartbeat_auth_failed", "application_heartbeat_timeout",
  "retry_scheduled", "retry_wait_completed", "recovery_completed", "stage_completed",
  "work_requested", "work_dial_started", "work_ready", "work_established", "work_closed", "work_failed",
  "data_plane_degraded", "data_plane_recovered",
]);
const stages = new Set([
  "dial", "open", "tls", "proxy_dial", "proxy", "proxy_tls", "config", "login", "login_read", "login_write",
  "registration", "auth", "deadline", "start", "write", "rejected", "local", "transport",
]);

// Keep only structured native diagnostics and fixed Harness recovery messages.
// The ready URL, general stdout/stderr and partial lines never enter the file.
export function nativeLogLines(append: (message: string) => void) {
  let pending = "";
  let overflow = false;
  return (chunk: string) => {
    const lines = chunk.split("\n");
    for (const [i, part] of lines.entries()) {
      if (pending.length + part.length > 8192) overflow = true;
      if (!overflow) pending += part;
      if (i === lines.length - 1) break;
      const line = overflow ? "" : pending.trim();
      pending = "";
      overflow = false;
      const harness = line.match(/(?:^| )(\[harness\] event=(?:api_token_refresh_(?:started|failed|completed)|session_retry_(?:failed|completed)) reason=(?:unauthorized|token_read_failed|token_not_rotated|token_validation_failed|validated|issued|http_\d{3}|request_or_response_failed))$/);
      if (harness) { append(harness[1]!); continue; }
      if (!line.startsWith("{")) continue;
      try {
        const e = JSON.parse(line);
        if (!["frpc_control", "frpc"].includes(e.component)) continue;
        if (!nativeEvents.has(e.event)) continue;
        if (!stages.has(e.stage)) delete e.stage;
        if (!["Login", "NewWorkConn", "NewProxy", "Ping"].includes(e.operation)) delete e.operation;
        const safe = Object.fromEntries(Object.entries(e).filter(([key, value]) =>
          typeof value === "number" || typeof value === "boolean"
            ? fields.has(key)
            : typeof value === "string" && (key === "time" ? /^[0-9T:.Z-]+$/.test(value) :
              ["component","event","reason","stage","operation"].includes(key) && /^[a-zA-Z_]+$/.test(value))));
        append(JSON.stringify(safe));
      } catch { /* Ignore unrelated native output. */ }
    }
  };
}
