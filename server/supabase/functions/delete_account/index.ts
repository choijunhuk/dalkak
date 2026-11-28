// delete_account: delete the caller's account (market design section 6). The database part runs first: the caller's
// macros are withdrawn (rows stay so blocks survive; their versions go unless blocked or hidden), IP hash and account
// age are cleared from the caller's installs. Install rows stay as raw data with user_id cleared (`on delete set null`).
import { authenticate, rpc, serve } from "../_shared/http.ts";

Deno.serve(serve(async (req) => {
  const caller = await authenticate(req, true);
  await rpc("market_withdraw_account", { p_user: caller.id });
  const key = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  const response = await fetch(`${Deno.env.get("SUPABASE_URL")}/auth/v1/admin/users/${caller.id}`, {
    method: "DELETE",
    headers: { apikey: key ?? "", authorization: `Bearer ${key}`, "content-type": "application/json" },
    body: JSON.stringify({ should_soft_delete: false }),
  });
  if (!response.ok) throw new Error("account deletion failed");
  return { deleted: true };
}));
