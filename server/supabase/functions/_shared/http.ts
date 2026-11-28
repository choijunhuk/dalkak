// Shared plumbing for the market functions: request limits, fixed error codes, caller checks, database calls and call counting.
// No supabase-js (the design allows exactly one new server dependency: the YAML parser). Plain `fetch` to the
// Supabase API. Nothing from a request body or header is ever logged or put in an error response.

const MAX_BODY_BYTES = 400_000;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string, readonly extra: Record<string, unknown> = {}) {
    super(code);
  }
}

export function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json; charset=utf-8" } });
}

type Body = Record<string, unknown>;

/** Reads the body stream and stops with 413 as soon as it passes the limit. `content-length` is not trusted. */
async function readBounded(req: Request): Promise<string> {
  if (!req.body) return "";
  const reader = req.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > MAX_BODY_BYTES) {
      reader.cancel().catch(() => {}); // not awaited: it can wait for the sender
      throw new ApiError(413, "BODY_TOO_LARGE");
    }
    chunks.push(value);
  }
  const all = new Uint8Array(total);
  let at = 0;
  for (const chunk of chunks) {
    all.set(chunk, at);
    at += chunk.byteLength;
  }
  return new TextDecoder().decode(all);
}

/** One entry point per function: POST only, bounded JSON object body, fixed error responses. */
export function serve(run: (req: Request, body: Body) => Promise<unknown>): (req: Request) => Promise<Response> {
  return async (req) => {
    try {
      if (req.method !== "POST") throw new ApiError(405, "METHOD_NOT_ALLOWED");
      const text = await readBounded(req);
      let body: unknown;
      try {
        body = JSON.parse(text === "" ? "{}" : text);
      } catch {
        throw new ApiError(400, "BAD_REQUEST");
      }
      if (typeof body !== "object" || body === null || Array.isArray(body)) throw new ApiError(400, "BAD_REQUEST");
      return json(200, await run(req, body as Body));
    } catch (error) {
      if (error instanceof ApiError) return json(error.status, { error: error.code, ...error.extra });
      // Only the error's kind is logged: its message could carry request content.
      console.error("internal error:", error instanceof Error ? error.name : typeof error);
      return json(500, { error: "INTERNAL" });
    }
  };
}

export function requireString(body: Body, key: string, max: number, optional = false): string {
  const value = body[key];
  if (value === undefined || value === null) {
    if (optional) return "";
    throw new ApiError(400, "BAD_REQUEST");
  }
  if (typeof value !== "string" || value.length > max) throw new ApiError(400, "BAD_REQUEST");
  return value;
}

export function requireUuid(value: unknown): string {
  if (typeof value !== "string" || !UUID.test(value)) throw new ApiError(400, "BAD_REQUEST");
  return value;
}

export function isUuid(value: unknown): value is string {
  return typeof value === "string" && UUID.test(value);
}

// ---------------------------------------------------------------------------------------------------
// Caller

export interface Caller {
  id: string;
  /** True when the token or the user record says anonymous. */
  anonymous: boolean;
  createdAt: string | null;
}

function env(name: string): string {
  const value = Deno.env.get(name);
  if (!value) throw new Error("missing env " + name);
  return value;
}

function claimsOf(token: string): Record<string, unknown> {
  const parts = token.split(".");
  if (parts.length !== 3) throw new ApiError(401, "UNAUTHENTICATED");
  try {
    const base64 = parts[1].replace(/-/g, "+").replace(/_/g, "/");
    const padded = base64 + "=".repeat((4 - (base64.length % 4)) % 4);
    const claims = JSON.parse(new TextDecoder().decode(Uint8Array.from(atob(padded), (c) => c.charCodeAt(0))));
    if (typeof claims !== "object" || claims === null) throw new Error();
    return claims as Record<string, unknown>;
  } catch {
    throw new ApiError(401, "UNAUTHENTICATED");
  }
}

/**
 * The gateway has checked the token's signature (verify_jwt). Here the function checks the rest itself: it must be a
 * signed-in user's token (not the anon key), not expired, and the auth server must still know the user.
 * `linked` callers (email-linked, not anonymous) are required unless [allowAnonymous].
 */
