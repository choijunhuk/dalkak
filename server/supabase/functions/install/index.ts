// install: record that this account installed the macro's current published version (market design section 6).
// Anonymous accounts may install. Limits: 10 per minute and 50 per day per account, 300 per day per IP prefix.
import { ApiError, authenticate, ipPrefixHash, rateLimit, requireString, requireUuid, rpc, serve } from "../_shared/http.ts";

const DEVICE_HASH = /^[A-Za-z0-9_-]{16,128}$/;

Deno.serve(serve(async (req, body) => {
  const caller = await authenticate(req, true);
  const macroId = requireUuid(body.macro_id);
  const version = requireString(body, "version", 20);
  const deviceHash = requireString(body, "device_hash", 128);
  if (!DEVICE_HASH.test(deviceHash)) throw new ApiError(400, "BAD_REQUEST");

  const ip = await ipPrefixHash(req);
  const keys = [`install:min:${caller.id}`, `install:day:${caller.id}`];
  const limits = [10, 50];
  const windows = ["1 minute", "24 hours"];
  if (ip) {
    keys.push(`install:ip:${ip}`);
    limits.push(300);
    windows.push("24 hours");
  }
  await rateLimit(keys, limits, windows);

  return await rpc("market_install", {
    p_user: caller.id,
    p_macro: macroId,
    p_version: version,
    p_device_hash: deviceHash,
    p_was_anonymous: caller.anonymous,
    p_account_created: caller.createdAt,
    p_ip_hash: ip,
  });
}));
