import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

// Public SHA-256 of the X.509 certificate, independent of the signing secrets.
const certificate = "ef333082d6c4aa8722d6b59e6ac198f904a0dce76e4ceb75945a31d3b991edd3";

function tool(name, args, passwords = {}) {
  const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT;
  if (!sdk) throw new Error("Missing Android SDK");
  const tools = path.join(sdk, "build-tools", "35.0.0");
  const exe = process.platform === "win32" ? ".exe" : "";
  let command = path.join(tools, name + exe);
  if (name === "apksigner") {
    command = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, "bin", "java" + exe) : "java";
    args = ["-jar", path.join(tools, "lib", "apksigner.jar"), ...args];
  }
  // Do not forward GitHub/OSS credentials or the encoded keystore to child processes.
  const { PATH, SystemRoot, TEMP, TMP, HOME, LANG } = process.env;
  const result = spawnSync(command, args, {
    encoding: "utf8", windowsHide: true, timeout: 120000,
    env: { PATH, SystemRoot, TEMP, TMP, HOME, LANG, ...passwords },
  });
  if (result.status !== 0) throw new Error(`Android ${name} ${args.includes("sign") ? "signing" : "verification"} failed`);
  return result.stdout;
}

function checkPackage(file, { versionCode, versionName }) {
  const info = tool("aapt", ["dump", "badging", file]);
  const pkg = /^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'/m.exec(info);
  if (!pkg || pkg[1] !== "ooo.penguin.remote" || Number(pkg[2]) !== versionCode ||
      pkg[3] !== versionName || /^application-debuggable/m.test(info)) {
    throw new Error("Expected a non-debuggable Penguin Remote APK matching the release version");
  }
}

export function verifyAndroidApk(file, version) {
  const report = tool("apksigner", ["verify", "--verbose", "--print-certs", file]);
  const digests = [...report.matchAll(/^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]+)$/gmi)];
  if (digests.length !== 1 || digests[0][1].toLowerCase() !== certificate) {
    throw new Error("Unexpected Android release signing certificate");
  }
  checkPackage(file, version);
}

export function signAndroidApk(directory, version) {
  const input = path.join(directory, "app-release-unsigned.apk");
  const output = path.join(directory, "app-release.apk");
  const secret = name => {
    if (!process.env[name]) throw new Error("Missing signing secret: " + name);
    return process.env[name];
  };
  const store = Buffer.from(secret("ANDROID_KEYSTORE_BASE64"), "base64");
  const alias = secret("ANDROID_KEY_ALIAS");
  const passwords = {
    ANDROID_STORE_PASSWORD: secret("ANDROID_STORE_PASSWORD"),
    ANDROID_KEY_PASSWORD: secret("ANDROID_KEY_PASSWORD"),
  };
  checkPackage(input, version);
  tool("zipalign", ["-c", "4", input]);
  const temp = fs.mkdtempSync(path.join(os.tmpdir(), "android-sign-"));
  try {
    const key = path.join(temp, "release.p12");
    const signed = path.join(temp, "signed.apk");
    fs.writeFileSync(key, store, { mode: 0o600, flag: "wx" });
    tool("apksigner", ["sign", "--ks", key, "--ks-type", "PKCS12", "--ks-key-alias", alias,
      "--ks-pass", "env:ANDROID_STORE_PASSWORD", "--key-pass", "env:ANDROID_KEY_PASSWORD",
      "--v4-signing-enabled", "false", "--out", signed, input], passwords);
    verifyAndroidApk(signed, version);
    fs.copyFileSync(signed, output, fs.constants.COPYFILE_EXCL);
  } finally {
    fs.rmSync(temp, { recursive: true, force: true });
  }
}
