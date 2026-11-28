// heartbeat: the app's daily sync (market design section 6). For each market-installed macro it sends the install id,
// whether the macro is on, how many times it ran since the last sync, and whether the user removed it. Each install
// may report twice a day. The reply per install is the macro's published_version, status and, if blocked, the reason.
// A pending (not yet approved) version is never returned. A user may call 20 times a day; items are handled in
// install_id order (inside the database function) and results come back in that order.
import { ApiError, authenticate, isUuid, rpc, serve } from "../_shared/http.ts";

const MAX_ITEMS = 100;

Deno.serve(serve(async (req, body) => {
  const caller = await authenticate(req, true);
  const installs = body.installs;
  if (!Array.isArray(installs) || installs.length < 1 || installs.length > MAX_ITEMS) throw new ApiError(400, "BAD_REQUEST");
  const items = installs.map((entry) => {
    const item = entry as Record<string, unknown> | null;
    if (typeof item !== "object" || item === null || !isUuid(item.install_id)) throw new ApiError(400, "BAD_REQUEST");
    const runs = item.runs ?? 0;
    if (typeof runs !== "number" || !Number.isInteger(runs) || runs < 0 || runs > 1_000_000) throw new ApiError(400, "BAD_REQUEST");
    if (typeof (item.enabled ?? false) !== "boolean" || typeof (item.removed ?? false) !== "boolean") throw new ApiError(400, "BAD_REQUEST");
    return { install_id: item.install_id, enabled: item.enabled ?? false, runs, removed: item.removed ?? false };
  });
  const results = await rpc("market_heartbeat", { p_user: caller.id, p_items: items }) as { result: string }[];
  // Every install already reported twice today: the app waits for tomorrow.
  if (results.every((entry) => entry.result === "rate_limited")) throw new ApiError(429, "RATE_LIMITED", { results });
  return { results };
}));
