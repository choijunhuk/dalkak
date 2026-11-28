// Port of the engine's `MarketFacts.derive` and `MarketCheck.check` (market design sections 3 and 4).
// The golden corpus (server/tests/golden, copied from the engine) is the proof: same input, same output.
import { findings, onlyReference } from "./credentials.ts";
import { isPrivate, normalize } from "./domains.ts";
import type { MacroDoc, Step } from "./macro.ts";
import { find, RISK_ORDER, type Risk, requiredPermissions } from "./registry.ts";
import { references, render } from "./templates.ts";
import type { Val } from "./yaml.ts";

const URL_ACTIONS = new Set(["http.request", "url.open"]);
const COLLATE = (a: string, b: string) => (a < b ? -1 : a > b ? 1 : 0); // UTF-16 code unit order, like Kotlin's String.compareTo

export interface MarketFacts {
  permissions: string[];
  risk: Risk;
  typeIds: string[];
  variant: "any" | "full";
  domains: string[];
  dynamicUrls: { path: string; typeId: string }[];
  usesCall: boolean;
  usesWebhook: boolean;
}

export type IssueCode =
  | "TOO_LARGE" | "SECRET_DEFAULT" | "CREDENTIAL_HEADER" | "CREDENTIAL_QUERY" | "USES_CALL" | "USES_WEBHOOK"
  | "UNKNOWN_TYPE" | "URL_NOT_HTTP" | "HOST_HEADER" | "HEADERS_NOT_LITERAL" | "SECRET_LITERAL_SET"
  | "PRIVATE_ADDRESS" | "USES_MACRO_CONTROL";

export interface MarketIssue {
  code: IssueCode;
  path: string;
  detail?: string;
}

/** Visits every step with its path as the engine writes it (`do[0].then[1]`, `do[1].do[0]`, `on_error[0]`). */
function walk(steps: Step[], prefix: string, visit: (path: string, step: Step) => void): void {
  steps.forEach((step, index) => {
    const path = `${prefix}[${index}]`;
    visit(path, step);
    if (step.kind === "if") {
      walk(step.thenSteps, `${path}.then`, visit);
      walk(step.elseSteps, `${path}.else`, visit);
    } else if (step.kind === "repeat") {
      walk(step.steps, `${path}.do`, visit);
    }
  });
}

type UrlReading = { kind: "static"; host: string } | { kind: "nohost" } | { kind: "dynamic" };

/**
 * Reads a URL from the macro text alone. `{{vars.name}}` becomes the variable's default only when nothing can change
 * it: declared, not secret, a plain default (text without `{{`, integer, boolean) and no `var.set` writes it.
 */
class StaticUrls {
  private readonly values = new Map<string, string>();

  constructor(doc: MacroDoc) {
    const written = new Set<string>();
    let computed = false;
    const scan = (_path: string, step: Step) => {
      if (step.kind === "action" && step.typeId === "var.set") {
        const name = step.parameters.get("name");
        if (typeof name === "string" && !name.includes("{{")) written.add(name);
        else computed = true;
      }
    };
    walk(doc.steps, "do", scan);
    walk(doc.onError, "on_error", scan);
    if (computed) return;
    for (const variable of doc.variables) {
      if (variable.secret || written.has(variable.name)) continue;
      const value = variable.default;
      if ((typeof value === "string" && !value.includes("{{")) || typeof value === "bigint" || typeof value === "boolean") {
        this.values.set(variable.name, String(value));
      }
    }
  }

  read(template: string): UrlReading {
    try {
      if (references(template).length === 0) return this.reading(template);
    } catch {
      return { kind: "dynamic" };
    }
    const prefix = template.substring(0, template.indexOf("{{"));
    const schemeEnd = prefix.indexOf("://");
    if (schemeEnd >= 0) {
      let authorityEnd = -1;
      for (let i = schemeEnd + 3; i < prefix.length; i++) {
        if ("/?#".includes(prefix[i])) {
          authorityEnd = i;
          break;
        }
      }
      if (authorityEnd >= 0) {
        const host = normalize(prefix.substring(0, authorityEnd));
        if (host !== null) return { kind: "static", host };
      }
    }
    const resolved = this.resolve(template);
    return resolved === null ? { kind: "dynamic" } : this.reading(resolved);
  }

