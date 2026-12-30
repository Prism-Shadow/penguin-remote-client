import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { signAndroidApk, verifyAndroidApk } from "../../scripts/android-signing.mjs";

vi.mock("node:child_process", () => ({ spawnSync: vi.fn() }));

const version = { versionCode: 4, versionName: "0.1.3" };
const pkg = "package: name='ooo.penguin.remote' versionCode='4' versionName='0.1.3'";
const digest = "ef333082d6c4aa8722d6b59e6ac198f904a0dce76e4ceb75945a31d3b991edd3";
const certificate = "Signer #1 certificate SHA-256 digest: " + digest;
let dir, output, key;

beforeEach(() => {
  dir = fs.mkdtempSync(path.join(os.tmpdir(), "apk-test-"));
  output = path.join(dir, "app-release.apk");
  key = undefined;
  vi.stubEnv("ANDROID_HOME", dir);
  vi.stubEnv("ANDROID_KEYSTORE_BASE64", Buffer.from("test store").toString("base64"));
  vi.stubEnv("ANDROID_KEY_ALIAS", "test-alias");
  vi.stubEnv("ANDROID_STORE_PASSWORD", "store-secret");
  vi.stubEnv("ANDROID_KEY_PASSWORD", "key-secret");
  vi.stubEnv("GH_TOKEN", "token");
  spawnSync.mockImplementation((command, args, { env }) => {
    expect(env.GH_TOKEN).toBeUndefined();
    expect(env.ANDROID_KEYSTORE_BASE64).toBeUndefined();
    expect(args.join(" ")).not.toContain("-secret");
    if (args.includes("sign")) {
      key = args[args.indexOf("--ks") + 1];
      expect(fs.readFileSync(key, "utf8")).toBe("test store");
      expect(env.ANDROID_STORE_PASSWORD).toBe("store-secret");
      expect(env.ANDROID_KEY_PASSWORD).toBe("key-secret");
      fs.writeFileSync(args[args.indexOf("--out") + 1], "signed bytes");
    } else {
      expect(env.ANDROID_STORE_PASSWORD).toBeUndefined();
      expect(env.ANDROID_KEY_PASSWORD).toBeUndefined();
    }
    return { status: 0, stdout: args.includes("verify") ? certificate + "\r\n" : pkg };
  });
});

afterEach(() => {
  vi.unstubAllEnvs();
  spawnSync.mockReset();
  fs.rmSync(dir, { recursive: true, force: true });
});

describe("Android signing", () => {
  it("passes passwords only to apksigner sign and cleans up the temporary store", () => {
    signAndroidApk(dir, version);
    expect(fs.readFileSync(output, "utf8")).toBe("signed bytes");
    expect(fs.existsSync(path.dirname(key))).toBe(false);
    expect(spawnSync.mock.calls.map(([, args]) => args[0] === "-jar" ? args[2] : args[0]))
      .toEqual(["dump", "-c", "sign", "verify", "dump"]);
  });

  it("refuses to sign when a secret is missing", () => {
    vi.stubEnv("ANDROID_STORE_PASSWORD", "");
    expect(() => signAndroidApk(dir, version)).toThrow("ANDROID_STORE_PASSWORD");
    expect(spawnSync).not.toHaveBeenCalled();
  });

  it("removes the key and withholds the output if the signed APK fails verification", () => {
    const run = spawnSync.getMockImplementation();
    spawnSync.mockImplementation((command, args, opts) => args.includes("verify")
      ? { status: 1, stderr: "sensitive tool output" } : run(command, args, opts));
    expect(() => signAndroidApk(dir, version)).toThrow(/^Android apksigner verification failed$/);
    expect(fs.existsSync(path.dirname(key))).toBe(false);
    expect(fs.existsSync(output)).toBe(false);
  });

  it.each(["", certificate.replace(digest, "0".repeat(64)), certificate + "\n" + certificate.replace("#1", "#2")])
    ("rejects absent, unexpected or multiple signers (case %#)", report => {
      spawnSync.mockReturnValueOnce({ status: 0, stdout: report });
      expect(() => verifyAndroidApk(output, version)).toThrow("certificate");
    });

  it.each([pkg.replace("remote", "other"), pkg.replace("'4'", "'3'"), pkg.replace("0.1.3", "0.1.2"),
    pkg + "\napplication-debuggable"])
    ("rejects mismatched or debuggable packages (case %#)", info => {
      spawnSync.mockReturnValueOnce({ status: 0, stdout: certificate })
        .mockReturnValueOnce({ status: 0, stdout: info });
      expect(() => verifyAndroidApk(output, version)).toThrow("non-debuggable");
    });
});
