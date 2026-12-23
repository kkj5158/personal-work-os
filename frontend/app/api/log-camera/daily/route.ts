import type { NextRequest } from "next/server";
import { createSupabaseProxyClient } from "@/lib/supabase/proxyClient";
import { isAuthRequired } from "@/lib/supabase/env";
import { dailyWeek, openDailyDrive } from "@/lib/log/dailyDrive";

const headers = {
  "Cache-Control": "private, no-store",
  "X-Content-Type-Options": "nosniff",
  "Content-Security-Policy": "default-src 'none'; sandbox",
};
const fail = (status: number) => new Response(null, { status, headers });

export async function GET(request: NextRequest) {
  const owner = process.env.LOG_DAILY_OWNER_ID;
  const root = process.env.LOG_DAILY_DRIVE_FOLDER;
  const credentials = process.env.LOG_DAILY_DRIVE_CREDENTIALS;
  // A local anonymous DEV session must never acquire access to a private Drive folder.
  if (!isAuthRequired() || !owner || !root || !credentials) return fail(503);
  if (request.headers.get("X-Log-Owner") !== owner) return fail(404);
  const auth = createSupabaseProxyClient(request);
  if (!auth) return fail(401);
  try {
    const { data, error } = await auth.supabase.auth.getUser();
    if (error || data.user?.id !== owner) return fail(404);
    const params = request.nextUrl.searchParams;
    const through = params.get("through") ?? "";
    const older = params.get("older") ?? "";
    if ((through && !dailyWeek(through)) || (older && !/^20\d{2}-W(0[1-9]|[1-4]\d|5[0-3])$/.test(older)))
      return fail(400);
    const drive = await openDailyDrive(root, credentials, request.signal);
    if (!params.has("id"))
      return Response.json(await drive.list(through, older), { headers });
    const view = params.get("view");
    if (view !== "thumb" && view !== "image") return fail(400);
    const image = await drive.image(params.get("id")!, view === "thumb");
    return image
      ? new Response(image.body, {
          headers: { ...headers, "Content-Type": image.type },
        })
      : fail(404);
  } catch {
    return fail(502);
  }
}