  private reading(text: string): UrlReading {
    const host = normalize(text);
    return host === null ? { kind: "nohost" } : { kind: "static", host };
  }

  /** The URL text, or null when it cannot be read statically. */
  resolve(template: string): string | null {
    let complete = true;
    let text: string;
    try {
      text = render(template, (reference) => {
        const name = reference.startsWith("vars.") ? reference.substring("vars.".length) : reference;
        const value = reference.startsWith("vars.") && !name.includes(".") ? this.values.get(name) : undefined;
        if (value === undefined) complete = false;
        return value ?? null;
      });
    } catch {
      return null;
    }
    return complete ? text : null;
  }
}

export function derive(doc: MacroDoc): MarketFacts {
  const typeIds = new Set<string>();
  let full = false;
  const note = (typeId: string, kind: "trigger" | "condition" | "action") => {
    typeIds.add(typeId);
    const definition = find(typeId, kind);
    if (definition && !definition.variants.includes("play")) full = true;
  };
  doc.triggers.forEach((trigger) => note(trigger.typeId, "trigger"));
  doc.conditions.forEach((condition) => note(condition.typeId, "condition"));

  const permissions = new Set<string>();
  let risk: Risk = "low";
  const raise = (level: Risk) => {
    if (RISK_ORDER[level] > RISK_ORDER[risk]) risk = level;
  };
  doc.triggers.forEach((trigger) => {
    const definition = find(trigger.typeId, "trigger");
    if (definition) {
      requiredPermissions(definition, trigger.parameters).forEach((p) => permissions.add(p));
      raise(definition.risk);
    }
  });
  doc.conditions.forEach((condition) => {
    const definition = find(condition.typeId, "condition");
    if (definition) {
      requiredPermissions(definition, condition.parameters).forEach((p) => permissions.add(p));
      raise(definition.risk);
    }
  });

  let usesCall = false;
  const urls = new StaticUrls(doc);
  const domains = new Set<string>();
  const dynamic: { path: string; typeId: string }[] = [];
  const visit = (path: string, step: Step) => {
    if (step.kind === "call") {
      usesCall = true;
      raise("high");
    } else if (step.kind === "action") {
      note(step.typeId, "action");
      const definition = find(step.typeId, "action");
      if (definition) {
        requiredPermissions(definition, step.parameters).forEach((p) => permissions.add(p));
        raise(definition.risk);
      }
      if (URL_ACTIONS.has(step.typeId) && step.parameters.has("url")) {
        const url = step.parameters.get("url");
        const reading = typeof url === "string" ? urls.read(url) : null;
        // A URL read statically but without a host is as unknown as a computed one: fail closed.
        if (reading && reading.kind === "static") domains.add(reading.host);
        else dynamic.push({ path, typeId: step.typeId });
      }
    }
  };
  walk(doc.steps, "do", visit);
  walk(doc.onError, "on_error", visit);

  if (dynamic.length > 0 || [...domains].some(isPrivate)) raise("high");
  return {
    permissions: [...permissions].sort(COLLATE),
    risk,
    typeIds: [...typeIds].sort(COLLATE),
    variant: full ? "full" : "any",
    domains: [...domains].sort(COLLATE),
    dynamicUrls: dynamic.sort((a, b) => COLLATE(a.path, b.path) || COLLATE(a.typeId, b.typeId)),
    usesCall,
    usesWebhook: doc.triggers.some((trigger) => trigger.typeId === "webhook"),
  };
}

/**
 * Issues in the engine's order. `TOO_LARGE` (first in the engine) is raised by `readYaml` before a document exists:
 * the size is measured on the uploaded text, not on the engine's canonical share text (see the DEVLOG).
 */
