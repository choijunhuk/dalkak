// publish: upload a macro version (market design section 6). Email-linked accounts only, 10 calls per hour.
// Runs the section 4 checks again on the server, then writes through a database function. With `"dry_run": true`
// it returns the derived facts and issues without writing (used by the golden-corpus test and by apps that
// want the server's opinion first); dry runs have their own, larger limit.
import { ApiError, authenticate, isUuid, rateLimit, requireString, rpc, serve } from "../_shared/http.ts";
import { DocError, parseMacro } from "../_shared/macro.ts";
import { check, derive } from "../_shared/market.ts";
import { REGISTRY_VERSION } from "../_shared/registry.ts";
import { Reject } from "../_shared/yaml.ts";

const SLUG = /^[a-z0-9]+(-[a-z0-9]+)*$/;
const VERSION = /^(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}$/;

Deno.serve(serve(async (req, body) => {
  const caller = await authenticate(req, false);
  const dryRun = body.dry_run === true;
  if (dryRun) await rateLimit([`publish_dry:${caller.id}`], [300], ["1 hour"]);
  else await rateLimit([`publish:${caller.id}`], [10], ["1 hour"]);

  const slug = requireString(body, "slug", 64);
  const version = requireString(body, "version", 20);
  const yaml = requireString(body, "yaml", 300_000);
  if (!SLUG.test(slug) || !VERSION.test(version)) throw new ApiError(400, "BAD_REQUEST");

  let doc;
  try {
    doc = parseMacro(yaml);
  } catch (error) {
    if (error instanceof Reject && error.code === "TOO_LARGE") {
      throw new ApiError(422, "CHECK_FAILED", { issues: [{ code: "TOO_LARGE", path: "" }] });
    }
    throw new ApiError(422, "INVALID_DOCUMENT", { reason: error instanceof Reject ? error.code : error instanceof DocError ? "DOC_INVALID" : "YAML_SYNTAX" });
  }
  // Design section 4, rule 2: the file says what the request says.
  if (doc.formatVersion !== 1) throw new ApiError(422, "INVALID_DOCUMENT", { reason: "FORMAT_VERSION" });
  if (doc.id !== slug) throw new ApiError(422, "ID_MISMATCH");
  if (doc.version !== version) throw new ApiError(422, "VERSION_MISMATCH");

  const facts = derive(doc);
  const issues = check(doc);
  if (dryRun) return { dry_run: true, facts, issues };
  if (issues.length > 0) throw new ApiError(422, "CHECK_FAILED", { issues });

  const title = requireString(body, "title", 100, true).trim() || doc.name.trim();
  if (title.length < 1 || title.length > 100) throw new ApiError(400, "BAD_REQUEST");
  const summary = requireString(body, "summary", 500, true);
  const changelog = requireString(body, "changelog", 2000, true);
  const forkedFrom = body.forked_from ?? null;
  if (forkedFrom !== null && !isUuid(forkedFrom)) throw new ApiError(400, "BAD_REQUEST");

  return await rpc("market_publish", {
    p_owner: caller.id,
    p_slug: slug,
    p_version: version,
    p_title: title,
    p_summary: summary,
    p_yaml: yaml,
    p_facts: facts,
    p_registry_version: REGISTRY_VERSION,
    p_changelog: changelog,
    p_forked_from: forkedFrom,
  });
}));
