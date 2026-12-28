import { hash } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { androidGithub, jsonBytes, latestAndroid, readRelease, validateManifest, validateTag,
  verifyPublishedPointer } from "./android-release.mjs";
import { ossClient, ossConfig, sameBytes } from "./oss-release-tools.mjs";

const prefix = "releases/android";
const pointer = prefix + "/latest.json";

export function androidConfig(env = process.env) {
  for (const key of ["ALIYUN_OIDC_PROVIDER_ARN", "ALIYUN_ROLE_ARN"]) {
    if (!env[key]) throw new Error("Missing Environment variable: " + key);
  }
  // The upload endpoint may be accelerated. Read only the pointer from the regional public origin.
  const origin = `https://${env.OSS_BUCKET}.oss-${env.OSS_REGION}.aliyuncs.com`;
  return ossConfig({ ...env, OSS_PUBLIC_BASE_URL: origin });
}

async function publicGet(url) {
  // GitHub redirects release downloads to a temporary asset URL. Never send the API token.
  const redirect = url.startsWith("https://github.com/") ? "follow" : "error";
  try {
    const response = await fetch(url, { redirect, signal: AbortSignal.timeout(90000),
      headers: { "Cache-Control": "no-cache" } });
    if (response.status !== 200) throw new Error("HTTP " + response.status);
    return Buffer.from(await response.arrayBuffer());
  } catch (error) {
    throw new Error(`Anonymous GET failed for ${url}: ${error.message}`, { cause: error });
  }
}

function archive(oss, key, bytes, contentType) {
  const existing = oss.get(key);
  if (existing !== null) return sameBytes(existing, bytes, key);
  try {
    oss.put(key, bytes, { immutable: true, contentType,
      disposition: key.endsWith(".apk") ? "attachment; filename=" + path.basename(key) : undefined,
      cache: "public,max-age=31536000,immutable,no-transform" });
  } catch (error) {
    // A lost acknowledgement or competing create is safe only for identical bytes.
    if (!oss.get(key)?.equals(bytes)) throw error;
    return;
  }
  sameBytes(oss.get(key), bytes, key);
}

export async function mirrorAndroid({ gh, oss, config, tag, directory, get = publicGet }) {
  const release = gh.release(validateTag(tag));
  const m = readRelease(gh, release);
  if (m.tag !== tag) throw new Error("GitHub returned the wrong Android release for " + tag);
  gh.download(tag, directory);
  const apk = fs.readFileSync(path.join(directory, m.apkFile));
  if (apk.length !== m.size || hash("sha256", apk) !== m.sha256) throw new Error("Downloaded GitHub APK mismatch");
  const bytes = jsonBytes(m);
  sameBytes(fs.readFileSync(path.join(directory, "release-manifest.json")), bytes, "GitHub manifest");
  sameBytes(fs.readFileSync(path.join(directory, "SHA256SUMS.txt")), Buffer.from(`${m.sha256}  ${m.apkFile}\n`), "GitHub checksum");
  const key = `${prefix}/${tag}/`;
  archive(oss, key + m.apkFile, apk, "application/vnd.android.package-archive");
  archive(oss, key + "release-manifest.json", bytes, "application/json");
  await verifyPublic(get, m.apkUrl, apk);

  // All Android pointer writers hold the same job lock through readback.
  const latest = latestAndroid(gh);
  const githubAhead = latest.versionCode > m.versionCode;
  if (githubAhead) verifyPublishedPointer(gh, latest);
  else if (!jsonBytes(latest).equals(bytes)) throw new Error("GitHub latest changed during mirror");

  // A skip retains the OSS pointer, even when it is older than the requested archive.
  const previous = oss.get(pointer);
  let current = null;
  if (previous !== null) {
    const parsed = JSON.parse(previous);
    if (!parsed?.tag) throw new Error("Missing Android tag in " + pointer);
    current = validateManifest(parsed, parsed.tag, gh.repository);
  }
  const skip = githubAhead || current?.versionCode > m.versionCode;
  if (current) {
    if (current.versionCode === m.versionCode) {
      sameBytes(previous, bytes, pointer);
    } else if (current.versionCode === latest.versionCode) {
      sameBytes(previous, jsonBytes(latest), pointer);
    } else if (skip) {
      sameBytes(previous, jsonBytes(current), pointer);
      verifyPublishedPointer(gh, current);
    }
  }
  if (skip) return { manifest: m, updated: false };
  if (!previous?.equals(bytes)) oss.put(pointer, bytes, { cache: "no-cache,must-revalidate", contentType: "application/json" });
  sameBytes(oss.get(pointer), bytes, pointer);
  await verifyPublic(get, `${config.publicBase}/${pointer}`, bytes);
  return { manifest: m, updated: true };
}

async function verifyPublic(get, url, expected) {
  const actual = await get(url);
  if (actual.length !== expected.length) throw new Error("Public size mismatch: " + url);
  if (hash("sha256", actual) !== hash("sha256", expected)) throw new Error("Public SHA-256 mismatch: " + url);
}

if (import.meta.main) {
  const [mode, tag] = process.argv.slice(2);
  if (process.env.GITHUB_REF !== "refs/heads/main") throw new Error("Android publication requires main");
  const config = androidConfig();
  if (mode === "check" && tag) validateTag(tag);
  else if (mode === "mirror") {
    const scratch = fs.mkdtempSync(path.join(os.tmpdir(), "android-oss-"));
    try {
      const result = await mirrorAndroid({ gh: androidGithub(), oss: ossClient(config, scratch), config, tag, directory: scratch });
      const { apkUrl, sha256 } = result.manifest;
      fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY,
        `### ${tag}\n\n[Unsigned APK on GitHub](${apkUrl})\n\nSHA-256: \`${sha256}\`\n\nAndroid latest verified: ${result.updated}\n`);
    } finally {
      fs.rmSync(scratch, { recursive: true, force: true });
    }
  } else if (mode !== "check") throw new Error("Expected check or mirror");
}
