// Engine `Templates` (`{{ reference }}` text). Same limits and the same Kotlin whitespace rule for the name.

const REFERENCE_NAME = /^[A-Za-z_][A-Za-z_0-9]*(\.[A-Za-z_][A-Za-z_0-9]*)*$/;
const MAX_INPUT_LENGTH = 16_384;

// Kotlin `String.trim()` removes Unicode whitespace and space separators, but not U+FEFF. Written as code points
// so no invisible character has to live in this file.
function isKotlinSpace(code: number): boolean {
  return (code >= 9 && code <= 13) || (code >= 0x1c && code <= 0x20) || code === 0xa0 || code === 0x1680 ||
    (code >= 0x2000 && code <= 0x200a) || code === 0x2028 || code === 0x2029 || code === 0x202f ||
    code === 0x205f || code === 0x3000;
}

function kotlinTrim(text: string): string {
  let start = 0;
  let end = text.length;
  while (start < end && isKotlinSpace(text.charCodeAt(start))) start++;
  while (end > start && isKotlinSpace(text.charCodeAt(end - 1))) end--;
  return text.substring(start, end);
}

export class TemplateError extends Error {}

type Part = { text: string; reference?: undefined } | { reference: string; text?: undefined };

function parts(template: string): Part[] {
  if (template.length > MAX_INPUT_LENGTH) throw new TemplateError("too long");
  const result: Part[] = [];
  let cursor = 0;
  while (cursor < template.length) {
    const open = template.indexOf("{{", cursor);
    if (open < 0) {
      result.push({ text: template.substring(cursor) });
      break;
    }
    if (open > cursor) result.push({ text: template.substring(cursor, open) });
    const close = template.indexOf("}}", open + 2);
    if (close < 0) throw new TemplateError("unclosed");
    const name = kotlinTrim(template.substring(open + 2, close));
    if (!REFERENCE_NAME.test(name)) throw new TemplateError("bad reference");
    result.push({ reference: name });
    cursor = close + 2;
  }
  if (result.length === 0) result.push({ text: "" });
  return result;
}

/** Throws TemplateError when the template does not parse. */
export function references(template: string): string[] {
  return parts(template).flatMap((part) => (part.reference !== undefined ? [part.reference] : []));
}

/** [resolve] returns the text for a reference, or null for "unknown" (rendered as empty, like the engine). */
export function render(template: string, resolve: (reference: string) => string | null): string {
  return parts(template).map((part) => (part.reference !== undefined ? resolve(part.reference) ?? "" : part.text)).join("");
}
