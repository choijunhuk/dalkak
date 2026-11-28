// Port of the engine's `MarketDomains` (market design section 4, rule 6). The engine file's header is the rule;
// the golden corpus is the proof. Where the JVM's IDNA2003 and this runtime's UTS46 could read a host differently,
// the host is refused (null), so both sides land on "dynamic address".
const SCHEME = /^([A-Za-z][A-Za-z0-9+.-]*):\/\//;
const LABEL = /^[a-z0-9_-]+$/;
const HEX_GROUP = /^[0-9a-f]{1,4}$/;
const OCTET = /^(0|[1-9][0-9]{0,2})$/;
// ß, final sigma, ZWNJ, ZWJ, and the ideographic full stops U+3002, U+FF0E, U+FF61.
const AMBIGUOUS = new Set(["ß", "ς", "‌", "‍", "。", "．", "｡"]);
// Hangul syllables, hiragana and katakana, CJK ideographs, Latin-1 letters (no multiplication or division sign), Latin Extended-A.
const ALLOWED_NON_ASCII: [number, number][] = [
  [0xac00, 0xd7a3], [0x3041, 0x30ff], [0x4e00, 0x9fa5], [0xc0, 0xd6], [0xd8, 0xf6], [0xf8, 0xff], [0x100, 0x17f],
];
const isDigits =(text: string) => /^[0-9]*$/.test(text);

function indexOfAny(text: string, chars: string, from = 0): number {
  for (let i = from; i < text.length; i++) if (chars.includes(text[i])) return i;
  return -1;
}

export function normalize(url: string): string | null {
  for (let i = 0; i < url.length; i++) {
    const c = url.charCodeAt(i);
    if (c <= 0x20 || c === 0x7f || c === 0x5c) return null;
  }
  const head = SCHEME.exec(url);
  if (!head) return null;
  const scheme = head[1].toLowerCase();
  if (scheme !== "http" && scheme !== "https") return null;
  const rest = url.substring(head[0].length);
  const end = indexOfAny(rest, "/?#");
  const authority = end < 0 ? rest : rest.substring(0, end);
  const ats = authority.split("@").length - 1;
  if (ats > 1) return null;
  const hostPort = ats === 0 ? authority : authority.substring(authority.indexOf("@") + 1);
  if (hostPort.startsWith("[")) {
    const close = hostPort.indexOf("]");
    if (close < 0) return null;
    const after = hostPort.substring(close + 1);
    if (after !== "" && !after.startsWith(":")) return null;
    if (!isDigits(after.startsWith(":") ? after.substring(1) : after)) return null;
    const groups = ipv6Groups(hostPort.substring(1, close).toLowerCase());
    if (!groups) return null;
    return "[" + ipv6Text(groups) + "]";
  }
  const colon = hostPort.lastIndexOf(":");
  const host = colon < 0 ? hostPort : hostPort.substring(0, colon);
  const port = colon < 0 ? "" : hostPort.substring(colon + 1);
  if (!isDigits(port)) return null;
  let lower = host.toLowerCase();
  if (lower.endsWith(".")) lower = lower.substring(0, lower.length - 1);
  for (const c of lower) if (AMBIGUOUS.has(c)) return null;
  const ascii = toAscii(lower);
  if (ascii === null) return null;
  const labels = ascii.split(".");
  if (ascii === "" || !labels.every((label) => LABEL.test(label))) return null;
  const last = labels[labels.length - 1];
  if ((isDigits(last) || last.startsWith("0x")) && !(labels.length === 4 && labels.every((l) => OCTET.test(l) && Number(l) <= 255))) {
    return null;
  }
  return ascii;
}

