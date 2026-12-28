"use strict";

const { spawn } = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");

const signedBasenames = new Set([
  "Penguin Remote.exe",
  "penguin-remote.exe",
  "elevate.exe",
  "penguin-remote-win-x64.exe",
]);

async function evsign(configuration) {
  const file = path.resolve(configuration.path);
  const basename = path.basename(file);
  if ((configuration.hash || "").toLowerCase() !== "sha256") return;
  if (!signedBasenames.has(basename) && !basename.endsWith(".__uninstaller.exe")) return;

  const key = process.env.EVSIGN_KEY;
  if (!key?.trim()) {
    if (process.env.EVSIGN_REQUIRE === "true" || process.env.REQUIRE_WINDOWS_SIGNING === "true") {
      throw new Error("EVSIGN_KEY is required for Windows release signing.");
    }
    console.log(`[evsign] skip ${basename} because EVSIGN_KEY is not configured.`);
    return;
  }
  const client = process.env.EVSIGN_CLIENT;
  if (!client || !path.isAbsolute(client) || !fs.existsSync(client)) {
    throw new Error("EVSign client was not found.");
  }

  const env = { ...process.env };
  delete env.EVSIGN_KEY;
  const run = (command, args, stage) => new Promise((resolve, reject) => {
    const child = spawn(command, args, {
      env,
      // The CLI receives the key on its command line and may echo its arguments.
      stdio: command === client ? "ignore" : ["ignore", "inherit", "inherit"],
      windowsHide: true,
    });
    child.on("error", () => reject(new Error(`${stage} could not start for ${basename}.`)));
    child.on("exit", code => code === 0 ? resolve() :
      reject(new Error(`${stage} failed for ${basename} with exit code ${code}.`)));
  });
  // Recheck the actual executable before each use, including local signing.
  await run("pwsh.exe", ["-NoProfile", "-NonInteractive", "-File",
    path.join(__dirname, "../scripts/prepare-windows-signing.ps1"), "-VerifyClient", client],
    "EVSign client verification");
  console.log(`[evsign] signing ${basename}`);
  await run(client, [file, "-key", key, "-sha256"], "EVSign signing");
  // Includes the temporary NSIS uninstaller before electron-builder embeds it.
  await run("pwsh.exe", ["-NoProfile", "-NonInteractive", "-File",
    path.join(__dirname, "../scripts/verify-windows-signing.ps1"), "-SignedFile", file],
    "Windows signature verification");
}

module.exports = evsign;
module.exports.default = evsign;