export function check(doc: MacroDoc): MarketIssue[] {
  const issues: MarketIssue[] = [];
  doc.variables.filter((v) => v.secret && v.default !== null).forEach((v) => issues.push({ code: "SECRET_DEFAULT", path: `vars.${v.name}` }));
  doc.triggers.forEach((trigger, index) => {
    if (!find(trigger.typeId, "trigger")) issues.push({ code: "UNKNOWN_TYPE", path: `when[${index}]`, detail: trigger.typeId });
    if (trigger.typeId === "webhook") issues.push({ code: "USES_WEBHOOK", path: `when[${index}]` });
  });
  doc.conditions.forEach((condition, index) => {
    if (!find(condition.typeId, "condition")) issues.push({ code: "UNKNOWN_TYPE", path: `if[${index}]`, detail: condition.typeId });
  });
  const secretNames = new Set(doc.variables.filter((v) => v.secret).map((v) => v.name));
  const urls = new StaticUrls(doc);
  const visit = (path: string, step: Step) => {
    if (step.kind === "call") {
      issues.push({ code: "USES_CALL", path });
      return;
    }
    if (step.kind !== "action") return;
    if (!find(step.typeId, "action")) issues.push({ code: "UNKNOWN_TYPE", path, detail: step.typeId });
    if (step.typeId === "macro.enable" || step.typeId === "macro.disable") issues.push({ code: "USES_MACRO_CONTROL", path });
    if (step.typeId === "var.set") {
      // A secret variable may only receive another secret variable or a trigger value, never text written in the macro.
      const name = step.parameters.get("name");
      const mayBeSecret = typeof name === "string" && ((name.includes("{{") && secretNames.size > 0) || secretNames.has(name));
      const value = step.parameters.get("value");
      const safe = typeof value === "string" &&
        onlyReference(value, (reference) => reference.startsWith("trigger.") || (reference.startsWith("vars.") && secretNames.has(reference.substring("vars.".length))));
      if (mayBeSecret && !safe) issues.push({ code: "SECRET_LITERAL_SET", path: `${path}.value` });
    }
    if (!URL_ACTIONS.has(step.typeId)) return;
    // Only http.request has headers; both actions can carry a credential in the URL's query.
    const headers: Val | undefined = step.typeId === "http.request" ? step.parameters.get("headers") : undefined;
    // A whole map written as one template cannot be read, so the checks below could be skipped through it.
    if (headers !== undefined && headers !== null && !(headers instanceof Map)) issues.push({ code: "HEADERS_NOT_LITERAL", path: `${path}.headers` });
    if (headers instanceof Map) {
      for (const name of headers.keys()) {
        if (name.replace(/^[\u0000- ]+|[\u0000- ]+$/g, "").toLowerCase() === "host") {
          issues.push({ code: "HOST_HEADER", path: `${path}.headers.${name}` });
        }
      }
    }
    for (const finding of findings(secretNames, headers, step.parameters.get("url"), (template) => urls.resolve(template))) {
      issues.push(finding.kind === "HEADER"
        ? { code: "CREDENTIAL_HEADER", path: `${path}.headers.${finding.name}` }
        : { code: "CREDENTIAL_QUERY", path: `${path}.url` });
    }
    const url = step.parameters.get("url");
    const reading = typeof url === "string" ? urls.read(url) : null;
    if (reading?.kind === "nohost") issues.push({ code: "URL_NOT_HTTP", path: `${path}.url` });
    else if (reading?.kind === "static" && isPrivate(reading.host)) issues.push({ code: "PRIVATE_ADDRESS", path: `${path}.url` });
  };
  walk(doc.steps, "do", visit);
  walk(doc.onError, "on_error", visit);
  const seen = new Set<string>();
  return issues.filter((issue) => {
    const key = `${issue.code}\u0000${issue.path}\u0000${issue.detail ?? ""}`;
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}
