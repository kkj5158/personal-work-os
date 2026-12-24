import test from "node:test";
import assert from "node:assert/strict";
import {
  addLocal,
  dietItems,
  groupPhotos,
  pickKey,
  resolvePicks,
  toggleGroup,
  type LibraryItem,
} from "./photoLibrary";
import { dailyWeek, fromDailyFile, openDailyDrive } from "./dailyDrive";
import { generateKeyPairSync } from "node:crypto";
const diet: LibraryItem = {
  source: "diet",
  id: "d",
  date: "2026-12-22",
  time: "00:03:00",
};
const daily: LibraryItem = { ...diet, source: "daily", time: "02:00:00" };
const local = new File(["bytes"], "one.jpg", { type: "image/jpeg" });
test("Selection order and identity span tabs, including identical IDs across different sources", () => {
  const items = toggleGroup([diet], [diet, daily], 2);
  assert.deepEqual(items, [diet, daily]);
  assert.deepEqual(toggleGroup(items, [daily], 2), [diet]);
  assert.deepEqual(toggleGroup(items, [daily, diet], 2), []);
  assert.deepEqual(toggleGroup([], [diet, diet], 1), [diet]);
  assert.deepEqual(groupPhotos([diet, daily, diet], "")[0][1], [daily, diet]);
  assert.deepEqual(groupPhotos([diet, daily], "2026-12-21"), []);
});
test("Mixed selection, native cancel, PC deduplication and atomic limit rejection", () => {
  const picks = addLocal([daily], [local, local], 2, 100);
  assert.deepEqual(addLocal(picks, [], 2, 100), picks);
  assert.equal(picks.length, 2);
  assert.throws(() => toggleGroup(picks, [daily, diet], 2), /2장/);
  assert.throws(() => addLocal([diet, daily], [local], 2, 100), /2장/);
  assert.throws(() => addLocal([], [local], 2, 1), /이하/);
  assert.equal(pickKey(picks[0]), "daily:d");
});
test("Diet projection uses shutter offset and excludes all deleted or unavailable media", () => {
  const row = {
    capturedAt: "2026-12-21T15:03:00.000Z",
    capturedDate: "2026-12-22",
    offsetMinutes: 540,
    clientMediaId: "d",
    imageRef: "abc",
    purgeRequested: false,
    purgedAt: null,
    deletedAt: null,
  };
  assert.deepEqual(
    dietItems([
      row,
      { ...row, imageRef: null },
      { ...row, deletedAt: "x" },
      { ...row, purgedAt: "x" },
      { ...row, purgeRequested: true },
    ]),
    [diet],
  );
});
test("A PC-only submission never requests a gallery file. A failed mixed submission returns no partial results", async (t) => {
  const requests = t.mock.method(
    globalThis,
    "fetch",
    async () => new Response(null, { status: 503 }),
  );
  const signal = new AbortController().signal;
  const picks = addLocal([], [local], 1, 100);
  assert.deepEqual(await resolvePicks("owner", picks, signal, 100), [local]);
  assert.equal(requests.mock.calls.length, 0);
  await assert.rejects(resolvePicks("owner", [...picks, daily], signal, 100));
  assert.equal(requests.mock.calls.length, 1);
  await assert.rejects(
    resolvePicks("owner", [daily], AbortSignal.abort(), 100),
  );
  assert.equal(requests.mock.calls.length, 1);
});
const photo = {
  id: "d",
  name: "20261222_020000_a8f600ba175a.jpg",
  mimeType: "image/jpeg",
  parents: ["week"],
  size: "4",
};
test("Daily capture name, time, mime, and trash filtering", () => {
  assert.deepEqual(fromDailyFile(photo), daily);
  for (const name of [
    "a.png",
    "20260230_083030_a8f600ba175a.jpg",
    "20261122_250000_a8f600ba175a.jpg",
  ])
    assert.equal(fromDailyFile({ ...photo, name }), null);
  assert.equal(fromDailyFile({ ...photo, trashed: true }), null);
  assert.equal(
    fromDailyFile({ ...photo, mimeType: "application/octet-stream" }),
    null,
  );
});
test("Daily date filtering uses the capture ISO week across calendar years", () => {
  assert.equal(dailyWeek("2021-01-01"), "2020-W53");
  assert.equal(dailyWeek("2024-12-30"), "2025-W01");
  assert.equal(dailyWeek("2026-02-30"), null);
});
test("Read-only Drive traversal respects pagination, folder membership and rejects unrelated thumbnails", async (t) => {
  const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
  const credentials = JSON.stringify({
    client_email: "test-only@example.invalid",
    private_key: privateKey.export({ format: "pem", type: "pkcs8" }),
  });
  const folder = "application/vnd.google-apps.folder";
  const root = { id: "base", name: "DAILY CAM", mimeType: folder };
  const year = {
    id: "year",
    name: "2026",
    parents: ["base"],
    mimeType: folder,
  };
  const week = {
    id: "week",
    name: "2026-W52 (12.21~12.27)",
    parents: ["year"],
    mimeType: folder,
  };
  const olderWeek = { ...week, id: "older", name: "2026-W51" };
  const oldestWeek = { ...week, id: "oldest", name: "2026-W50" };
  let reads = 0;
  let staleWeekUnavailable = false;
  let yearScans = 0;
  const lookups: string[] = [];
  t.mock.method(globalThis, "fetch", async (input: string) => {
    const url = new URL(input);
    if (url.host === "oauth2.googleapis.com")
      return Response.json({ access_token: "test", expires_in: 500 });
    assert.equal(url.host, "www.googleapis.com");
    const q = url.searchParams.get("q");
    if (q?.includes("'base'")) {
      yearScans++;
      return Response.json({ files: year.parents.includes("base") ? [year] : [] });
    }
    if (q?.includes("'year'")) return Response.json({ files: [week, olderWeek, oldestWeek] });
    if (q?.includes("'oldest'")) return Response.json({ files: [] });
    if (q?.includes("'week'"))
      return Response.json(
        url.searchParams.has("pageToken")
          ? { files: [photo] }
          : { files: [], nextPageToken: "later" },
      );
    if (url.searchParams.get("alt") === "media") {
      reads++;
      return new Response("jpeg", {
        headers: { "Content-Type": "image/jpeg" },
      });
    }
    lookups.push(url.pathname.split("/").at(-1)!);
    if (staleWeekUnavailable && url.pathname.endsWith("/week"))
      return new Response(null, { status: 503 });
    const entry = [root, year, week, olderWeek, photo].find((x) =>
      url.pathname.endsWith("/" + x.id),
    );
    return Response.json({
      ...entry,
      thumbnailLink: "https://invalid.example/private",
    });
  });
  const drive = await openDailyDrive(
    "base",
    credentials,
    new AbortController().signal,
  );
  assert.deepEqual(await drive.list(), { items: [daily], older: "2026-W51" });
  assert.deepEqual(await drive.list(), { items: [daily], older: "2026-W51" });
  assert.equal(yearScans, 1, "warm page skips hierarchy traversal");
  assert.deepEqual(await drive.list("", "2026-W51"), { items: [], older: null });
  assert.deepEqual(await drive.list("2026-12-21"), { items: [], older: "2026-W51" });
  lookups.length = 0;
  const first = drive.image("d", true);
  const second = drive.image("d", true);
  assert.deepEqual(lookups.sort(), ["base", "d", "d", "week", "year"]);
  assert.deepEqual(await Promise.all([first, second]), [null, null]);
  const originalParent = photo.parents;
  photo.parents = [olderWeek.id];
  staleWeekUnavailable = true;
  assert.equal((await drive.image("d", false))?.type, "image/jpeg");
  staleWeekUnavailable = false;
  photo.parents = ["another"];
  assert.equal(await drive.image("d", false), null);
  photo.parents = originalParent;
  assert.equal((await drive.image("d", false))?.type, "image/jpeg");
  year.parents = ["unrelated"];
  assert.equal(await drive.image("d", false), null);
  assert.deepEqual(await drive.list(), { items: [], older: null }, "reject cached moved folders");
  assert.equal(await drive.image("../x", false), null);
  assert.equal(reads, 2);
});
