import { spawn } from "node:child_process";
import { afterEach, describe, expect, it, vi } from "vitest";
import { hash } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import yaml from "yaml";
import { androidGithub, buildVersion, highestPublished, latestAndroid, publishAndroid, syncAndroidLatest } from "../../scripts/android-release.mjs";
import { androidConfig, mirrorAndroid } from "../../scripts/android-oss.mjs";
import { verifyAndroidApk } from "../../scripts/android-signing.mjs";

// Release fixtures contain synthetic APK bytes. Exercise the signer separately.
vi.mock("../../scripts/android-signing.mjs", () => ({ verifyAndroidApk: vi.fn() }));

// Exercise the real archive allowlist without checking the original APK into Git.
vi.mock("node:crypto", async importOriginal => {
  const crypto = await importOriginal();
  return { ...crypto, hash(algorithm, bytes, ...options) {
    if (algorithm === "sha256" && Buffer.isBuffer(bytes) && bytes.equals(Buffer.from("unsigned-0.1.1"))) {
      return "246ca49ffb48a7f8be1b2c14df055e4275db8882b2eb34c322d3fecbfb8beb8b";
    }
    return crypto.hash(algorithm, bytes, ...options);
  } };
});

const repository = "owner/client";
const source = "a".repeat(40);
const desktop = { tag_name: "desktop-v0.1.13" };
const pointer = "releases/android/latest.json";
const env = { OSS_BUCKET: "client", OSS_REGION: "cn-beijing", OSS_ENDPOINT: "oss-cn-beijing.aliyuncs.com",
  ALIYUN_ROLE_ARN: "role", ALIYUN_OIDC_PROVIDER_ARN: "provider" };
const config = androidConfig(env);
const directories = [];
function temp() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "android-test-"));
  directories.push(dir);
  return dir;
}
afterEach(() => {
  vi.unstubAllGlobals();
  for (const dir of directories.splice(0)) fs.rmSync(dir, { recursive: true, force: true });
});

function fixture() {
  const history = [];
  const releases = [desktop], tags = new Map(), objects = new Map([["latest.json", Buffer.from("desktop")]]);
  const gh = {
    commits: names => new Map(names.map(tag => [tag, gh.commit(tag)])),
    repository, list: () => releases, latest: () => desktop, commit: tag => tags.get(tag),
    pointerHead: () => history.at(-1)?.id ?? null,
    pointer(ref) {
      const commit = ref === "android-latest" ? history.at(-1) : history.find(item => item.id === ref);
      if (!commit) throw new Error("HTTP 404: no pointer");
      return commit.bytes;
    },
    writePointer: vi.fn((parent, bytes) => {
      if (parent !== gh.pointerHead()) throw new Error("Not a fast-forward");
      history.push({ id: String(history.length + 1).padStart(40, "0"), bytes });
    }),
    createTag: (tag, sha) => tags.set(tag, sha),
    release: tag => releases.find(r => r.tag_name === tag),
    draft(tag, sha) {
      releases.unshift({ tag_name: tag, target_commitish: sha, draft: true, prerelease: false, assets: [], files: new Map() });
    },
    upload(tag, file) {
      const release = gh.release(tag);
      const name = path.basename(file), bytes = fs.readFileSync(file);
      expect(release.files.has(name)).toBe(false);
      release.files.set(name, bytes);
      release.assets.push({ name, size: bytes.length, state: "uploaded", digest: "sha256:" + hash("sha256", bytes),
        browser_download_url: `https://github.com/${repository}/releases/download/${tag}/${name}` });
    },
    publish: vi.fn(tag => Object.assign(gh.release(tag), { draft: false, published_at: "2026-01-01T00:00:00Z" })),
    asset: (release, name) => release.files.get(name),
    download(tag, dir) {
      for (const [name, bytes] of gh.release(tag).files) fs.writeFileSync(path.join(dir, name), bytes);
    },
  };
  function stage(versionCode = 1, versionName = "0.1.0", commit = source, content = "apk") {
    const dir = temp();
    fs.writeFileSync(path.join(dir, "app-release.apk"), content);
    fs.writeFileSync(path.join(dir, "app-release-unsigned.apk"), "unsigned input");
    fs.writeFileSync(path.join(dir, "output-metadata.json"), JSON.stringify({
      variantName: "release", elements: [{ versionName, versionCode, outputFile: "app-release-unsigned.apk" }],
    }));
    return publishAndroid(gh, dir, commit);
  }
  // Simulate an already verified OSS manifest for isolated GitHub tests.
  async function publish(...args) {
    const m = await stage(...args);
    return syncAndroidLatest(gh, m.tag, () => gh.release(m.tag).files.get("release-manifest.json"));
  }
  const oss = {
    get: key => objects.get(key) ?? null,
    put: vi.fn((key, bytes, options) => {
      if (options.immutable && objects.has(key)) throw new Error("Already exists");
      objects.set(key, bytes);
    }),
  };
  const get = vi.fn(async url => {
    if (url === config.publicBase + "/" + pointer) return objects.get(pointer);
    if (url.startsWith(config.publicBase + "/")) return objects.get(url.slice(config.publicBase.length + 1));
    const asset = releases.flatMap(r => r.assets ?? []).find(item => item.browser_download_url === url);
    if (!asset?.name.endsWith(".apk")) throw new Error("Unexpected anonymous request: " + url);
    return gh.release(url.split("/").at(-2)).files.get(asset.name);
  });
  const mirror = (tag, read = get) => mirrorAndroid({ gh, oss, tag, directory: temp(), get: read });
  return { gh, tags, stage, publish, objects, oss, get, mirror };
}

function repair(gh, tag) {
  return syncAndroidLatest(gh, tag, async () => gh.release((await highestPublished(gh)).tag).files.get("release-manifest.json"));
}

