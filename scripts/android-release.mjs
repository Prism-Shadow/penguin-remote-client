import { spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { hash } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { command, githubClient } from "./oss-release-tools.mjs";
import { signAndroidApk, verifyAndroidApk } from "./android-signing.mjs";

const manifestFile = "release-manifest.json";
const latestBranch = "android-latest";
const latestFile = "latest.json";
const checksumFile = "SHA256SUMS.txt";
const version = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/;
const sha256 = bytes => hash("sha256", bytes);
export const jsonBytes = value => Buffer.from(JSON.stringify(value, null, 2) + "\n");

export function androidTag(versionName) {
  if (typeof versionName !== "string" || !version.test(versionName)) throw new Error("Invalid Android versionName");
  return "android-v" + versionName;
}

export function validateTag(tag) {
  if (typeof tag !== "string" || !tag.startsWith("android-v") || androidTag(tag.slice(9)) !== tag) {
    throw new Error("Expected android-v<versionName>");
  }
  return tag;
}

function validateVersion({ versionName, versionCode }) {
  androidTag(versionName);
  if (!Number.isInteger(versionCode) || versionCode < 1 || versionCode > 2100000000) {
    throw new Error("Invalid Android versionCode");
  }
}

export function buildVersion(metadata) {
  const [output] = metadata.elements;
  if (metadata.variantName !== "release" || metadata.elements.length !== 1 ||
      output.outputFile !== "app-release-unsigned.apk") throw new Error("Unexpected Android release output");
  validateVersion(output);
  return { versionName: output.versionName, versionCode: output.versionCode };
}

export const androidOrigin = "https://download.qying.site";
export const androidPrefix = "releases/android";
export const androidLatestUrl = `${androidOrigin}/${androidPrefix}/latest.json`;
const downloadUrl = (tag, file) => `${androidOrigin}/${androidPrefix}/${tag}/${file}`;

const apkName = versionName => `penguin-remote-android-${versionName}.apk`;
const legacyApk = "penguin-remote-android-0.1.0-unsigned.apk";

export function manifestFor(repository, { versionName, versionCode }, sourceCommit, apk) {
  validateVersion({ versionName, versionCode });
  const tag = androidTag(versionName);
  const apkFile = apkName(versionName);
  return { schemaVersion: 2, tag, versionName, versionCode, sourceCommit, apkFile,
    apkUrl: downloadUrl(tag, apkFile),
    githubApkUrl: `https://github.com/${repository}/releases/download/${tag}/${apkFile}`,
    size: apk.length, sha256: sha256(apk) };
}

export function validateManifest(m, tag, repository) {
  const base = `https://github.com/${repository}/releases/download`;
  validateVersion(m);
  // The first public release has immutable download links and checksums.
  const legacy = m.versionName === "0.1.0" && m.apkFile === legacyApk;
  const file = legacy ? legacyApk : apkName(m.versionName);
  const githubUrl = `${base}/${tag}/${file}`;
  // Old releases are immutable. New releases pin both origins and the entire object path.
  const validLinks = (m.schemaVersion === 1 && m.apkUrl === githubUrl && !Object.hasOwn(m, "githubApkUrl")) ||
    (m.schemaVersion === 2 && !legacy && m.apkUrl === downloadUrl(tag, file) && m.githubApkUrl === githubUrl);
  if (!validLinks || m.tag !== tag || androidTag(m.versionName) !== tag ||
      typeof m.sourceCommit !== "string" || !/^[a-f0-9]{40}$/.test(m.sourceCommit) ||
      m.apkFile !== file ||
      !Number.isSafeInteger(m.size) || m.size <= 0 ||
      typeof m.sha256 !== "string" || !/^[a-f0-9]{64}$/.test(m.sha256)) {
    throw new Error("Invalid Android manifest: " + tag);
  }
  return m;
}

function verifyAsset(release, name, bytes) {
  const asset = release.assets.find(item => item.name === name);
  if (!asset || asset.state !== "uploaded" || asset.size !== bytes.length ||
      asset.digest !== "sha256:" + sha256(bytes)) throw new Error("GitHub asset mismatch: " + name);
}

const sums = m => Buffer.from(`${m.sha256}  ${m.apkFile}\n`);

function releaseManifest(gh, release) {
  const tag = validateTag(release.tag_name);
  if (release.draft !== false || release.prerelease !== false || !release.published_at ||
      release.assets.length !== 3) throw new Error("Incomplete Android release: " + tag);
  const bytes = gh.asset(release, manifestFile);
  verifyAsset(release, manifestFile, bytes);
  const m = validateManifest(JSON.parse(bytes), tag, gh.repository);
  if (!bytes.equals(jsonBytes(m))) throw new Error("Noncanonical Android release manifest: " + tag);
  const apk = release.assets.find(item => item.name === m.apkFile);
  if (release.target_commitish !== m.sourceCommit ||
      apk?.state !== "uploaded" || apk.size !== m.size || apk.digest !== "sha256:" + m.sha256 ||
      apk.browser_download_url !== (m.githubApkUrl ?? m.apkUrl)) throw new Error("Android tag or APK mismatch: " + tag);
  verifyAsset(release, checksumFile, sums(m));
  return m;
}

export function readRelease(gh, release) {
  const manifest = releaseManifest(gh, release);
  if (gh.commit(manifest.tag) !== manifest.sourceCommit) throw new Error("Android tag mismatch: " + manifest.tag);
  return manifest;
}

// Consumer lookup uses a single Contents API request. Only publishers audit release history.
export function latestAndroid(gh, ref = latestBranch) {
  const bytes = gh.pointer(ref);
  const m = JSON.parse(bytes);
  validateManifest(m, m.tag, gh.repository);
  if (!bytes.equals(jsonBytes(m))) throw new Error("Noncanonical Android latest.json");
  return m;
}

const batchSize = 50;

async function auditHistory(gh, releases, tag) {
  let latest = null, match = null;
  const codes = new Set();
  const batch = [];
  function checkTags() {
    const commits = gh.commits(batch.map(m => m.tag));
    for (const m of batch) {
      if (commits.get(m.tag) !== m.sourceCommit) throw new Error("Android tag mismatch: " + m.tag);
    }
    batch.length = 0;
  }

  for await (const release of releases) {
    if (!release.tag_name?.startsWith("android-v")) continue;
    if (release.tag_name === tag) {
      if (match) throw new Error("Conflicting Android releases: " + tag);
      match = release;
    }
    if (release.draft || release.prerelease) continue;
    const manifest = releaseManifest(gh, release);
    if (codes.has(manifest.versionCode)) throw new Error("Duplicate Android versionCode");
    codes.add(manifest.versionCode);
    if (!latest || manifest.versionCode > latest.versionCode) latest = manifest;
    batch.push(manifest);
    if (batch.length === batchSize) checkTags();
  }
  if (batch.length) checkTags();
  return { latest, match };
}

export async function highestPublished(gh, releases = gh.list()) {
  return (await auditHistory(gh, releases)).latest;
}

// gh follows pagination links and outputs one compact JSON string per matching release.
const releaseFilter = `
  .[] | select((.tag_name // "") | startswith("android-v")) |
  {id, tag_name, target_commitish, draft, prerelease, published_at,
   assets: [.assets[] | {id, name, state, size, digest, browser_download_url}]} | @json`;

async function* releaseStream(repo, launch) {
  const child = launch("gh", ["api", repo + "/releases?per_page=100", "--paginate", "--jq", releaseFilter],
    { stdio: ["ignore", "pipe", "inherit"] });
  let failure;
  const done = new Promise(resolve => {
    child.on("error", error => { failure = error; });
    child.once("close", resolve);
  });
  const lines = createInterface({ input: child.stdout, crlfDelay: Infinity });
  try {
    for await (const line of lines) {
      if (line.trim()) yield JSON.parse(line);
    }
    const status = await done;
    if (failure) throw failure;
    if (status !== 0) throw new Error("GitHub release listing failed: " + status);
  } finally {
    lines.close();
    if (child.exitCode === null) child.kill();
  }
}

export function androidGithub(repository = process.env.GITHUB_REPOSITORY, run = command, launch = spawn) {
  const github = githubClient(repository, run);
  const api = (...args) => JSON.parse(run("gh", ["api", ...args]));
  const repo = "repos/" + repository;
  const write = (method, route, body) => JSON.parse(run("gh",
    ["api", "--method", method, repo + route, "--input", "-"], JSON.stringify(body)));
  function refCommit(ref) {
    try {
      const { object } = api(repo + "/git/ref/" + ref);
      if (object?.type !== "commit" || !/^[a-f0-9]{40}$/.test(object.sha)) throw new Error("Invalid commit ref: " + ref);
      return object.sha;
    }
    catch (error) {
      if (/HTTP 404/.test(error.message)) return null;
      throw error;
    }
  }
  const manifests = new Map();
  return {
    ...github, repository,
    pointer(ref) {
      const file = api(repo + "/contents/" + latestFile + "?ref=" + encodeURIComponent(ref));
      if (file.type !== "file" || file.path !== latestFile || file.encoding !== "base64" ||
          typeof file.content !== "string" || file.size > 16384) throw new Error("Invalid Android latest.json response");
      const bytes = Buffer.from(file.content, "base64");
      if (bytes.length !== file.size) throw new Error("Truncated Android latest.json");
      return bytes;
    },
    pointerHead: () => refCommit("heads/" + latestBranch),
    writePointer(parent, bytes, tag) {
      // Start with an orphan commit. Later commits preserve the tree and must fast-forward.
      const tree = { tree: [{ path: latestFile, mode: "100644", type: "blob", content: bytes.toString("utf8") }] };
      if (parent) {
        const base = api(repo + "/git/commits/" + parent);
        if (base.sha !== parent || !base.tree?.sha) throw new Error("Invalid Android pointer parent");
        tree.base_tree = base.tree.sha;
      }
      const { sha } = write("POST", "/git/trees", tree);
      const commit = write("POST", "/git/commits", { tree: sha, message: "Update Android latest to " + tag,
        parents: parent ? [parent] : [] });
      if (parent) write("PATCH", "/git/refs/heads/" + latestBranch, { sha: commit.sha, force: false });
      else write("POST", "/git/refs", { ref: "refs/heads/" + latestBranch, sha: commit.sha });
    },
    list: () => releaseStream(repo, launch),
    commits(tags) {
      const [owner, name] = repository.split("/");
      const fields = tags.map((tag, i) =>
        `t${i}: ref(qualifiedName: "refs/tags/${validateTag(tag)}") { target { __typename oid } }`);
      const query = `query($owner:String!, $name:String!) {
        repository(owner:$owner, name:$name) { ${fields.join("\n")} }
      }`;
      const result = api("graphql", "-f", "query=" + query, "-f", "owner=" + owner, "-f", "name=" + name);
      const refs = result.data?.repository;
      if (result.errors?.length || !refs) throw new Error("GitHub tag lookup failed");
      return new Map(tags.map((tag, i) => {
        const target = refs["t" + i]?.target;
        if (target?.__typename !== "Commit" || !/^[a-f0-9]{40}$/.test(target.oid)) {
          throw new Error("Missing or invalid Android commit tag: " + tag);
        }
        return [tag, target.oid];
      }));
    },
    asset(release, name) {
      const asset = release.assets.find(item => item.name === name);
      if (!Number.isSafeInteger(asset?.id) || asset.size > 1024 * 1024) throw new Error("Invalid asset: " + name);
      // Only cache verified manifest bytes within this client. Recheck mutable tag refs on every scan.
      const key = asset.id + ":" + asset.digest;
      if (!manifests.has(key)) {
        const bytes = Buffer.from(run("gh", ["api", "-H", "Accept: application/octet-stream", repo + "/releases/assets/" + asset.id]));
        verifyAsset(release, name, bytes);
        manifests.set(key, bytes);
      }
      return manifests.get(key);
    },
    releaseById(id) { return api(repo + "/releases/" + id); },
    deleteAsset(id) { run("gh", ["api", "--method", "DELETE", repo + "/releases/assets/" + id]); },
    commit: tag => refCommit("tags/" + tag),
    createTag(tag, sha) {
      api(repo + "/git/refs", "-f", "ref=refs/tags/" + tag, "-f", "sha=" + sha);
    },
    draft(tag, sha) {
      run("gh", ["release", "create", tag, "--repo", repository, "--target", sha, "--verify-tag",
        "--draft", "--latest=false", "--title", "Android " + tag.slice(9), "--notes", "Signed APK. Verify against SHA256SUMS.txt."]);
    },
    upload(tag, file) { run("gh", ["release", "upload", tag, file, "--repo", repository]); },
    publish(tag) { run("gh", ["release", "edit", tag, "--repo", repository, "--draft=false", "--latest=false"]); },
  };
}

function assertDesktopLatest(gh) {
  if (!gh.latest()?.tag_name?.startsWith("desktop-v")) throw new Error("Expected GitHub Latest to be a desktop release");
}

function emptyStarter(asset) {
  return asset.state === "starter" && asset.size === 0 && asset.digest == null &&
    Number.isSafeInteger(asset.id) && asset.id > 0;
}

function resumeDraft(gh, existing, files, tag, sourceCommit) {
  // A failed upload can leave a zero-byte asset. Recheck the draft by ID before removing it.
  let draft = existing;
  if (existing.assets.some(emptyStarter)) {
    if (!Number.isSafeInteger(existing.id) || existing.id <= 0) throw new Error("Missing Android draft ID");
    draft = gh.releaseById(existing.id);
    if (draft.id !== existing.id || draft.draft !== true || draft.prerelease !== false ||
        draft.tag_name !== tag || draft.target_commitish !== sourceCommit || gh.commit(tag) !== sourceCommit) {
      throw new Error("Android draft changed before retry: " + tag);
    }
  }
  const uploaded = new Set();
  const placeholders = [];
  const names = new Set();
  for (const asset of draft.assets) {
    if (!files.has(asset.name) || names.has(asset.name)) throw new Error("Unexpected asset: " + asset.name);
    names.add(asset.name);
    if (emptyStarter(asset)) {
      placeholders.push(asset.id);
    } else {
      verifyAsset(draft, asset.name, files.get(asset.name));
      uploaded.add(asset.name);
    }
  }
  // Validate all conflicts before any deletion. Never clobber uploaded assets.
  for (const id of placeholders) gh.deleteAsset(id);
  return uploaded;
}

function releaseVersion(directory) {
  return buildVersion(JSON.parse(fs.readFileSync(path.join(directory, "output-metadata.json"), "utf8")));
}

export async function publishAndroid(gh, directory, sourceCommit) {
  const file = path.join(directory, "app-release.apk");
  const version = releaseVersion(directory);
  verifyAndroidApk(file, version);
  const apk = fs.readFileSync(file);
  const m = manifestFor(gh.repository, version, sourceCommit, apk);
  const { tag } = m;
  validateManifest(m, tag, gh.repository);
  const files = new Map([[m.apkFile, apk], [manifestFile, jsonBytes(m)], [checksumFile, sums(m)]]);
  assertDesktopLatest(gh);
  const { latest, match: existing } = await auditHistory(gh, gh.list(), tag);
  const commit = gh.commit(tag);
  if ((commit && commit !== sourceCommit) ||
      (existing && (existing.target_commitish !== sourceCommit || existing.prerelease || !commit))) {
    throw new Error("Conflicting Android tag or release: " + tag);
  }
  if (existing && !existing.draft) {
    const published = readRelease(gh, existing);
    verifyAsset(existing, published.apkFile, apk);
    // Preserve the original v1 bytes on an identical retry, including the legacy APK filename.
    const expected = { ...m };
    if (published.schemaVersion === 1) {
      delete expected.githubApkUrl;
      Object.assign(expected, { schemaVersion: 1, apkFile: published.apkFile, apkUrl: published.apkUrl });
    }
    verifyAsset(existing, manifestFile, jsonBytes(expected));
    return published;
  }
  if (latest && m.versionCode <= latest.versionCode) throw new Error("Android versionCode must increase");
  const pointerHead = gh.pointerHead();
  if (pointerHead !== null && m.versionCode <= latestAndroid(gh, pointerHead).versionCode) {
    throw new Error("Android versionCode must increase beyond android-latest");
  }
  if (!commit) gh.createTag(tag, sourceCommit);
  if (gh.commit(tag) !== sourceCommit) throw new Error("Android tag commit mismatch");
  if (!existing) gh.draft(tag, sourceCommit);
  const uploaded = existing ? resumeDraft(gh, existing, files, tag, sourceCommit) : new Set();
  for (const [name, bytes] of files) {
    if (uploaded.has(name)) continue;
    const file = path.join(directory, name);
    fs.writeFileSync(file, bytes);
    await gh.upload(tag, file);
  }
  // Refresh after potentially slow uploads while holding the Android publication lock.
  const { latest: current, match: draft } = await auditHistory(gh, gh.list(), tag);
  if (!draft?.draft || draft.prerelease || draft.target_commitish !== sourceCommit ||
      draft.assets.length !== files.size || gh.commit(tag) !== sourceCommit) throw new Error("Invalid Android draft");
  for (const [name, bytes] of files) verifyAsset(draft, name, bytes);
  if (current && m.versionCode <= current.versionCode) throw new Error("Android versionCode must increase");
  gh.publish(tag);
  assertDesktopLatest(gh);
  const published = gh.release(tag);
  for (const [name, bytes] of files) verifyAsset(published, name, bytes);
  return readRelease(gh, published);
}

// A historical retry must distinguish a delayed listing from a withdrawn release.
export function verifyPublishedPointer(gh, manifest) {
  const tag = validateTag(manifest.tag);
  try {
    const release = gh.release(tag);
    if (release?.tag_name !== tag) throw new Error("Missing or unexpected Release");
    const published = readRelease(gh, release);
    if (!jsonBytes(published).equals(jsonBytes(manifest))) throw new Error("Conflicting release manifest");
  } catch (error) {
    throw new Error(`Cannot verify Android pointer ${tag}: ${error.message}`, { cause: error });
  }
}

// Called by the index job after an eligible OSS mirror, including mirror-only retries.
export async function syncAndroidLatest(gh, tag, readOssPointer) {
  const manifest = readRelease(gh, gh.release(validateTag(tag)));
  if (manifest.tag !== tag) throw new Error("Unexpected GitHub release for " + tag);
  const latest = await highestPublished(gh);
  if (!latest || latest.versionCode < manifest.versionCode ||
      (latest.versionCode === manifest.versionCode && !jsonBytes(latest).equals(jsonBytes(manifest)))) {
    throw new Error("Cannot confirm highest published Android release");
  }
  // A backfill can repair a missing pointer, but it must index the highest confirmed release.
  const bytes = jsonBytes(latest);

  const parent = gh.pointerHead();
  if (parent !== null) {
    const previous = latestAndroid(gh, parent);
    if (previous.versionCode > latest.versionCode) {
      verifyPublishedPointer(gh, previous);
      return manifest;
    }
    if (previous.versionCode === latest.versionCode) {
      if (!bytes.equals(jsonBytes(previous))) throw new Error("Conflicting GitHub Android versionCode");
      return manifest;
    }
  }
  // Only advertise a release after its anonymous OSS readback matches the verified Release.
  if (!bytes.equals(await readOssPointer(androidLatestUrl))) throw new Error("OSS latest does not match GitHub release");
  gh.writePointer(parent, bytes, latest.tag);
  if (!bytes.equals(jsonBytes(latestAndroid(gh)))) throw new Error("GitHub Android latest.json readback mismatch");
  return manifest;
}

if (import.meta.main) {
  const [mode, argument] = process.argv.slice(2);
  if (mode === "latest") {
    const latest = latestAndroid(androidGithub(argument || "Prism-Shadow/penguin-remote-client"));
    console.log(JSON.stringify(latest, null, 2));
  } else if (mode === "sign" && process.env.GITHUB_REF === "refs/heads/main") {
    signAndroidApk(argument, releaseVersion(argument));
  } else if (["publish", "reuse"].includes(mode) && process.env.GITHUB_REF === "refs/heads/main") {
    const gh = androidGithub();
    const manifest = mode === "reuse" ? readRelease(gh, gh.release(validateTag(argument)))
      : await publishAndroid(gh, argument, process.env.GITHUB_SHA);
    if (mode === "reuse" && manifest.tag !== argument) throw new Error("Unexpected Android release tag");
    fs.appendFileSync(process.env.GITHUB_OUTPUT, "tag=" + manifest.tag + "\n");
    console.log(manifest);
  } else throw new Error("Expected latest [owner/repo], sign <directory>, publish <directory> or reuse <tag> on main");
}
