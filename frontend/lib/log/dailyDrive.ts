// Server only. Do not export the service token, file parents or thumbnail URLs to the browser.
import { sign } from "node:crypto";
import type { LibraryItem } from "./photoLibrary";

type Entry = {
  id: string;
  name: string;
  mimeType: string;
  parents?: string[];
  size?: string;
  trashed?: boolean;
  thumbnailLink?: string;
};
const folder = "application/vnd.google-apps.folder";
const endpoint = "https://www.googleapis.com/drive/v3/files";
const tokenEndpoint = "https://oauth2.googleapis.com/token";
const validId = (id: string) => /^[\w-]{1,160}$/.test(id);
const year = /^20\d\d$/;
const week = /^20\d\d-W(?:0[1-9]|[1-4]\d|5[0-3])(?:\s*\(.*\))?$/;
const weeksPerPage = 2;
// Hints allow concurrent lookups. Never use them as evidence of membership.
// A short-lived folder index only predicts which requests to start together.
// File listings and actual membership are checked live, even on a hit.
const indexes = new Map<string, { until: number; weeks: Entry[] }>();
const paths = new Map<string, [string, string]>();
const pendingFolders = new Map<string, Promise<Entry | null>>();
const encode = (data: unknown) =>
  Buffer.from(JSON.stringify(data)).toString("base64url");
let cache: { email: string; access: string; until: number } | undefined;
async function accessToken(credentials: string) {
  const { client_email: email, private_key: key } = JSON.parse(credentials);
  if (!email || !key) throw Error("Missing Drive identity");
  const now = Math.floor(Date.now() / 1000);
  if (cache && cache.email === email && cache.until > now + 90)
    return cache.access;
  const claim =
    encode({ alg: "RS256", typ: "JWT" }) +
    "." +
    encode({
      iss: email,
      scope: "https://www.googleapis.com/auth/drive.readonly",
      aud: tokenEndpoint,
      iat: now,
      exp: now + 3600,
    });
  const assertion =
    claim +
    "." +
    sign("RSA-SHA256", Buffer.from(claim), key).toString("base64url");
  const response = await fetch(tokenEndpoint, {
    method: "POST",
    redirect: "error",
    cache: "no-store",
    signal: AbortSignal.timeout(10000),
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    }),
  });
  if (!response.ok) throw Error("Drive authorization failed");
  const { access_token: access, expires_in: lifetime } = await response.json();
  if (!access) throw Error("Drive session missing");
  cache = { email, access, until: now + Number(lifetime) };
  return access as string;
}

export function fromDailyFile(file: Entry): LibraryItem | null {
  const m =
    /^(20\d{2})(\d{2})(\d{2})_([01]\d|2[0-3])([0-5]\d)([0-5]\d)_[a-f0-9-]{8,36}\.jpe?g$/i.exec(
      file.name,
    );
  if (!m || file.trashed || file.mimeType !== "image/jpeg" || !validId(file.id))
    return null;
  const date = m[1] + "-" + m[2] + "-" + m[3],
    time = m[4] + ":" + m[5] + ":" + m[6];
  const stamp = new Date(date + "T" + time + "Z");
  if (
    !Number.isFinite(stamp.getTime()) ||
    stamp.toISOString().slice(0, 10) !== date
  )
    return null;
  return { source: "daily", id: file.id, date, time };
}

export function dailyWeek(date: string) {
  if (!/^20\d{2}-\d{2}-\d{2}$/.test(date)) return null;
  const day = new Date(date + "T00:00:00Z");
  if (!Number.isFinite(+day) || day.toISOString().slice(0, 10) !== date) return null;
  // The ISO week belongs to the year of its Thursday.
  day.setUTCDate(day.getUTCDate() + 4 - (day.getUTCDay() || 7));
  const year = day.getUTCFullYear();
  const week = Math.ceil(((+day - Date.UTC(year, 0, 1)) / 86400000 + 1) / 7);
  return `${year}-W${String(week).padStart(2, "0")}`;
}