describe("Android workflow boundaries", () => {
  it("only writes on explicit main dispatch and isolates desktop automation", () => {
    const workflow = name => yaml.parse(fs.readFileSync(new URL("../../.github/workflows/" + name + ".yml", import.meta.url), "utf8"));
    const android = workflow("android-build");
    expect(Object.keys(android.on)).toEqual(["workflow_dispatch"]);
    expect(android.on.workflow_dispatch.inputs.publish_android_release.default).toBe(false);
    const { build, sign, publish, index, "upload-oss": mirror } = android.jobs;
    expect(build.permissions).toEqual({ contents: "read" });
    expect(build.steps.some(step => step.run?.includes(":app:assembleRelease :app:bundleRelease"))).toBe(true);
    expect(build.steps.some(step => step.run?.includes("unzip -tq"))).toBe(true);
    expect(sign.needs).toBe("build");
    expect(sign.if).toBe("inputs.publish_android_release && github.ref == 'refs/heads/main' && inputs.mirror_android_tag == ''");
    expect(sign.permissions).toEqual({ contents: "read" });
    expect(sign.environment).toBe("android-signing");
    const secretSteps = Object.values(android.jobs).flatMap(job => job.steps)
      .filter(step => JSON.stringify(step).includes("secrets.ANDROID_"));
    expect(secretSteps).toHaveLength(1);
    expect(sign.steps).toContain(secretSteps[0]);
    expect(secretSteps[0].run).toContain("android-release.mjs sign");
    expect(Object.keys(secretSteps[0].env).sort()).toEqual([
      "ANDROID_KEYSTORE_BASE64", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD", "ANDROID_STORE_PASSWORD",
    ]);
    expect(sign.steps.find(s => s.env?.APK_SHA256).env.APK_SHA256).toContain("needs.build.outputs.apk_sha256");
    expect(sign.steps.at(-1).with.path.trim().split("\n")).toEqual([
      "${{ runner.temp }}/android-apk/app-release.apk", "${{ runner.temp }}/android-apk/output-metadata.json",
    ]);
    expect(publish.needs).toBe("sign");
    expect(publish.if).toContain("needs.sign.result == 'success'");
    expect(publish.steps.find(s => s.uses?.includes("download-artifact")).with["artifact-ids"])
      .toContain("needs.sign.outputs.apk_artifact_id");
    expect(publish.steps.find(s => s.env?.APK_SHA256).env.APK_SHA256).toContain("needs.sign.outputs.apk_sha256");
    expect(publish.permissions).toEqual({ contents: "write" });
    expect(mirror.permissions).toEqual({ contents: "read", "id-token": "write" });
    for (const job of [publish, mirror, index]) {
      expect(job.if).toContain("inputs.publish_android_release && github.ref == 'refs/heads/main'");
      expect(job.concurrency["cancel-in-progress"]).toBe(false);
      expect(job.environment).toBe("oss-production");
      expect(job.env?.OSS_PUBLIC_BASE_URL).toBeUndefined();
    }
    expect(publish.steps.findIndex(step => step.run === "node scripts/android-oss.mjs check")).toBeGreaterThan(0);
    expect(publish.steps.at(-1).run).toContain("android-release.mjs publish");
    expect(publish.steps.at(-1).run).toContain('android-release.mjs reuse "$MIRROR_TAG"');
    expect(index.permissions).toEqual({ contents: "write" });
    expect(index.needs).toEqual(["publish", "upload-oss"]);
    expect(index.if).toContain("needs.upload-oss.result == 'success'");
    expect(index.if).toContain("needs.upload-oss.outputs.updated == 'true'");
    expect(mirror.outputs.updated).toContain("steps.mirror.outputs.updated");
    expect(index.steps.at(-1).run).toContain('android-oss.mjs index "$RELEASE_TAG"');
    expect(publish.if).toContain("inputs.mirror_android_tag != ''");
    expect(publish.steps.filter(s => s.uses?.includes("download-artifact") || s.env?.APK_SHA256)
      .map(step => step.if)).toEqual(["inputs.mirror_android_tag == ''", "inputs.mirror_android_tag == ''"]);
    expect(mirror.if).toContain("needs.publish.result == 'success'");
    expect(mirror.env.RELEASE_TAG).toContain("needs.publish.outputs.tag");
    const reject = android.jobs["reject-invalid-mirror"];
    expect(reject.if).toBe("inputs.mirror_android_tag != '' && (!inputs.publish_android_release || github.ref != 'refs/heads/main')");
    expect(reject.steps[0].run).toContain("::error::");
    expect(reject.steps[0].run).toContain("exit 1");
    expect(android.permissions).toEqual({});
    expect(workflow("desktop-build").on.push.tags).toEqual(["desktop-v*"]);
    expect(workflow("desktop-build").on.release).toBeUndefined();
  });

  it("pins the Android HTTPS origin independently of desktop and accelerated upload endpoints", () => {
    const accelerated = androidConfig({ ...env, OSS_ENDPOINT: "oss-accelerate.aliyuncs.com" });
    expect(accelerated.publicBase).toBe("https://download.qying.site");
    for (const key of Object.keys(env)) expect(() => androidConfig({ ...env, [key]: "" })).toThrow(key);
  });

  it("rejects unsafe or ambiguous Gradle output", () => {
    const output = { versionCode: 1, versionName: "0.1.0", outputFile: "app-release-unsigned.apk" };
    for (const elements of [[output, output], [{ ...output, versionCode: 0 }], [{ ...output, versionName: "../oops" }],
      [{ ...output, outputFile: "another.apk" }]]) {
      expect(() => buildVersion({ variantName: "release", elements })).toThrow();
    }
  });

  it("stops before creating any tag or OSS object if release signature verification fails", async () => {
    const { stage, tags, mirror, oss } = fixture();
    verifyAndroidApk.mockImplementationOnce(() => { throw new Error("wrong signer"); });
    await expect(stage(4, "0.1.3")).rejects.toThrow("wrong signer");
    expect(tags.size).toBe(0);
    const m = await stage(4, "0.1.3");
    verifyAndroidApk.mockImplementationOnce(() => { throw new Error("wrong signer"); });
    await expect(mirror(m.tag)).rejects.toThrow("wrong signer");
    expect(oss.put).not.toHaveBeenCalled();
  });

  it("publishes the signed bytes even if the unsigned input is still present", async () => {
    const { gh, stage } = fixture();
    const signed = Buffer.from("verified signed APK");
    const manifest = await stage(4, "0.1.3", source, signed);
    expect(gh.release(manifest.tag).files.get(manifest.apkFile)).toEqual(signed);
    expect(manifest.sha256).toBe(hash("sha256", signed));
    expect(manifest.size).toBe(signed.length);
  });
});