export async function authenticate(req: Request, allowAnonymous: boolean): Promise<Caller> {
  const header = req.headers.get("authorization") ?? "";
  const match = /^Bearer (\S+)$/.exec(header);
  if (!match) throw new ApiError(401, "UNAUTHENTICATED");
  const token = match[1];
  const claims = claimsOf(token);
  if (claims.role !== "authenticated" || !isUuid(claims.sub)) throw new ApiError(401, "UNAUTHENTICATED");
  if (typeof claims.exp !== "number" || claims.exp * 1000 <= Date.now()) throw new ApiError(401, "UNAUTHENTICATED");

  const response = await fetch(`${env("SUPABASE_URL")}/auth/v1/user`, {
    headers: { apikey: Deno.env.get("SUPABASE_ANON_KEY") ?? env("SUPABASE_SERVICE_ROLE_KEY"), authorization: `Bearer ${token}` },
  });
  if (!response.ok) throw new ApiError(401, "UNAUTHENTICATED");
  const user = await response.json() as Record<string, unknown>;
  if (user.id !== claims.sub) throw new ApiError(401, "UNAUTHENTICATED");

  const hasEmail = typeof user.email === "string" && user.email !== "" && !!user.email_confirmed_at;
  const anonymous = claims.is_anonymous === true || user.is_anonymous === true || !hasEmail;
  // `anonymous` above also covers a user with no confirmed email; the two cases are the same for every rule.
  if (anonymous && !allowAnonymous) throw new ApiError(403, "ANONYMOUS_NOT_ALLOWED");
  return { id: claims.sub as string, anonymous, createdAt: typeof user.created_at === "string" ? user.created_at : null };
}

// ---------------------------------------------------------------------------------------------------
// Database (service role, only from function code)

const DB_ERRORS: Record<string, number> = {
  NOT_FOUND: 404,
  FORBIDDEN: 403,
  MACRO_BLOCKED: 403,
  MACRO_WITHDRAWN: 403,
  RATE_LIMITED: 429,
  REPORT_NOT_ALLOWED: 403,
  NOT_INSTALLABLE: 409,
  VERSION_NOT_CURRENT: 409,
  VERSION_NOT_INCREASED: 409,
  ALREADY_REPORTED: 409,
  NOT_PENDING: 409,
  IMMUTABLE_VERSION: 409,
  FORKED_FROM_NOT_INSTALLED: 422,
  FORKED_FROM_IMMUTABLE: 422,
  FORKED_FROM_BLOCKED: 422,
};

export async function rpc(name: string, args: Record<string, unknown>): Promise<any> {
  const key = env("SUPABASE_SERVICE_ROLE_KEY");
  const response = await fetch(`${env("SUPABASE_URL")}/rest/v1/rpc/${name}`, {
    method: "POST",
    headers: { apikey: key, authorization: `Bearer ${key}`, "content-type": "application/json" },
    body: JSON.stringify(args),
  });
  if (response.ok) {
    const text = await response.text(); // a function returning void answers with an empty body
    return text === "" ? null : JSON.parse(text);
  }
  const failure = await response.json().catch(() => null) as { message?: unknown; code?: unknown } | null;
  const message = typeof failure?.message === "string" ? failure.message : "";
  if (Object.hasOwn(DB_ERRORS, message)) throw new ApiError(DB_ERRORS[message], message);
  if (failure?.code === "23505") throw new ApiError(409, "CONFLICT");
  throw new Error("database call failed");
}

/** Counts one call on every key and throws RATE_LIMITED when any key is over its limit (design section 6). */
export async function rateLimit(keys: string[], limits: number[], windows: string[]): Promise<void> {
  const allowed = await rpc("rate_check", { p_keys: keys, p_limits: limits, p_windows: windows });
  if (allowed !== true) throw new ApiError(429, "RATE_LIMITED");
}

// ---------------------------------------------------------------------------------------------------
// Client IP prefix, hashed with a secret salt (IPv4 /24, IPv6 /48). Returns null when no address is present.
// Only the one header named by the function env `CLIENT_IP_HEADER` (default `cf-connecting-ip`) is read: the proxy in
// front sets it. `x-forwarded-for` is never used (its left value is whatever the client sent). Callers must not skip
// their limit on null: they count it under a shared `unknown` key.

function prefixOf(address: string): string | null {
  const ip = address.trim();
  const v4 = /^(?:::ffff:)?(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.\d{1,3}$/i.exec(ip);
  if (v4) return `v4:${v4[1]}.${v4[2]}.${v4[3]}`;
  if (!/^[0-9a-f:]+$/i.test(ip) || !ip.includes(":")) return null;
  const halves = ip.toLowerCase().split("::");
  if (halves.length > 2) return null;
  const head = halves[0] === "" ? [] : halves[0].split(":");
  const tail = halves.length === 2 && halves[1] !== "" ? halves[1].split(":") : [];
  if (halves.length === 1 ? head.length !== 8 : head.length + tail.length > 7) return null;
  const groups = halves.length === 1 ? head : [...head, ...new Array<string>(8 - head.length - tail.length).fill("0"), ...tail];
  return "v6:" + groups.slice(0, 3).map((g) => g.padStart(4, "0")).join(":");
}

export async function ipPrefixHash(req: Request): Promise<string | null> {
  const raw = req.headers.get(Deno.env.get("CLIENT_IP_HEADER") || "cf-connecting-ip");
  if (!raw) return null;
  const prefix = prefixOf(raw);
  if (!prefix) return null;
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(env("IP_HASH_SALT")), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const signature = await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(prefix));
  return [...new Uint8Array(signature)].map((b) => b.toString(16).padStart(2, "0")).join("");
}