/** The JVM's `IDN.toASCII` for the hosts that matter: ASCII passes through (labels of 1 to 63 characters). */
function toAscii(host: string): string | null {
  const labels = host.split(".");
  if (host !== "" && labels.some((label, index) => label.length > 63 || (label === "" && index < labels.length - 1))) return null;
  // eslint-disable-next-line no-control-regex
  if (/^[\x00-\x7f]*$/.test(host)) return host;
  // Non-ASCII: only plain letters, digits, dots, hyphens and underscores around them; the runtime's UTS46 does the mapping.
  if (/[\x00-\x7f]/.test(host.replace(/[a-z0-9_.-]/g, ""))) return null;
  // The engine's JVM table (Unicode 3.2) refuses letters this runtime accepts (`ȡ`, emoji). Only a conservative
  // list of scripts is let through; anything else is "dynamic address". Stricter than the engine is the safe side.
  for (const c of host) {
    const cp = c.codePointAt(0)!;
    if (cp > 0x7f && !ALLOWED_NON_ASCII.some(([from, to]) => cp >= from && cp <= to)) return null;
  }
  try {
    const converted = new URL("http://" + host + "/").hostname.toLowerCase();
    if (converted === "") return null;
    // A numeric result came from a fullwidth or mapped form; the JVM would not have made it a dotted-decimal address.
    if (/^[0-9.]+$/.test(converted) && converted !== host.normalize("NFKC")) return null;
    if (converted.split(".").some((label) => label.length > 63)) return null;
    return converted;
  } catch {
    return null;
  }
}

/** True for a host [normalize] returned that is on the installer's own machine or network. */
export function isPrivate(host: string): boolean {
  if (host === "localhost" || host.endsWith(".local")) return true;
  if (host.startsWith("[")) {
    const groups = ipv6Groups(host.substring(1, host.length - 1));
    if (!groups) return false;
    const allZeroButLast = groups.slice(0, 7).every((g) => g === 0);
    return (allZeroButLast && groups[7] <= 1) || (groups[0] & 0xfe00) === 0xfc00 || (groups[0] & 0xffc0) === 0xfe80;
  }
  const parts = host.split(".");
  if (parts.length !== 4 || !parts.every((p) => OCTET.test(p))) return false;
  const a = Number(parts[0]);
  const b = Number(parts[1]);
  return a === 0 || a === 127 || a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) || (a === 169 && b === 254);
}

/** Eight 16-bit groups of [text] (lowercase, no brackets), or null when it is not plain IPv6 text or is IPv4-mapped. */
function ipv6Groups(text: string): number[] | null {
  if (text === "" || /[^0-9a-f:]/.test(text)) return null;
  const halves = text.split("::");
  if (halves.length > 2) return null;
  const groupsOf = (part: string): number[] | null => {
    if (part === "") return [];
    const out: number[] = [];
    for (const piece of part.split(":")) {
      if (!HEX_GROUP.test(piece)) return null;
      out.push(parseInt(piece, 16));
    }
    return out;
  };
  const head = groupsOf(halves[0]);
  if (!head) return null;
  let all: number[];
  if (halves.length === 1) {
    all = head;
  } else {
    const tail = groupsOf(halves[1]);
    if (!tail) return null;
    if (head.length + tail.length > 7) return null;
    all = [...head, ...new Array<number>(8 - head.length - tail.length).fill(0), ...tail];
  }
  if (all.length !== 8) return null;
  return all.slice(0, 5).every((g) => g === 0) && all[5] === 0xffff ? null : all;
}

function ipv6Text(groups: number[]): string {
  let start = -1;
  let length = 0;
  let index = 0;
  while (index < 8) {
    if (groups[index] !== 0) {
      index++;
      continue;
    }
    let end = index;
    while (end < 8 && groups[end] === 0) end++;
    if (end - index > length) {
      start = index;
      length = end - index;
    }
    index = end;
  }
  const hex = (from: number, to: number) => groups.slice(from, to).map((g) => g.toString(16)).join(":");
  return length < 2 ? hex(0, 8) : hex(0, start) + "::" + hex(start + length, 8);
}