describe("Android GitHub Releases", () => {
  it("preserves the original 0.1.0 assets on retry and uses the shorter name for new releases", async () => {
    const { gh, publish, mirror, objects } = fixture();
    // Reconstruct the original three uploaded assets before the first pointer write.
    gh.writePointer.mockImplementationOnce(() => { throw new Error("offline"); });
    await expect(publish()).rejects.toThrow("offline");
    const tag = "android-v0.1.0";
    const release = gh.release(tag);
    const legacy = "penguin-remote-android-0.1.0-unsigned.apk";
    const dir = temp();
    for (const [name, bytes] of release.files) {
      const output = name.endsWith(".apk") ? legacy : name;
      if (name === "release-manifest.json") {
        const m = JSON.parse(bytes);
        m.schemaVersion = 1;
        m.apkUrl = m.githubApkUrl;
        delete m.githubApkUrl;
        fs.writeFileSync(path.join(dir, output), (JSON.stringify(m, null, 2) + "\n").replaceAll(m.apkFile, legacy));
        continue;
      }
      fs.writeFileSync(path.join(dir, output), name.endsWith(".apk") ? bytes :
        bytes.toString().replaceAll("penguin-remote-android-0.1.0.apk", legacy));
    }
    release.assets = [];
    release.files.clear();
    for (const file of fs.readdirSync(dir)) gh.upload(tag, path.join(dir, file));
    expect((await publish()).apkFile).toBe(legacy);
    expect(latestAndroid(gh).apkFile).toBe(legacy);
    await mirror(tag);
    expect(objects.get("releases/android/" + tag + "/" + legacy)).toEqual(Buffer.from("apk"));

    const next = await publish(2, "0.1.1");
    const name = "penguin-remote-android-0.1.1.apk";
    expect(next.apkFile).toBe(name);
    expect(next.apkUrl).toBe(`https://download.qying.site/releases/android/${next.tag}/${name}`);
    expect(next.githubApkUrl).toBe(`https://github.com/${repository}/releases/download/${next.tag}/${name}`);
    expect(gh.release(next.tag).files.get("SHA256SUMS.txt").toString()).toBe(next.sha256 + "  " + name + "\n");
    await mirror(next.tag);
    expect(objects.get("releases/android/" + next.tag + "/" + name)).toEqual(Buffer.from("apk"));
    expect(JSON.parse(objects.get(pointer))).toEqual(next);
    expect(gh.publish).toHaveBeenCalledTimes(2);
    expect(gh.release(tag).files.has(legacy)).toBe(true);
  });

  it("paginates mixed releases and chooses numeric versionCode independently of time, name and Latest", async () => {
    const { gh, publish } = fixture();
    const first = await publish(9, "1.0.0");
    const latest = await publish(10, "0.2.0");
    const rows = [gh.release(first.tag), { tag_name: "android-v99", draft: true },
      { tag_name: "android-v98", prerelease: true }, gh.release(latest.tag)];
    const launch = vi.fn(() => spawn(process.execPath, ["-e", "process.stdout.write(process.argv[1])",
      rows.map(r => JSON.stringify(r)).join("\r\n")]));
    const run = vi.fn();
    const client = androidGithub(repository, run, launch);
    expect(await highestPublished({ ...gh, list: client.list, asset: r => gh.asset(gh.release(r.tag_name), "release-manifest.json") })).toEqual(latest);
    expect(launch.mock.calls[0][1]).toEqual(["api", "repos/owner/client/releases?per_page=100",
      "--paginate", "--jq", expect.stringContaining("@json")]);
    client.draft(latest.tag, source);
    client.publish(latest.tag);
    for (const [, args] of run.mock.calls) expect(args).toContain("--latest=false");
    expect(run.mock.calls.at(-1)[1]).toContain("--draft=false");
  });

  it("streams one page larger than 16 MiB through a real child pipe and propagates incomplete scans", async () => {
    const { gh, publish } = fixture();
    const m = await publish();
    const row = JSON.stringify({ tag_name: "android-v0.0.1", prerelease: true,
      assets: Array(180).fill({ browser_download_url: "x".repeat(1024) }) });
    expect(Buffer.byteLength(row) * 99).toBeGreaterThan(16 * 1024 * 1024);
    const launch = () => spawn(process.execPath, ["-e", `
      const row = JSON.stringify({ tag_name: "android-v0.0.1", prerelease: true,
        assets: Array(180).fill({ browser_download_url: "x".repeat(1024) }) });
      process.stdout.write((row + "\\n").repeat(99));
      process.stdout.write(process.argv[1]);
    `, JSON.stringify(gh.release(m.tag))]);
    const { list } = androidGithub(repository, undefined, launch);
    const client = { ...gh, list, asset: r => gh.asset(gh.release(r.tag_name), "release-manifest.json") };
    expect(await highestPublished(client)).toEqual(m);
    const failed = () => spawn(process.execPath, ["-e", "console.log(process.argv[1]); process.exitCode=1",
      JSON.stringify(gh.release(m.tag))]);
    await expect(highestPublished({ ...client, list: androidGithub(repository, undefined, failed).list }))
      .rejects.toThrow(/listing failed/);
  });

  it("batches 101 lightweight tag checks into 50, 50 and 1 without caching mutable refs", async () => {
    const { gh, publish } = fixture();
    const first = await publish();
    const release = gh.release(first.tag);
    const versions = Array.from({ length: 101 }, (_, index) => {
      const name = "0.1." + index;
      const tag = "android-v" + name;
      const m = { ...first, tag, versionName: name, versionCode: index + 1,
        apkFile: first.apkFile.replace(first.versionName, name), apkUrl: first.apkUrl.replaceAll(first.versionName, name),
        githubApkUrl: first.githubApkUrl.replaceAll(first.versionName, name) };
      const bytes = Buffer.from(JSON.stringify(m, null, 2) + "\n");
      const sums = Buffer.from(m.sha256 + "  " + m.apkFile + "\n");
      return { ...release, tag_name: tag, bytes, assets: release.assets.map(a => {
        if (a.name === first.apkFile) return { ...a, name: m.apkFile, browser_download_url: m.githubApkUrl };
        const data = a.name === "release-manifest.json" ? bytes : sums;
        return { ...a, size: data.length, digest: "sha256:" + hash("sha256", data) };
      }) };
    });
    const sizes = [];
    const run = vi.fn((_, args) => {
      expect(args[1]).toBe("graphql");
      const query = args.find(arg => arg.startsWith("query="));
      const refs = [...query.matchAll(/(t\d+): ref\(qualifiedName: "refs\/tags\/(android-v[\d.]+)"\)/g)];
      sizes.push(refs.length);
      return JSON.stringify({ data: { repository: Object.fromEntries(refs.map(([, alias, tag], i) => {
        expect(tag).toBe(versions[(sizes.length - 1) * 50 + i].tag_name);
        return [alias, { target: { __typename: "Commit", oid: source } }];
      })) } });
    });
    const client = { ...gh, commits: androidGithub(repository, run).commits,
      asset: r => r.bytes ?? release.files.get("release-manifest.json") };
    expect((await highestPublished(client, versions)).versionCode).toBe(101);
    expect(sizes).toEqual([50, 50, 1]);
    for (const response of [{ errors: [{}] }, { data: { repository: { t0: null } } },
      { data: { repository: { t0: { target: { __typename: "Tag", oid: source } } } } },
      { data: { repository: { t0: { target: { __typename: "Commit", oid: "b".repeat(40) } } } } }]) {
      run.mockReturnValue(JSON.stringify(response));
      await expect(highestPublished(client, [release])).rejects.toThrow(/tag/);
    }
  });

  it("reuses verified bytes only for an unchanged asset ID and digest, and rechecks moved tags", async () => {
    const { gh, publish, tags } = fixture();
    const m = await publish();
    const release = gh.release(m.tag);
    const asset = release.assets.find(a => a.name === "release-manifest.json");
    asset.id = 123;
    const run = vi.fn(() => release.files.get(asset.name).toString("utf8"));
    const client = { ...gh, asset: androidGithub(repository, run).asset };
    expect(await highestPublished(client)).toEqual(m);
    expect(await highestPublished(client)).toEqual(m);
    tags.set(m.tag, "b".repeat(40));
    await expect(highestPublished(client)).rejects.toThrow(/mismatch/);
    expect(run).toHaveBeenCalledTimes(1);
    tags.set(m.tag, source);
    asset.id++;
    expect(await highestPublished(client)).toEqual(m);
    asset.digest = "sha256:" + "0".repeat(64);
    await expect(highestPublished(client)).rejects.toThrow(/mismatch/);
    expect(run).toHaveBeenCalledTimes(3);
  });

  it("resumes an incomplete draft and rejects conflicting bytes, tags, sources and stale codes", async () => {
    const { gh, publish, tags } = fixture();
    const upload = gh.upload;
    gh.upload = vi.fn(upload).mockImplementationOnce(upload).mockImplementationOnce(() => { throw new Error("offline"); });
    await expect(publish()).rejects.toThrow("offline");
    expect(await highestPublished(gh)).toBeNull();
    await expect(publish(1, "0.1.0", source, "other")).rejects.toThrow(/mismatch/);
    const m = await publish();
    expect(tags.get(m.tag)).toBe(source);
    expect(await publish()).toEqual(m);
    await expect(publish(1, "0.1.1")).rejects.toThrow(/increase/);
    await expect(publish(1, "0.1.0", "b".repeat(40))).rejects.toThrow(/Conflicting/);
    await expect(publish(1, "0.1.0", source, "other")).rejects.toThrow(/mismatch/);
    tags.set("android-v0.1.2", "c".repeat(40));
    await expect(publish(2, "0.1.2")).rejects.toThrow(/Conflicting/);
    expect(gh.publish).toHaveBeenCalledTimes(1);
  });

  async function interruptedUpload() {
    const { gh, publish } = fixture();
    const upload = gh.upload;
    gh.upload = vi.fn(upload).mockImplementationOnce(upload).mockImplementationOnce((tag, file) => {
      const draft = gh.release(tag);
      draft.id = 42;
      draft.assets.push({ id: 123, name: path.basename(file), state: "starter", size: 0, digest: null });
      throw new Error("HTTP 502");
    });
    await expect(publish()).rejects.toThrow("HTTP 502");
    const draft = gh.release("android-v0.1.0");
    const run = vi.fn((_, args) => {
      if (args.at(-1) === "repos/owner/client/releases/42") return JSON.stringify(draft);
      expect(args).toEqual(["api", "--method", "DELETE", "repos/owner/client/releases/assets/123"]);
      draft.assets = draft.assets.filter(asset => asset.id !== 123);
    });
    const client = androidGithub(repository, run);
    gh.releaseById = client.releaseById;
    gh.deleteAsset = vi.fn(client.deleteAsset);
    return { gh, publish, draft };
  }

  it("removes only a verified empty starter by ID and resumes without replacing the APK", async () => {
    const { gh, publish, draft } = await interruptedUpload();
    const original = draft.assets[0];
    await expect(publish(1, "0.1.0", source, "different")).rejects.toThrow(/mismatch/);
    await expect(publish(1, "0.1.0", "b".repeat(40))).rejects.toThrow(/Conflicting/);
    expect(gh.deleteAsset).not.toHaveBeenCalled();
    const m = await publish();
    expect(gh.deleteAsset.mock.calls).toEqual([[123]]);
    expect(draft.assets[0]).toBe(original);
    expect(gh.upload.mock.calls.filter(([, file]) => file.endsWith(".apk"))).toHaveLength(1);
    expect(await publish()).toEqual(m);
    expect(gh.publish).toHaveBeenCalledTimes(1);
  });

  it.each([{ size: 1 }, { state: "uploaded" }, { id: null }, { digest: "sha256:bad" }])(
    "refuses to delete an ambiguous placeholder %o", async change => {
      const { gh, publish, draft } = await interruptedUpload();
      Object.assign(draft.assets[1], change);
      await expect(publish()).rejects.toThrow(/mismatch/);
      expect(gh.deleteAsset).not.toHaveBeenCalled();
    });

  it("leaves assets alone if a draft is published between listing and cleanup", async () => {
    const { gh, publish, draft } = await interruptedUpload();
    gh.releaseById = () => ({ ...draft, draft: false });
    await expect(publish()).rejects.toThrow(/draft changed/);
    expect(gh.deleteAsset).not.toHaveBeenCalled();
  });

  it("blocks stale drafts when another official release appears during upload", async () => {
    const { gh, publish } = fixture();
    const upload = gh.upload;
    let interrupted = false;
    gh.upload = async (tag, file) => {
      upload(tag, file);
      if (!interrupted) {
        interrupted = true;
        await publish(2, "0.1.1");
      }
    };
    await expect(publish()).rejects.toThrow(/increase/);
    expect(gh.release("android-v0.1.0").draft).toBe(true);
    expect(gh.publish).toHaveBeenCalledTimes(1);
    expect((await highestPublished(gh)).versionCode).toBe(2);
  });

  it("stops before writes on an unexpected repository Latest and rejects duplicate published codes", async () => {
    const { gh, publish, tags } = fixture();
    gh.latest = () => ({ tag_name: "android-v0.1.0" });
    await expect(publish()).rejects.toThrow(/desktop/);
    expect(tags.size).toBe(0);
    gh.latest = () => desktop;
    const m = await publish();
    await expect(highestPublished(gh, [gh.release(m.tag), gh.release(m.tag)])).rejects.toThrow(/Duplicate/);
    gh.release(m.tag).assets[0].browser_download_url = "https://example.org/other.apk";
    await expect(highestPublished(gh)).rejects.toThrow(/mismatch/);
  });

  it("fails closed on corrupt official data and moved tags", async () => {
    const { gh, publish, tags } = fixture();
    const m = await publish();
    const release = gh.release(m.tag);
    tags.set(m.tag, "b".repeat(40));
    await expect(highestPublished(gh)).rejects.toThrow(/mismatch/);
    tags.set(m.tag, source);
    release.assets[0].digest = null;
    await expect(highestPublished(gh)).rejects.toThrow(/mismatch/);
    await expect(publish(2, "0.1.1")).rejects.toThrow(/mismatch/);
  });
});

