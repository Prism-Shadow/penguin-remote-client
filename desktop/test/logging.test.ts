import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { desktopLogSink, nativeLogLines, appendDesktopLog, MAX_LOG_BYTES } from "../src/logging.js";

const directories: string[] = [];

function logPath(): string {
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), "remote-log-test-"));
  directories.push(directory);
  return path.join(directory, "penguin-remote.log");
}

afterEach(() => {
  for (const directory of directories.splice(0)) {
    if (path.dirname(path.resolve(directory)) !== path.resolve(os.tmpdir())) throw new Error("Unexpected test directory");
    fs.rmSync(directory, { recursive: true, force: true });
  }
});

describe("desktop diagnostic logs", () => {
  it("preserves UTF-8 output with timestamps", async () => {
    const file = logPath();
    await appendDesktopLog(file, "连接诊断");
    expect(fs.readFileSync(file, "utf8")).toMatch(/^\[.+Z\] 连接诊断\n$/);
  });

  it("rotates a full log and retains only one backup", async () => {
    const file = logPath();
    fs.writeFileSync(file, "a".repeat(MAX_LOG_BYTES));
    fs.writeFileSync(file + ".1", "obsolete");
    await appendDesktopLog(file, "first new event");
    expect(fs.statSync(file + ".1").size).toBe(MAX_LOG_BYTES);
    expect(fs.readFileSync(file, "utf8")).toContain("first new event");
    fs.writeFileSync(file, "b".repeat(MAX_LOG_BYTES));
    await appendDesktopLog(file, "second new event");
    expect(fs.readFileSync(file + ".1", "utf8")).toBe("b".repeat(MAX_LOG_BYTES));
    expect(fs.readdirSync(path.dirname(file))).toHaveLength(2);
  });
});

it("reassembles structured diagnostics and discards raw native output", () => {
  const output: string[] = [];
  const consume = nativeLogLines(line => output.push(line));
  consume("Penguin Remote client is ready: http://127.0.0.1:12345\nAuthorization: private\n");
  consume('{"event":"private","component":"frpc_control"}\n');
  consume('{"event":"heartbeat_write_');
  consume('completed","component":"frpc_control","attempt":4,"durationMs":0,"cookie":"private","grant":42}\n');
  consume("x".repeat(8193) + "\n[harness] event=session_retry_completed reason=issued\n");
  expect(output).toHaveLength(2);
  expect(JSON.parse(output[0]!)).toEqual({ event:"heartbeat_write_completed", component:"frpc_control", attempt:4, durationMs:0 });
  expect(output[1]).toContain("session_retry_completed");
});

it("keeps only structured work health transitions and their safe fields", () => {
  const output: string[] = [];
  const consume = nativeLogLines(line => output.push(line));
  for (const event of ["data_plane_degraded", "data_plane_recovered"]) {
    const safe = { component: "frpc_control", event, attempt: 1, work: 7, consecutiveWorkFailures: 3, dataPlaneSequence: 2,
      ...(event === "data_plane_degraded" ? { stage: "proxy_dial", reason: "timeout" } : { durationMs: 2200 }) };
    consume(JSON.stringify({ ...safe, address: "private", token: "private", cookie: "private", body: "private" }) + "\n");
    expect(JSON.parse(output.at(-1)!)).toEqual(safe);
  }
});

it("bounds a stalled desktop writer, reports drops and survives failed appends", async () => {
  const output: string[] = [];
  let release!: () => void;
  const pending = new Promise<void>(resolve => { release = resolve; });
  const record = desktopLogSink(async line => {
    if (line === "block") { await pending; throw new Error("disk unavailable"); }
    output.push(line);
  });
  record("block");
  for (let i = 0; i < 260; i++) record("event");
  expect(output).toHaveLength(0);
  release();
  await new Promise<void>(resolve => setImmediate(resolve));
  expect(output).toHaveLength(257);
  expect(JSON.parse(output.at(-1)!)).toEqual({event:"diagnostic_events_dropped",droppedEvents:4});
});
