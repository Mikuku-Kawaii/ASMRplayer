import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { assemble, channel } from "./assemble-update-channels.mjs";

function fixture(version, platforms) {
  const signature = Buffer.from(`untrusted comment: fixture\nx\ntrusted comment: timestamp:0\tversion:${version}\nx`).toString("base64");
  const entry = { signature, url: `https://github.com/Mikuku-Kawaii/ASMRplayer/releases/download/v${version}/file` };
  return { version, platforms: Object.fromEntries(platforms.map(key => [key, entry])) };
}
const win = ["windows-x86_64", "windows-x86_64-nsis", "windows-x86_64-msi"];
const android = ["android-universal"];

async function prepare(t, current, previous = {}) {
  const dir = await mkdtemp(path.join(os.tmpdir(), "asmr-channels-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  await writeFile(path.join(dir, "latest.json"), JSON.stringify(current));
  t.mock.method(globalThis, "fetch", async url => {
    const name = url.split("/").at(-1);
    assert.equal(url, `https://github.com/Mikuku-Kawaii/ASMRplayer/releases/latest/download/${name}`);
    return { ok: !!previous[name], status: 404, text: async () => JSON.stringify(previous[name]) };
  });
  await assemble(dir);
  const read = async name => JSON.parse(await readFile(path.join(dir, name), "utf8"));
  return { shared: await read("latest.json"), windows: await read("latest-windows.json"), android: await read("latest-android.json") };
}

test("a joint release updates all three manifests offline and preserves package metadata", async t => {
  const current = { ...fixture("26.12.26", [...win, ...android]), notes: "New features", pub_date: "2026-12-26T08:00:00Z" };
  current.platforms["android-universal"].versionCode = 261226;
  const result = await prepare(t, current);
  assert.deepEqual(result.shared, current);
  assert.deepEqual(result.windows, channel(current, "windows"));
  assert.deepEqual(result.android, channel(current, "android"));
});

for (const platform of ["windows", "android"]) {
  test(`a ${platform}-only release preserves the last joint release and the other channel`, async t => {
    const shared = fixture("26.12.26", [...win, ...android]);
    const windows = fixture(platform === "windows" ? "26.12.28" : "26.12.27", win);
    const mobile = fixture(platform === "android" ? "26.12.28" : "26.12.27", android);
    const result = await prepare(t, platform === "windows" ? windows : mobile, {
      "latest.json": shared,
      [platform === "windows" ? "latest-android.json" : "latest-windows.json"]: platform === "windows" ? mobile : windows,
    });
    assert.deepEqual(result, { shared, windows, android: mobile });
  });
}

test("when both channels reach the same version the shared manifest catches up", async t => {
  const result = await prepare(t, fixture("26.12.27", android), { "latest-windows.json": fixture("26.12.27", win) });
  assert.deepEqual(result.shared, fixture("26.12.27", [...win, ...android]));
});

test("a single-platform release fails if the previous shared manifest is incomplete", async t => {
  await assert.rejects(prepare(t, fixture("26.12.28", android), {
    "latest.json": fixture("26.12.26", win),
    "latest-windows.json": fixture("26.12.27", win),
  }), /Invalid android-universal/);
});

test("rejects a manifest which presents a different signed version", () => {
  const data = fixture("26.11.11", win);
  data.version = "26.11.12";
  for (const value of Object.values(data.platforms)) value.url = value.url.replace("v26.11.11", "v26.11.12");
  assert.throws(() => channel(data, "windows"), /Signed version mismatch/);
});