describe("Android latest on GitHub", () => {
  it("reads one file by branch name without consulting Releases, tags or OSS", async () => {
    const { publish, gh } = fixture();
    const m = await publish();
    const bytes = gh.pointer("android-latest");
    const run = vi.fn(() => JSON.stringify({ type: "file", path: "latest.json", encoding: "base64",
      content: bytes.toString("base64"), size: bytes.length }));
    const client = androidGithub(repository, run);
    expect(latestAndroid(client)).toEqual(m);
    expect(run.mock.calls).toEqual([["gh", ["api", "repos/owner/client/contents/latest.json?ref=android-latest"]]]);
    run.mockImplementation(() => { throw new Error("HTTP 404"); });
    expect(() => latestAndroid(client)).toThrow("HTTP 404");
    expect(run).toHaveBeenCalledTimes(2);
  });

  it("creates a root commit and advances only android-latest using a non-force update", async () => {
    const { publish, gh } = fixture();
    const m = await publish();
    const bytes = gh.pointer("android-latest");
    const parent = "1".repeat(40), tree = "2".repeat(40), commit = "3".repeat(40);
    const run = vi.fn((_, args) => {
      if (args[1] === "repos/owner/client/git/ref/heads/android-latest") throw new Error("HTTP 404");
      if (args[1] === "repos/owner/client/git/commits/" + parent) return JSON.stringify({ sha: parent, tree: { sha: "old" } });
      return JSON.stringify({ sha: args[3].endsWith("/trees") ? tree : commit });
    });
    const client = androidGithub(repository, run);
    expect(client.pointerHead()).toBeNull();
    client.writePointer(null, bytes, m.tag);
    client.writePointer(parent, bytes, m.tag);
    const writes = run.mock.calls.filter(([, , input]) => input).map(([, args, input]) =>
      [args[2], args[3].replace("repos/owner/client", ""), JSON.parse(input)]);
    const blob = { path: "latest.json", type: "blob", mode: "100644", content: bytes.toString() };
    expect(writes).toEqual([
      ["POST", "/git/trees", { tree: [blob] }],
      ["POST", "/git/commits", { tree, message: expect.stringContaining(m.tag), parents: [] }],
      ["POST", "/git/refs", { ref: "refs/heads/android-latest", sha: commit }],
      ["POST", "/git/trees", { base_tree: "old", tree: [blob] }],
      ["POST", "/git/commits", { tree, message: expect.stringContaining(m.tag), parents: [parent] }],
      ["PATCH", "/git/refs/heads/android-latest", { sha: commit, force: false }],
    ]);
    run.mockImplementation(() => { throw new Error("HTTP 403"); });
    expect(() => client.pointerHead()).toThrow("403");
  });

  it("recovers a published Release after a failed branch creation without a rebuild or duplicate commit", async () => {
    const { gh, stage, objects, mirror, get } = fixture();
    gh.writePointer.mockImplementationOnce(() => { throw new Error("HTTP 403"); });
    const m = await stage();
    expect(gh.pointerHead()).toBeNull();
    await mirror(m.tag);
    await expect(syncAndroidLatest(gh, m.tag, get)).rejects.toThrow("403");
    expect(gh.pointerHead()).toBeNull();
    await mirror(m.tag);
    expect(await syncAndroidLatest(gh, m.tag, get)).toEqual(m);
    const head = gh.pointerHead();
    expect(await syncAndroidLatest(gh, m.tag, get)).toEqual(m);
    await mirror(m.tag);
    expect(gh.pointerHead()).toBe(head);
    expect(gh.publish).toHaveBeenCalledTimes(1);
    expect(gh.pointer("android-latest")).toEqual(objects.get(pointer));
  });

  it("repairs a missing pointer to the highest release during a historical backfill", async () => {
    const { gh, publish, mirror, objects } = fixture();
    const fail = () => { throw new Error("HTTP 403"); };
    gh.writePointer.mockImplementationOnce(fail).mockImplementationOnce(fail);
    await expect(publish()).rejects.toThrow("403");
    await expect(publish(2, "0.1.1")).rejects.toThrow("403");
    const first = await repair(gh, "android-v0.1.0");
    expect(first.versionCode).toBe(1);
    expect(latestAndroid(gh).versionCode).toBe(2);
    expect((await mirror(first.tag)).updated).toBe(false);
    expect(objects.has(pointer)).toBe(false);
    await mirror(latestAndroid(gh).tag);
    expect(objects.get(pointer)).toEqual(gh.pointer("android-latest"));
  });

  it("confirms a higher pointer directly by tag when the release list lags", async () => {
    const { gh, publish } = fixture();
    const old = await publish();
    const current = await publish(2, "0.1.1");
    gh.list = () => [gh.release(old.tag)];
    gh.release = vi.fn(gh.release);
    expect(await repair(gh, old.tag)).toEqual(old);
    expect(gh.release).toHaveBeenCalledWith(current.tag);
    expect(latestAndroid(gh)).toEqual(current);
    expect(gh.writePointer).toHaveBeenCalledTimes(2);
  });

  it.each(["deleted", "draft", "prerelease", "moved tag", "changed APK", "conflicting pointer", "API error"])(
    "fails a historical retry when the higher version is invalid (%s)", async problem => {
      const { gh, publish, mirror, objects, tags } = fixture();
      const old = await publish();
      const middle = await publish(2, "0.1.1");
      const current = await publish(3, "0.1.2");
      await mirror(current.tag);
      const head = gh.pointerHead();
      const snapshot = objects.get(pointer);
      const release = gh.release(current.tag);
      const all = gh.list();
      gh.list = () => all.filter(r => r !== release);
      if (problem === "deleted") all.splice(all.indexOf(release), 1);
      if (problem === "draft") release.draft = true;
      if (problem === "prerelease") release.prerelease = true;
      if (problem === "moved tag") tags.set(current.tag, "b".repeat(40));
      if (problem === "changed APK") release.assets.find(a => a.name === current.apkFile).digest = null;
      if (problem === "conflicting pointer") {
        const read = gh.pointer;
        gh.pointer = ref => Buffer.from(read(ref).toString().replace(source, "b".repeat(40)));
      }
      if (problem === "API error") {
        const lookup = gh.release;
        gh.release = tag => {
          if (tag === current.tag) throw new Error("HTTP 403");
          return lookup(tag);
        };
      }
      await expect(repair(gh, middle.tag)).rejects.toThrow(/Cannot verify Android pointer android-v0.1.2/);
      await expect(mirror(old.tag)).rejects.toThrow(/Cannot verify Android pointer android-v0.1.2/);
      expect(gh.pointerHead()).toBe(head);
      expect(objects.get(pointer)).toEqual(snapshot);
      expect(gh.writePointer).toHaveBeenCalledTimes(3);
    });

  it("prevents rollback, rejects equal-code conflicts and fails closed on damaged pointers", async () => {
    const { gh, publish } = fixture();
    const first = await publish();
    const second = await publish(2, "0.1.1");
    const head = gh.pointerHead();
    await repair(gh, first.tag);
    gh.list = () => [gh.release(first.tag)];
    await repair(gh, first.tag);
    await expect(publish(2, "0.1.2")).rejects.toThrow(/increase beyond android-latest/);
    expect(gh.pointerHead()).toBe(head);
    expect(latestAndroid(gh)).toEqual(second);
    const list = gh.release(second.tag);
    gh.list = () => [list];
    const bytes = gh.pointer(head);
    gh.pointer = () => Buffer.from(bytes.toString().replace(source, "b".repeat(40)));
    await expect(repair(gh, second.tag)).rejects.toThrow(/Conflicting/);
    gh.pointer = () => Buffer.from("{}");
    await expect(repair(gh, second.tag)).rejects.toThrow();
    expect(gh.writePointer).toHaveBeenCalledTimes(2);
  });

  it("rejects a concurrent ref advance and recovers a lost acknowledgement on retry", async () => {
    const { gh, publish } = fixture();
    const first = await publish();
    const write = gh.writePointer.getMockImplementation();
    gh.writePointer.mockImplementationOnce((parent, bytes) => {
      write(parent, bytes);
      write(parent, bytes);
    });
    await expect(publish(2, "0.1.1")).rejects.toThrow(/fast-forward/);
    const second = latestAndroid(gh);
    const head = gh.pointerHead();
    await repair(gh, first.tag);
    await repair(gh, second.tag);
    expect(gh.pointerHead()).toBe(head);
    expect(gh.publish).toHaveBeenCalledTimes(2);
  });

  it("requires a matching branch readback before continuing to OSS", async () => {
    const { gh, publish } = fixture();
    const read = gh.pointer;
    gh.pointer = ref => Buffer.from(read(ref).toString().replace(source, "b".repeat(40)));
    await expect(publish()).rejects.toThrow(/readback/);
    gh.pointer = read;
    const m = await repair(gh, "android-v0.1.0");
    expect(latestAndroid(gh)).toEqual(m);
    expect(gh.writePointer).toHaveBeenCalledTimes(1);
  });
});

