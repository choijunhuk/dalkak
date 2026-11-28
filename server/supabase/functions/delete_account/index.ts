// delete_account: delete the caller's account and the macros they published (market design section 6).
// Install rows stay as raw data with user_id cleared (installs.user_id is `on delete set null`).
import { authenticate, serve } from "../_shared/http.ts";

Deno.serve(serve(async (req) => {
  const caller = await authenticate(req, true);
  const key = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  const response = await fetch(`${Deno.env.get("SUPABASE_URL")}/auth/v1/admin/users/${caller.id}`, {
    method: "DELETE",
    headers: { apikey: key ?? "", authorization: `Bearer ${key}`, "content-type": "application/json" },
    body: JSON.stringify({ should_soft_delete: false }),
  });
  if (!response.ok) throw new Error("account deletion failed");
  return { deleted: true };
}));
