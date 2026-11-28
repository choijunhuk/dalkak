// Reads a macro YAML text into plain values the way the engine's `MacroParser` reads scalars and nodes
// (snakeyaml-engine, JSON schema). The one server dependency is the Deno standard YAML parser, pinned here.
//
// The standard parser and the engine's differ (booleans, nulls, numbers, duplicate keys, aliases, tags), so:
//  - the text is parsed twice, once with the `failsafe` schema (every scalar is its raw text) and once with `json`
//    (to find which scalars are plain non-strings), and the engine's own scalar rules are then applied to the raw text;
//  - anything the engine would reject or read differently is rejected: explicit tags, complex keys, more than 32
//    anchors or aliases, a total size over 256 KiB, and an expansion over the engine's budgets.
// Rejecting more than the engine is allowed (the device re-checks); reading less strictly is not.
import { parse } from "jsr:@std/yaml@1.0.12";

export const MAX_BYTES = 256 * 1024;
const MAX_ANCHORS = 32;
const MAX_VISITED = 20_000;
const MAX_DEPTH = 50;
const LONG_MIN = -(2n ** 63n);
const LONG_MAX = 2n ** 63n - 1n;
const encoder = new TextEncoder();

/** null, string, boolean, integer (bigint, within Long), real (number), list, map (insertion order, string keys). */
export type Val = null | string | boolean | bigint | number | Val[] | Map<string, Val>;

/** A fixed reason; nothing from the document is put in it. */
export class Reject extends Error {
  constructor(readonly code: "TOO_LARGE" | "YAML_LIMIT" | "YAML_SYNTAX" | "YAML_NUMBER") {
    super(code);
  }
}

export function byteLength(text: string): number {
  return encoder.encode(text).length;
}

/** The engine's JSON-schema reading of a plain scalar's text. Throws for numbers the engine refuses. */
export function scalarOf(raw: string): Val {
  if (raw === "true") return true;
  if (raw === "false") return false;
  if (raw === "null" || raw === "") return null;
  if (/^-?(0|[1-9][0-9]*)$/.test(raw)) {
    const n = BigInt(raw);
    if (n < LONG_MIN || n > LONG_MAX) throw new Reject("YAML_NUMBER");
    return n;
  }
  if (/^-?(0|[1-9][0-9]*)(\.[0-9]*)?([eE][-+]?[0-9]+)?$/.test(raw)) {
    const real = Number(raw);
    if (!Number.isFinite(real)) throw new Reject("YAML_NUMBER");
    return real;
  }
  if (/^[-+]?\.(inf|Inf|INF)$|^\.(nan|NaN|NAN)$/.test(raw)) throw new Reject("YAML_NUMBER");
  return raw;
}

export function readYaml(text: string): Val {
  if (text.length > MAX_BYTES || byteLength(text) > MAX_BYTES) throw new Reject("TOO_LARGE");
  // Anchors and aliases: counted on the raw text before any parsing (CPU limit), a little too eagerly on purpose.
  const anchors = text.match(/(^|[\s[{,:-])[&*][^\s,[\]{}]/gm);
  if (anchors && anchors.length > MAX_ANCHORS) throw new Reject("YAML_LIMIT");
  // Explicit tags and complex (`? `) keys are read differently by the two parsers.
  if (/(^|[\s[{,])![^\s]/m.test(text) || /^\s*\?(\s|$)/m.test(text)) throw new Reject("YAML_SYNTAX");

  let loose: unknown;
  let raw: unknown;
  try {
    loose = parse(text, { schema: "json" });
    raw = parse(text, { schema: "failsafe" });
  } catch {
    throw new Reject("YAML_SYNTAX");
  }

  let visited = 0;
  let budget = byteLength(text) * 4;
  // Text bytes of every key and string, counted again for each alias that points at them. Without aliases this is
  // at most the document's own size; the engine measures the expanded document (`writeForShare`) against 256 KiB.
  let expanded = 0;
  const charge = (nodes: number, bytes = 0) => {
    expanded += bytes;
    if (expanded > MAX_BYTES) throw new Reject("TOO_LARGE");
    visited += nodes;
    budget -= nodes + bytes;
    if (visited > MAX_VISITED || budget < 0) throw new Reject("YAML_LIMIT");
  };

  const convert = (looseNode: unknown, rawNode: unknown, depth: number): Val => {
    if (depth > MAX_DEPTH) throw new Reject("YAML_LIMIT");
    charge(1);
    if (rawNode === null || rawNode === undefined) return null;
    if (Array.isArray(rawNode)) {
      if (!Array.isArray(looseNode) || looseNode.length !== rawNode.length) throw new Reject("YAML_SYNTAX");
      charge(rawNode.length);
      return rawNode.map((item, index) => convert(looseNode[index], item, depth + 1));
    }
    if (typeof rawNode === "object") {
      if (typeof looseNode !== "object" || looseNode === null || Array.isArray(looseNode)) throw new Reject("YAML_SYNTAX");
      const keys = Object.keys(rawNode);
      charge(keys.length);
      const out = new Map<string, Val>();
      for (const key of keys) {
        charge(0, byteLength(key));
        // The engine rejects keys that are not strings; a key that reads as a number, boolean or null is refused.
        if (typeof scalarOf(key) !== "string") throw new Reject("YAML_SYNTAX");
        if (!Object.hasOwn(looseNode, key)) throw new Reject("YAML_SYNTAX");
        out.set(key, convert((looseNode as Record<string, unknown>)[key], (rawNode as Record<string, unknown>)[key], depth + 1));
      }
      return out;
    }
    if (typeof rawNode === "string") {
      charge(0, byteLength(rawNode));
      // A string in the typed reading is a quoted or unresolved scalar: it stays text. Anything else was a plain scalar.
      return typeof looseNode === "string" ? rawNode : scalarOf(rawNode);
    }
    throw new Reject("YAML_SYNTAX");
  };

  if (raw === null || raw === undefined) throw new Reject("YAML_SYNTAX");
  return convert(loose, raw, 0);
}