describe("Android OSS mirror", () => {
  it.each(["missing", "valid", "bad GitHub", "bad OSS"])(
    "restores an allowlisted unsigned archive without bypassing pointer checks (%s)", async state => {
      const { gh, stage, publish, mirror, objects, oss } = fixture();
      if (state === "valid" || state === "bad GitHub") {
        const old = await publish();
        objects.set(pointer, gh.release(old.tag).files.get("release-manifest.json"));
        if (state === "bad GitHub") {
          gh.pointer = () => Buffer.from(objects.get(pointer).toString().replace(source, "b".repeat(40)));
        }
      }
      const m = await stage(2, "0.1.1", source, "unsigned-0.1.1");
      if (state === "bad OSS") {
        await publish(3, "0.1.2");
        objects.set(pointer, Buffer.from("{}"));
      }
      const before = objects.get(pointer);
      gh.writePointer.mockClear();
      verifyAndroidApk.mockClear();
      if (state === "bad GitHub") {
        await expect(mirror(m.tag)).rejects.toThrow(/Conflicting release manifest/);
      } else if (state === "bad OSS") {
        await expect(mirror(m.tag)).rejects.toThrow(/Missing Android tag/);
      } else {
        expect((await mirror(m.tag)).updated).toBe(false);
      }
      expect(verifyAndroidApk).not.toHaveBeenCalled();
      expect(objects.get(`releases/android/${m.tag}/${m.apkFile}`)).toEqual(Buffer.from("unsigned-0.1.1"));
      expect(oss.put.mock.calls.some(([key]) => key === pointer)).toBe(false);
      expect(objects.get(pointer)).toEqual(before);
      expect(gh.writePointer).not.toHaveBeenCalled();
    });

  it("gates both latest files on public verification and supports tag-only repair", async () => {
    const { gh, publish, stage, mirror, objects, get, oss } = fixture();
    const first = await publish();
    await mirror(first.tag);
    const before = objects.get(pointer);
    const m = await stage(3, "0.1.2");
    const key = `releases/android/${m.tag}/${m.apkFile}`;
    expect(objects.has(key)).toBe(false);
    expect(latestAndroid(gh)).toEqual(first);
    await expect(syncAndroidLatest(gh, m.tag, get)).rejects.toThrow(/OSS latest/);
    for (const badUrl of [m.apkUrl, m.githubApkUrl]) {
      await expect(mirror(m.tag, url => url === badUrl ? Buffer.from("bad") : get(url))).rejects.toThrow(/mismatch/);
      expect(objects.get(pointer)).toEqual(before);
      expect(latestAndroid(gh)).toEqual(first);
    }
    oss.put.mockClear();
    expect((await mirror(m.tag)).updated).toBe(true);
    expect(oss.put.mock.calls.map(([key]) => key)).toEqual([pointer]);
    expect(latestAndroid(gh)).toEqual(first);
    await expect(syncAndroidLatest(gh, m.tag, async () => before)).rejects.toThrow(/OSS latest/);
    expect(latestAndroid(gh)).toEqual(first);
    await syncAndroidLatest(gh, m.tag, get);
    expect(latestAndroid(gh)).toEqual(m);
    expect(gh.pointer("android-latest")).toEqual(objects.get(pointer));
    expect(gh.publish).toHaveBeenCalledTimes(2);
  });

  it("prevents an old retry from advertising a higher Release that has no verified OSS archive", async () => {
    const { gh, stage, mirror, get, objects } = fixture();
    const older = await stage();
    const newer = await stage(2, "0.1.1");
    expect((await mirror(older.tag)).updated).toBe(false);
    expect(objects.has(pointer)).toBe(false);
    expect(gh.pointerHead()).toBeNull();
    await mirror(newer.tag);
    await syncAndroidLatest(gh, newer.tag, get);
    expect(latestAndroid(gh)).toEqual(newer);
  });

  it("checks the GitHub fallback URL against the repository even when the OSS URL is correct", async () => {
    const { gh, publish } = fixture();
    const m = await publish();
    for (const url of [m.apkUrl, m.githubApkUrl.replace(repository, "other/client"), m.githubApkUrl + "?x"]) {
      const bytes = Buffer.from(JSON.stringify({ ...m, githubApkUrl: url }, null, 2) + "\n");
      expect(() => latestAndroid({ ...gh, pointer: () => bytes })).toThrow(/Invalid Android manifest/);
    }
  });

  it("publishes matching custom download links and isolates desktop Latest", async () => {
    const { gh, publish, mirror, oss, objects, get } = fixture();
    const m = await publish();
    const result = await mirror(m.tag);
    const latest = JSON.parse(objects.get(pointer));
    const release = gh.release(m.tag);
    const key = `releases/android/${m.tag}/`;
    expect(latest).toEqual(latestAndroid(gh));
    expect(objects.get(pointer)).toEqual(gh.pointer("android-latest"));
    expect(latest).toEqual(m);
    expect(result.manifest).toEqual(latest);
    expect(latest.githubApkUrl).toBe(release.assets.find(a => a.name === m.apkFile).browser_download_url);
    expect(latest.apkUrl).toBe(`https://download.qying.site/releases/android/${m.tag}/${m.apkFile}`);
    expect(objects.get(pointer)).toEqual(release.files.get("release-manifest.json"));
    expect(objects.get(key + "release-manifest.json")).toEqual(objects.get(pointer));
    expect(objects.get(key + m.apkFile)).toEqual(release.files.get(m.apkFile));
    expect(get.mock.calls).toEqual([[m.apkUrl], [m.githubApkUrl], [config.publicBase + "/" + pointer]]);
    expect(gh.latest()).toEqual(desktop);
    expect(objects.get("latest.json").toString()).toBe("desktop");
    expect(oss.put.mock.calls.slice(0, 2).every(([key,, options]) => key.startsWith("releases/android/") && options.immutable)).toBe(true);
    expect(oss.put.mock.calls.at(-1)[2].cache).toContain("no-cache");
    await mirror(m.tag);
    expect(oss.put).toHaveBeenCalledTimes(3);
    expect(gh.publish).toHaveBeenCalledTimes(1);
  });

  it("rejects links outside the exact repository, release tag and expected APK before mirroring", async () => {
    const { publish, gh, mirror, get, oss } = fixture();
    const m = await publish();
    const release = gh.release(m.tag);
    const manifest = release.assets.find(a => a.name === "release-manifest.json");
    for (const url of [
      m.apkUrl.replace("download.qying.site", "example.net"),
      m.apkUrl.replace("https:", "http:"),
      m.apkUrl.replace(m.tag, "android-v0.2.0"),
      m.apkUrl.replace(m.apkFile, "other.apk"),
      m.apkUrl + "?other=1",
      m.githubApkUrl,
    ]) {
      const bytes = Buffer.from(JSON.stringify({ ...m, apkUrl: url }, null, 2) + "\n");
      release.files.set(manifest.name, bytes);
      manifest.size = bytes.length;
      manifest.digest = "sha256:" + hash("sha256", bytes);
      await expect(highestPublished(gh)).rejects.toThrow(/Invalid Android manifest/);
      expect(() => latestAndroid({ ...gh, pointer: () => bytes })).toThrow(/Invalid Android manifest/);
      await expect(mirror(m.tag)).rejects.toThrow(/Invalid Android manifest/);
    }
    expect(get).not.toHaveBeenCalled();
    expect(oss.put).not.toHaveBeenCalled();
  });

  it("repairs a failed public download from the original release and rejects archive conflicts", async () => {
    const { publish, mirror, objects, get, oss } = fixture();
    const m = await publish();
    await expect(mirror(m.tag, async () => Buffer.from("bad"))).rejects.toThrow(/mismatch/);
    expect(objects.has(pointer)).toBe(false);
    await expect(mirror(m.tag, async () => { throw new Error("HTTP 403"); })).rejects.toThrow("HTTP 403");
    expect(objects.has(pointer)).toBe(false);
    await mirror(m.tag);
    expect(oss.put).toHaveBeenCalledTimes(3);
    const key = `releases/android/${m.tag}/${m.apkFile}`;
    objects.set(key, Buffer.from("bad"));
    await expect(mirror(m.tag, get)).rejects.toThrow(/mismatch/);
    expect(oss.put).toHaveBeenCalledTimes(3);
  });

  it("follows anonymous GitHub redirects and requests only the pointer from public OSS", async () => {
    const { gh, publish, oss, objects } = fixture();
    const m = await publish();
    const fetch = vi.fn(async (url, options) => {
      expect(options.headers).toEqual({ "Cache-Control": "no-cache" });
      if (url === m.apkUrl || url === m.githubApkUrl) {
        expect(options.redirect).toBe(url === m.githubApkUrl ? "follow" : "error");
        return new Response(gh.release(m.tag).files.get(m.apkFile));
      }
      expect(url).toBe(config.publicBase + "/" + pointer);
      expect(options.redirect).toBe("error");
      return new Response(objects.get(pointer));
    });
    vi.stubGlobal("fetch", fetch);
    await mirrorAndroid({ gh, oss, tag: m.tag, directory: temp() });
    expect(fetch).toHaveBeenCalledTimes(3);
    expect(JSON.parse(objects.get(pointer))).toEqual(latestAndroid(gh));
  });

  it.each(["missing", "short", "corrupt", "denied"])("keeps the prior pointer on %s OSS APK readback", async failure => {
    const { publish, mirror, oss, objects, get } = fixture();
    await mirror((await publish()).tag);
    const snapshot = objects.get(pointer);
    const m = await publish(2, "0.1.1");
    const key = `releases/android/${m.tag}/${m.apkFile}`;
    const read = oss.get;
    oss.get = name => {
      if (name !== key || !objects.has(key)) return read(name);
      if (failure === "denied") throw new Error("AccessDenied");
      if (failure === "missing") return null;
      return Buffer.from(failure === "short" ? "ap" : "bad");
    };
    await expect(mirror(m.tag)).rejects.toThrow(/AccessDenied|mismatch/);
    expect(objects.get(pointer)).toEqual(snapshot);
    expect(get).toHaveBeenCalledTimes(3);
    oss.get = read;
    await mirror(m.tag);
    expect(JSON.parse(objects.get(pointer))).toEqual(m);
  });

  it("blocks a broken or corrupt anonymous APK even when authenticated GitHub retrieval succeeds", async () => {
    const { gh, publish, mirror, objects, get } = fixture();
    await mirror((await publish()).tag);
    const previous = objects.get(pointer);
    const m = await publish(2, "0.1.1");
    for (const bytes of [Buffer.from("bad"), Buffer.from("ap")]) {
      await expect(mirror(m.tag, url => url === m.apkUrl ? bytes : get(url))).rejects.toThrow(/mismatch/);
      expect(objects.get(pointer)).toEqual(previous);
    }
    vi.stubGlobal("fetch", vi.fn(async () => new Response(null, { status: 404 })));
    const oss = { get: key => objects.get(key) ?? null, put: vi.fn() };
    await expect(mirrorAndroid({ gh, oss, tag: m.tag, directory: temp() })).rejects.toThrow("HTTP 404");
    expect(oss.put).not.toHaveBeenCalled();
    expect(objects.get(pointer)).toEqual(previous);
    await mirror(m.tag);
    expect(gh.publish).toHaveBeenCalledTimes(2);
    expect(JSON.parse(objects.get(pointer))).toEqual(m);
  });

  it("rechecks GitHub after slow downloads and prevents a late historical retry from rolling back OSS", async () => {
    const { publish, mirror, get, objects, gh } = fixture();
    const older = await publish();
    let newer;
    await mirror(older.tag, async url => {
      newer ??= await publish(2, "0.1.1");
      return get(url);
    });
    expect(objects.has(pointer)).toBe(false);
    await expect(publish(1, "0.1.2")).rejects.toThrow(/increase/);
    await mirror(newer.tag);
    const snapshot = objects.get(pointer);
    expect((await mirror(older.tag)).updated).toBe(false);
    gh.list = () => [gh.release(older.tag)];
    expect((await mirror(older.tag)).updated).toBe(false);
    expect(objects.get(pointer)).toEqual(snapshot);
  });

  it("checks the retained GitHub pointer when a newer Release has not reached either index", async () => {
    const { gh, publish, stage, mirror, objects, oss } = fixture();
    const first = await publish();
    const middle = await publish(2, "0.1.1");
    await mirror(middle.tag);
    await stage(3, "0.1.2");
    const snapshot = objects.get(pointer);
    oss.put.mockClear();
    gh.writePointer.mockClear();
    expect((await mirror(first.tag)).updated).toBe(false);

    const conflict = Buffer.from(snapshot.toString().replace(source, "b".repeat(40)));
    gh.pointer = () => conflict;
    await expect(mirror(first.tag)).rejects.toThrow(/Cannot verify Android pointer android-v0\.1\.1: Conflicting release manifest/);
    expect(objects.get(pointer)).toEqual(snapshot);
    expect(oss.put.mock.calls.some(([key]) => key === pointer)).toBe(false);
    expect(gh.writePointer).not.toHaveBeenCalled();
  });

  it.each(["valid", "deleted", "draft", "moved tag"])(
    "checks a lagging OSS pointer even when both versions exceed the retry target (%s)", async state => {
      const { gh, publish, mirror, objects, oss, tags } = fixture();
      const old = await publish();
      const middle = await publish(2, "0.1.1");
      await mirror(middle.tag);
      const newest = await publish(3, "0.1.2");
      const snapshot = objects.get(pointer);
      const release = gh.release(middle.tag);
      if (state === "deleted") gh.list().splice(gh.list().indexOf(release), 1);
      if (state === "draft") release.draft = true;
      if (state === "moved tag") tags.set(middle.tag, "b".repeat(40));
      const lookup = gh.release;
      gh.release = vi.fn(lookup);
      oss.put.mockClear();
      if (state === "valid") {
        expect((await mirror(old.tag)).updated).toBe(false);
      } else {
        await expect(mirror(old.tag)).rejects.toThrow(new RegExp(middle.tag));
      }
      if (state !== "moved tag") {
        expect(gh.release).toHaveBeenCalledWith(newest.tag);
        expect(gh.release).toHaveBeenCalledWith(middle.tag);
      }
      expect(oss.put.mock.calls.some(([key]) => key === pointer)).toBe(false);
      expect(objects.get(pointer)).toEqual(snapshot);
      expect(latestAndroid(gh)).toEqual(newest);
    });

  it.each(["valid", "deleted", "conflict", "compact JSON", "extra newline", "lookup failure"])(
    "checks retained OSS version 1 when retrying version 2 under GitHub version 3 (%s)", async state => {
      const { gh, publish, mirror, objects, oss } = fixture();
      const first = await publish();
      await mirror(first.tag);
      const middle = await publish(2, "0.1.1");
      const newest = await publish(3, "0.1.2");
      if (state === "deleted") gh.list().splice(gh.list().indexOf(gh.release(first.tag)), 1);
      if (state === "conflict") objects.set(pointer, Buffer.from(objects.get(pointer).toString().replace(source, "b".repeat(40))));
      if (state === "compact JSON") objects.set(pointer, Buffer.from(JSON.stringify(first)));
      if (state === "extra newline") objects.set(pointer, Buffer.concat([objects.get(pointer), Buffer.from("\n")]));
      const read = gh.release;
      gh.release = vi.fn(tag => {
        if (state === "lookup failure" && tag === first.tag) throw new Error("HTTP 403");
        return read(tag);
      });
      const before = objects.get(pointer);
      oss.put.mockClear();
      await repair(gh, middle.tag);
      if (state === "valid") {
        expect((await mirror(middle.tag)).updated).toBe(false);
        expect(gh.release).toHaveBeenCalledWith(first.tag);
      } else {
        await expect(mirror(middle.tag)).rejects.toThrow(/Android pointer|mismatch/);
      }
      expect(objects.get(pointer)).toEqual(before);
      expect(oss.put.mock.calls.some(([key]) => key === pointer)).toBe(false);
      expect(latestAndroid(gh)).toEqual(newest);
      expect(gh.writePointer).toHaveBeenCalledTimes(3);
    });

  it.each(["older", "newer"])("rejects altered JSON formatting when OSS is %s than GitHub", async order => {
    const { gh, publish, mirror, objects, oss } = fixture();
    const old = await publish();
    const head = gh.pointerHead();
    const middle = await publish(2, "0.1.1");
    await mirror(middle.tag);
    if (order === "older") await publish(3, "0.1.2");
    else {
      const read = gh.pointer;
      gh.pointer = () => read(head);
    }
    const compact = Buffer.from(JSON.stringify(middle));
    objects.set(pointer, compact);
    oss.put.mockClear();
    await expect(mirror(old.tag)).rejects.toThrow(/mismatch/);
    expect(objects.get(pointer)).toEqual(compact);
    expect(oss.put.mock.calls.some(([key]) => key === pointer)).toBe(false);
  });

  it("blocks a damaged retained pointer but allows the latest release to replace a withdrawn older one", async () => {
    const { gh, publish, mirror, objects, oss } = fixture();
    const old = await publish();
    await mirror(old.tag);
    const snapshot = objects.get(pointer);
    const middle = await publish(2, "0.1.1");
    const newest = await publish(3, "0.1.2");
    oss.put.mockClear();
    for (const invalid of ["null", "{}", "{"]) {
      objects.set(pointer, Buffer.from(invalid));
      await expect(mirror(middle.tag)).rejects.toThrow();
      expect(objects.get(pointer).toString()).toBe(invalid);
    }
    expect(oss.put.mock.calls.some(([key]) => key === pointer)).toBe(false);
    objects.set(pointer, snapshot);
    gh.release(old.tag).draft = true;
    expect((await mirror(newest.tag)).updated).toBe(true);
    expect(objects.get(pointer)).toEqual(gh.pointer("android-latest"));
  });

  it("compares equal newer pointers byte for byte before skipping a historical retry", async () => {
    const { gh, publish, mirror, objects, oss } = fixture();
    const old = await publish();
    const newest = await publish(2, "0.1.1");
    await mirror(newest.tag);
    const snapshot = objects.get(pointer);
    const lookup = gh.release;
    gh.release = vi.fn(lookup);
    expect((await mirror(old.tag)).updated).toBe(false);
    expect(gh.release.mock.calls.filter(([tag]) => tag === newest.tag)).toHaveLength(1);
    oss.put.mockClear();
    for (const conflict of [Buffer.from(snapshot.toString().replace(source, "b".repeat(40))),
      Buffer.from(JSON.stringify(newest))]) {
      objects.set(pointer, conflict);
      await expect(mirror(old.tag)).rejects.toThrow(/mismatch/);
      expect(objects.get(pointer)).toEqual(conflict);
    }
    expect(oss.put).not.toHaveBeenCalled();
    expect(latestAndroid(gh)).toEqual(newest);
  });

  it("also verifies a higher version found only on OSS before reporting a successful skip", async () => {
    const { gh, publish, mirror, objects } = fixture();
    const old = await publish();
    const parent = gh.pointerHead();
    const current = await publish(2, "0.1.1");
    await mirror(current.tag);
    const snapshot = objects.get(pointer);
    const read = gh.pointer;
    gh.pointer = () => read(parent);
    expect((await mirror(old.tag)).updated).toBe(false);
    gh.release(current.tag).draft = true;
    await expect(mirror(old.tag)).rejects.toThrow(/Cannot verify Android pointer/);
    expect(objects.get(pointer)).toEqual(snapshot);
  });

  it("blocks same-code pointer conflicts and corrupted archived manifests", async () => {
    const { publish, mirror, objects, oss } = fixture();
    const m = await publish();
    const key = `releases/android/${m.tag}/release-manifest.json`;
    const read = oss.get;
    oss.get = name => name === key && objects.has(key) ? Buffer.from("{}") : read(name);
    await expect(mirror(m.tag)).rejects.toThrow(/mismatch/);
    expect(objects.has(pointer)).toBe(false);
    oss.get = read;
    await mirror(m.tag);
    const conflict = Buffer.from(objects.get(pointer).toString().replace(source, "b".repeat(40)));
    objects.set(pointer, conflict);
    await expect(mirror(m.tag)).rejects.toThrow(/mismatch/);
    expect(oss.put).toHaveBeenCalledTimes(3);
    expect(objects.get(pointer)).toEqual(conflict);
  });

  it("detects corrupt GitHub downloads before writing and stale public latest after writing", async () => {
    const { gh, publish, mirror, objects, get } = fixture();
    const m = await publish();
    const download = gh.download;
    gh.download = (tag, directory) => {
      download(tag, directory);
      fs.writeFileSync(path.join(directory, m.apkFile), "bad");
    };
    await expect(mirror(m.tag)).rejects.toThrow(/APK mismatch/);
    expect(objects.size).toBe(1);
    gh.download = download;
    await expect(mirror(m.tag, url => url.endsWith("/latest.json") ? Buffer.from("stale") : get(url))).rejects.toThrow(/mismatch/);
    await mirror(m.tag);
    objects.set(pointer, Buffer.from("broken"));
    await expect(mirror(m.tag)).rejects.toThrow();
  });
});