export async function openDailyDrive(
  root: string,
  credentials: string,
  signal: AbortSignal,
) {
  if (!validId(root)) throw Error("Invalid folder");
  const access = await accessToken(credentials);
  async function read(url: string, allowMissing = false, requestSignal = signal) {
    const res = await fetch(url, {
      headers: { Authorization: "Bearer " + access },
      cache: "no-store",
      redirect: "error",
      signal: AbortSignal.any([requestSignal, AbortSignal.timeout(15000)]),
    });
    if (allowMissing && res.status === 404) return res;
    if (!res.ok) {
      if (res.status === 401) cache = undefined;
      throw Error("Drive unavailable");
    }
    return res;
  }
  async function children(parents: string[], mime: string): Promise<Entry[]> {
    const results: Entry[] = [];
    for (let i = 0; i < parents.length; i += 16) {
      const ids = parents.slice(i, i + 16);
      if (!ids.every(validId)) throw Error("Invalid folder");
      const query =
        "trashed=false and mimeType='" +
        mime +
        "' and (" +
        ids.map((id) => "'" + id + "' in parents").join(" or ") +
        ")";
      const params = new URLSearchParams({
        q: query,
        pageSize: "1000",
        fields:
          "nextPageToken,incompleteSearch,files(id,name,mimeType,trashed,parents)",
      });
      for (;;) {
        const page = await (await read(endpoint + "?" + params)).json();
        if (page.incompleteSearch) throw Error("Incomplete Drive results");
        results.push(...page.files.filter((entry: Entry) =>
          entry.parents?.some((parent) => ids.includes(parent)),
        ));
        if (!page.nextPageToken) break;
        params.set("pageToken", page.nextPageToken);
      }
    }
    return results;
  }
  async function details(id: string, requestSignal = signal): Promise<Entry | null> {
    if (!validId(id)) throw Error("Invalid id");
    const response = await read(
        endpoint +
          "/" +
          id +
          "?fields=id,name,mimeType,parents,size,trashed,thumbnailLink",
        true,
        requestSignal,
    );
    return response.status === 404 ? null : response.json();
  }
  function folderDetails(id: string) {
    // Share only overlapping requests for the same Drive identity and root.
    // Individual client disconnects must not cancel another user's lookup.
    const key = JSON.stringify([access, root, id]);
    let pending = pendingFolders.get(key);
    if (!pending) {
      pending = details(id, AbortSignal.timeout(15000))
        .finally(() => pendingFolders.delete(key));
      pendingFolders.set(key, pending);
    }
    return pending;
  }
  const indexKey = JSON.stringify([root, JSON.parse(credentials).client_email]);
  async function discover() {
    const years = (await children([root], folder)).filter(f => year.test(f.name));
    const names = new Map(years.map(f => [f.id, f.name]));
    const weeks = (await children(years.map(f => f.id), folder)).filter(f =>
      week.test(f.name) && names.get(f.parents?.[0] ?? "") === f.name.slice(0, 4),
    );
    if (weeks.length && weeks.length <= 2048) {
      indexes.set(indexKey, { until: Date.now() + 30_000, weeks });
      if (indexes.size > 8) indexes.delete(indexes.keys().next().value!);
    }
    return weeks;
  }
  async function stillUnderRoot(page: Entry[]) {
    const expected = new Map<string,string>();
    for (const w of page) expected.set(w.parents![0], w.name.slice(0, 4));
    const match = async (id: string, parent: string, name: string) => {
      const current = await folderDetails(id);
      return !!current && !current.trashed && current.mimeType === folder &&
        current.name === name && current.parents?.[0] === parent;
    };
    return (await Promise.all([
      ...page.map(w => match(w.id, w.parents![0], w.name)),
      ...Array.from(expected, ([id, name]) => match(id, root, name)),
    ])).every(Boolean);
  }
  return {
    async list(through = "", older = "") {
      const latestWeek = through ? dailyWeek(through) : null;
      const cached = indexes.get(indexKey);
      const reuse = !!cached && cached.until > Date.now();
      const select = (weeks: Entry[]) => {
        const ordered = [...new Set(weeks.map(w => w.name.slice(0, 8)))]
          .filter(k => (!latestWeek || k <= latestWeek) && (!older || k < older))
          .sort().reverse();
        const keys = ordered.slice(0, weeksPerPage);
        return {
          weeks: weeks.filter(w => keys.includes(w.name.slice(0, 8))),
          next: ordered.length > weeksPerPage ? keys.at(-1)! : null,
        };
      };
      const page = async () => {
        let { weeks, next } = select(reuse ? cached.weeks : await discover());
        const photosFor = (dirs: Entry[]) => children(dirs.map(w => w.id), "image/jpeg");
        if (reuse && weeks.length <= 4) {
          // A moved folder invalidates the speculative response.
          const [valid, photos] = await Promise.all([stillUnderRoot(weeks), photosFor(weeks)]);
          if (valid) return { weeks, next, photos };
        }
        if (reuse) {
          indexes.delete(indexKey);
          ({ weeks, next } = select(await discover()));
        }
        return { weeks, next, photos: await photosFor(weeks) };
      };
      const [base, { weeks, next, photos }] = await Promise.all([folderDetails(root), page()]);
      if (!base || base.trashed || base.mimeType !== folder) throw Error("Folder missing");
      const parents = new Map(weeks.map(w => [w.id, w.parents?.[0]]));
      for (const photo of photos) {
        const w = photo.parents?.[0];
        const y = w && parents.get(w);
        if (w && y && validId(w) && validId(y) && validId(photo.id)) {
          paths.set(root + ":" + photo.id, [w, y]);
          if (paths.size > 2048) paths.delete(paths.keys().next().value!);
        }
      }
      return {
        items: photos.map(fromDailyFile).filter((item): item is LibraryItem =>
          !!item && (!through || item.date <= through),
        ),
        older: next,
      };
    },
    async image(id: string, small: boolean) {
      // Check membership on every file request, including when the user supplied an arbitrary ID.
      if (!validId(id)) return null;
      const hint = paths.get(root + ":" + id);
      // Speculative lookups must not block a file whose actual parents changed.
      const hintedWeek = hint && folderDetails(hint[0]).catch(() => undefined);
      const hintedYear = hint && folderDetails(hint[1]).catch(() => undefined);
      const [file, base] = await Promise.all([details(id), folderDetails(root)]);
      signal.throwIfAborted();
      if (!base || base.trashed || base.mimeType !== folder) return null;
      if (!file || !fromDailyFile(file) || !file.parents?.[0]) return null;
      let w = hint?.[0] === file.parents[0] ? await hintedWeek : undefined;
      if (w === undefined) w = await folderDetails(file.parents[0]);
      if (
        !w || w.trashed ||
        w.mimeType !== folder ||
        !week.test(w.name) ||
        !w.parents?.[0]
      )
        return null;
      let y = hint?.[1] === w.parents[0] ? await hintedYear : undefined;
      if (y === undefined) y = await folderDetails(w.parents[0]);
      if (
        !y || y.trashed ||
        y.mimeType !== folder ||
        !year.test(y.name) || y.name !== w.name.slice(0, 4) ||
        y.parents?.[0] !== root
      )
        return null;
      signal.throwIfAborted();
      let url = endpoint + "/" + id + "?alt=media";
      if (small) {
        if (!file.thumbnailLink) return null;
        const thumb = new URL(file.thumbnailLink);
        if (
          thumb.protocol !== "https:" ||
          !/^lh\d+\.googleusercontent\.com$/.test(thumb.host) ||
          thumb.username ||
          thumb.password
        )
          return null;
        url = thumb.href;
      } else if (!file.size || !(Number(file.size) > 0 && Number(file.size) <= 18 * 1024 * 1024))
        return null;
      const res = await read(url);
      const type = res.headers.get("content-type")?.split(";")[0];
      if (
        !type ||
        !(
          small ? ["image/jpeg", "image/png", "image/webp"] : ["image/jpeg"]
        ).includes(type)
      )
        throw Error("Unexpected media");
      return { type, body: res.body };
    },
  };
}
