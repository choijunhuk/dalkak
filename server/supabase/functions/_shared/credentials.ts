// Port of the engine's `CredentialRules` in strict mode (market design section 4, rule 4).
// A credential written as a literal: a header or URL query key that looks like a credential name whose value is
// not exactly one `{{vars.<secret>}}` (optionally after a fixed `Bearer ` or `Basic `).
import { references, render } from "./templates.ts";
import type { Val } from "./yaml.ts";

export interface CredentialFinding {
  kind: "HEADER" | "QUERY";
  name: string;
}

export function credentialLike(name: string): boolean {
  const lower = name.toLowerCase();
  return ["authorization", "proxy-authorization", "cookie"].includes(lower) ||
    ["token", "secret", "key", "password"].some((part) => lower.includes(part));
}

/** True when [text] is nothing but one reference and [allowed] accepts it (no literal text around it). */
export function onlyReference(text: string, allowed: (reference: string) => boolean): boolean {
  try {
    const found = references(text);
    return found.length === 1 && render(text, () => "") === "" && allowed(found[0]);
  } catch {
    return false;
  }
}

function strictlyProtected(value: Val | undefined, secretNames: Set<string>): boolean {
  if (typeof value !== "string") return false;
  let rest = value;
  if (value.startsWith("Bearer ")) rest = value.substring("Bearer ".length);
  else if (value.startsWith("Basic ")) rest = value.substring("Basic ".length);
  return onlyReference(rest, (reference) => reference.startsWith("vars.") && secretNames.has(reference.substring("vars.".length)));
}

/** Java's `URLDecoder.decode(text, "UTF-8")`: `+` is a space, `%XX` bytes are UTF-8, a broken escape is an error (null). */
export function urlDecode(text: string): string | null {
  const bytes: number[] = [];
  const encoder = new TextEncoder();
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (c === "%") {
      const hex = text.substring(i + 1, i + 3);
      if (!/^[0-9a-fA-F]{2}$/.test(hex)) return null;
      bytes.push(parseInt(hex, 16));
      i += 2;
    } else if (c === "+") {
      bytes.push(0x20);
    } else {
      // Keep surrogate pairs whole.
      const point = text.codePointAt(i)!;
      bytes.push(...encoder.encode(String.fromCodePoint(point)));
      if (point > 0xffff) i++;
    }
  }
  return new TextDecoder("utf-8").decode(new Uint8Array(bytes));
}

/** Headers (a map; anything else means none) and the URL's query keys whose value is not a protected reference. */
export function findings(
  secretNames: Set<string>,
  headers: Val | undefined,
  url: Val | undefined,
  resolveKey: (template: string) => string | null,
): CredentialFinding[] {
  const result: CredentialFinding[] = [];
  if (headers instanceof Map) {
    for (const [name, value] of headers) {
      if (credentialLike(name) && !strictlyProtected(value, secretNames)) result.push({ kind: "HEADER", name });
    }
  }
  if (typeof url !== "string") return result;
  const hash = url.indexOf("#");
  const beforeHash = hash < 0 ? url : url.substring(0, hash);
  const question = beforeHash.indexOf("?");
  const query = question < 0 ? "" : beforeHash.substring(question + 1);
  for (const parameter of query.split("&")) {
    const equals = parameter.indexOf("=");
    const rawKey = equals < 0 ? parameter : parameter.substring(0, equals);
    const value = equals < 0 ? "" : parameter.substring(equals + 1);
    let key: string | null;
    if (rawKey.includes("{{")) {
      const resolved = resolveKey(rawKey);
      key = resolved === null ? null : urlDecode(resolved);
    } else {
      key = urlDecode(rawKey);
    }
    // A key that cannot be read (unresolved template, broken %-escape) is treated as a credential name.
    const named = key === null ? true : credentialLike(key);
    if (named && value !== "" && !strictlyProtected(value, secretNames)) result.push({ kind: "QUERY", name: key ?? rawKey });
  }
  return result;
}
