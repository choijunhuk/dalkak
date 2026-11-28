// report: report a macro (market design section 6). Only an email-linked account that installed the macro may report;
// the database enforces that, and five reports hide the macro.
import { authenticate, rateLimit, requireString, requireUuid, rpc, serve } from "../_shared/http.ts";

Deno.serve(serve(async (req, body) => {
  const caller = await authenticate(req, false);
  const macroId = requireUuid(body.macro_id);
  const reason = requireString(body, "reason", 500);
  await rateLimit([`report:${caller.id}`], [20], ["1 hour"]);
  return await rpc("market_report", { p_user: caller.id, p_macro: macroId, p_reason: reason });
}));
