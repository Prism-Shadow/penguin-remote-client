import { hash } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { androidGithub, androidLatestUrl, androidOrigin, androidPrefix, highestPublished, jsonBytes,
  latestAndroid, readRelease, syncAndroidLatest, validateManifest, validateTag, verifyPublishedPointer } from "./android-release.mjs";
import { ossClient, ossConfig, sameBytes } from "./oss-release-tools.mjs";
import { verifyAndroidApk } from "./android-signing.mjs";

// Only these immutable, pre-signing releases may be restored as historical archives.
const unsignedArchives = new Map([
  ["android-v0.1.0", "8d9858638390741171f74240d8aa3813ff72d8dfb623203f5b3de44681305cb2"],
  ["android-v0.1.1", "246ca49ffb48a7f8be1b2c14df055e4275db8882b2eb34c322d3fecbfb8beb8b"],
  ["android-v0.1.2", "efc03d06b0ba3130b423360486f4e003c1c48fa419f8e19fe1ab5a8c47eea4ed"],
]);

const pointer = androidPrefix + "/latest.json";

export function androidConfig(env = process.env) {
  for (const key of ["ALIYUN_OIDC_PROVIDER_ARN", "ALIYUN_ROLE_ARN"]) {
    if (!env[key]) throw new Error("Missing Environment variable: " + key);
  }
  return ossConfig({ ...env, OSS_PUBLIC_BASE_URL: androidOrigin });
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

export async function mirrorAndroid({ gh, oss, tag, directory, get = publicGet }) {
  const release = gh.release(validateTag(tag));
  const m = readRelease(gh, release);
  if (m.tag !== tag) throw new Error("GitHub returned the wrong Android release for " + tag);
  gh.download(tag, directory);
  const apk = fs.readFileSync(path.join(directory, m.apkFile));
  if (apk.length !== m.size || hash("sha256", apk) !== m.sha256) throw new Error("Downloaded GitHub APK mismatch");
  const historical = unsignedArchives.get(tag) === m.sha256;
  if (!historical) verifyAndroidApk(path.join(directory, m.apkFile), m);
  const bytes = jsonBytes(m);
  sameBytes(fs.readFileSync(path.join(directory, "release-manifest.json")), bytes, "GitHub manifest");
  sameBytes(fs.readFileSync(path.join(directory, "SHA256SUMS.txt")), Buffer.from(`${m.sha256}  ${m.apkFile}\n`), "GitHub checksum");
  const key = `${androidPrefix}/${tag}/`;
  archive(oss, key + m.apkFile, apk, "application/vnd.android.package-archive");
  archive(oss, key + "release-manifest.json", bytes, "application/json");
  await verifyPublic(get, m.apkUrl, apk);
  if (m.githubApkUrl) await verifyPublic(get, m.githubApkUrl, apk);

  // GitHub's branch can lag until this archive passes verification. Check history
  // as well as the branch so an older mirror cannot win during that interval.
  let latest = await highestPublished(gh);
  if (!latest || latest.versionCode < m.versionCode) throw new Error("Cannot confirm published Android version");
  const head = gh.pointerHead();
  const branch = head === null ? null : latestAndroid(gh, head);
  if (branch) {
    if (branch.versionCode > latest.versionCode) latest = branch;
    else if (branch.versionCode === latest.versionCode && !jsonBytes(branch).equals(jsonBytes(latest))) {
      throw new Error("Conflicting GitHub latest during mirror");
    }
  }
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
  // Unsigned archives must validate retained pointers even when no newer release exists.
  const skip = historical || githubAhead || current?.versionCode > m.versionCode;
  // A skipped mirror also skips the index job, so a lagging GitHub pointer survives.
  if (skip && branch && branch.versionCode < latest.versionCode) {
    verifyPublishedPointer(gh, branch);
  }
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
  await verifyPublic(get, androidLatestUrl, bytes);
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
  if (mode === "index") {
    await syncAndroidLatest(androidGithub(), validateTag(tag), publicGet);
  } else if (mode === "check") {
    androidConfig();
    if (tag) validateTag(tag);
  } else if (mode === "mirror") {
    const config = androidConfig();
    const scratch = fs.mkdtempSync(path.join(os.tmpdir(), "android-oss-"));
    try {
      const result = await mirrorAndroid({ gh: androidGithub(), oss: ossClient(config, scratch), tag, directory: scratch });
      const { apkUrl, githubApkUrl, sha256 } = result.manifest;
      fs.appendFileSync(process.env.GITHUB_OUTPUT, "updated=" + result.updated + "\n");
      const links = githubApkUrl ? `[APK on OSS](${apkUrl}) · [GitHub](${githubApkUrl})` : `[APK on GitHub](${apkUrl})`;
      fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY,
        `### ${tag}\n\n${links}\n\nSHA-256: \`${sha256}\`\n\nAndroid OSS latest verified: ${result.updated}\n`);
    } finally {
      fs.rmSync(scratch, { recursive: true, force: true });
    }
  } else throw new Error("Expected check, mirror or index");
}
