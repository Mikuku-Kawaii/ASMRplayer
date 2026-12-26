import { readFile, writeFile } from "node:fs/promises";
import path from "node:path";
import { pathToFileURL } from "node:url";

const repository = "https://github.com/Mikuku-Kawaii/ASMRplayer/releases";
const windowsKeys = ["windows-x86_64", "windows-x86_64-nsis", "windows-x86_64-msi"];

export function channel(manifest, platform) {
  if (!/^\d+\.\d+\.\d+$/.test(manifest.version)) throw new Error("Invalid channel version");
  const keys = platform === "windows" ? windowsKeys : ["android-universal"];
  const selected = {};
  for (const key of keys) {
    const entry = manifest.platforms?.[key];
    const prefix = `${repository}/download/v${manifest.version}/`;
    if (!entry || typeof entry.signature !== "string" || !entry.signature ||
        typeof entry.url !== "string" || !entry.url.startsWith(prefix)) throw new Error(`Invalid ${key} channel entry`);
    const lines = Buffer.from(entry.signature, "base64").toString("utf8").split(/\r?\n/);
    const comment = lines.find(line => line.startsWith("trusted comment: ")) ?? "";
    if (!comment.split("\t").includes(`version:${manifest.version}`)) throw new Error(`Signed version mismatch for ${key}`);
    selected[key] = entry;
  }
  return { ...manifest, platforms: selected };
}

async function remote(name) {
  const response = await fetch(`${repository}/latest/download/${name}`);
  if (!response.ok) throw new Error(`Cannot retrieve ${name}: ${response.status}`);
  return await response.text();
}

export async function assemble(output) {
  const current = JSON.parse(await readFile(path.join(output, "latest.json"), "utf8"));
  const hasWindows = windowsKeys.some(key => Object.hasOwn(current.platforms ?? {}, key));
  const hasAndroid = Object.hasOwn(current.platforms ?? {}, "android-universal");
  if (!hasWindows && !hasAndroid) throw new Error("Missing release platforms");
  const windows = channel(hasWindows ? current : JSON.parse(await remote("latest-windows.json")), "windows");
  const android = channel(hasAndroid ? current : JSON.parse(await remote("latest-android.json")), "android");

  // Older clients compare one version for the entire manifest. Never relabel an older package.
  let shared;
  if (windows.version === android.version) {
    shared = { ...current, platforms: { ...windows.platforms, ...android.platforms } };
  } else {
    shared = JSON.parse(await remote("latest.json"));
    channel(shared, "windows");
    channel(shared, "android");
  }
  await writeFile(path.join(output, "latest-windows.json"), JSON.stringify(windows, null, 2) + "\n");
  await writeFile(path.join(output, "latest-android.json"), JSON.stringify(android, null, 2) + "\n");
  await writeFile(path.join(output, "latest.json"), JSON.stringify(shared, null, 2) + "\n");
  console.log(`Prepared shared ${shared.version}, Windows ${windows.version}, Android ${android.version}`);
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  if (!process.argv[2]) throw new Error("Usage: node scripts/assemble-update-channels.mjs <release-directory>");
  await assemble(process.argv[2]);
}
