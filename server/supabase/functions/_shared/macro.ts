// Reads macro YAML into the same document shape the engine's `MacroParser` builds (only what the market needs).
// Every structural problem the engine's parser reports is a rejection here too; messages are not kept, only
// the fixed code, because a message could quote the document.
import { find, type Kind } from "./registry.ts";
import { readYaml, type Val } from "./yaml.ts";

export interface VarDecl {
  name: string;
  type: string;
  default: Val;
  secret: boolean;
}
export interface Item {
  typeId: string;
  parameters: Map<string, Val>;
}
export type Step =
  | { kind: "action"; typeId: string; parameters: Map<string, Val> }
  | { kind: "if"; typeId: "if"; thenSteps: Step[]; elseSteps: Step[] }
  | { kind: "repeat"; typeId: "repeat"; steps: Step[] }
  | { kind: "call"; typeId: "call" }
  | { kind: "stop"; typeId: "stop" };
export interface MacroDoc {
  id: string;
  name: string;
  version: string;
  formatVersion: number;
  variables: VarDecl[];
  triggers: Item[];
  conditions: Item[];
  steps: Step[];
  onError: Step[];
}

export class DocError extends Error {
  constructor() {
    super("DOC_INVALID");
  }
}

const TOP_KEYS = new Set(["dalkak", "id", "name", "version", "description", "enabled", "vars", "when", "if", "do", "on_error"]);
const COMMON_OPTIONS = new Set(["timeout", "retry", "save_as", "continue_on_error"]);

function fail(): never {
  throw new DocError();
}

function mapping(node: Val | undefined, allowed: Set<string> | null = null): Map<string, Val> {
  if (node === undefined || node === null) return new Map();
  if (!(node instanceof Map)) fail();
  if (allowed) for (const key of node.keys()) if (!allowed.has(key)) fail();
  return node;
}

function sequence(node: Val | undefined): Val[] {
  if (node === undefined) return [];
  if (!Array.isArray(node)) fail();
  return node;
}

function string(node: Val | undefined): string | undefined {
  if (node === undefined) return undefined;
  if (typeof node !== "string") fail();
  return node;
}

function boolean(node: Val | undefined): boolean | undefined {
  if (node === undefined) return undefined;
  if (typeof node !== "boolean") fail();
  return node;
}

function integer(node: Val | undefined): bigint | undefined {
  if (node === undefined) return undefined;
  if (typeof node !== "bigint") fail();
  return node;
}

function int32(node: Val | undefined): number | undefined {
  const value = integer(node);
  if (value === undefined) return undefined;
  if (value < -(2n ** 31n) || value > 2n ** 31n - 1n) fail();
  return Number(value);
}

function single(item: Val): [string, Val] {
  const outer = mapping(item);
  if (outer.size !== 1) fail();
  const [entry] = outer.entries();
  return [entry[0], entry[1]];
}

function steps(node: Val | undefined): Step[] {
  return sequence(node).map((item): Step => {
    const [id, body] = single(item);
    switch (id) {
      case "if": {
        const fields = mapping(body, new Set(["cond", "then", "else"]));
        if (!fields.has("then")) fail();
        string(fields.get("cond"));
        return { kind: "if", typeId: "if", thenSteps: steps(fields.get("then")), elseSteps: steps(fields.get("else")) };
      }
      case "repeat": {
        const fields = mapping(body, new Set(["times", "while", "do"]));
        if (!fields.has("do")) fail();
        integer(fields.get("times"));
        string(fields.get("while"));
        return { kind: "repeat", typeId: "repeat", steps: steps(fields.get("do")) };
      }
      case "call": {
        const fields = mapping(body, new Set(["macro", "args"]));
        string(fields.get("macro"));
        mapping(fields.get("args"));
        return { kind: "call", typeId: "call" };
      }
      case "stop":
        mapping(body, new Set());
        return { kind: "stop", typeId: "stop" };
      default: {
        const definition = find(id, "action");
        const allowed = definition ? new Set([...definition.parameters.map((p) => p.name), ...COMMON_OPTIONS]) : null;
        const fields = mapping(body, allowed);
        const parameters = new Map<string, Val>();
        for (const [key, value] of fields) if (!COMMON_OPTIONS.has(key)) parameters.set(key, value);
        options(fields);
        return { kind: "action", typeId: id, parameters };
      }
    }
  });
}

/** Checks the options of an action step the way the engine's parser does; their values are not used by the market. */
function options(fields: Map<string, Val>): void {
  if (fields.has("retry")) {
    const retry = mapping(fields.get("retry"), new Set(["max", "backoff", "when_offline"]));
    if (!retry.has("max")) fail();
    if (retry.has("when_offline")) {
      const text = string(retry.get("when_offline"));
      if (text !== "fail" && text !== "queue") fail();
    }
    int32(retry.get("max"));
    string(retry.get("backoff"));
  }
  string(fields.get("timeout"));
  string(fields.get("save_as"));
  boolean(fields.get("continue_on_error"));
}

function items(node: Val | undefined, kind: Kind): Item[] {
  return sequence(node).map((item) => {
    const [id, paramsNode] = single(item);
    const definition = find(id, kind);
    const allowed = definition ? new Set(definition.parameters.map((p) => p.name)) : null;
    return { typeId: id, parameters: mapping(paramsNode, allowed) };
  });
}

/** Throws Reject (yaml.ts) for unreadable text and DocError for a document the engine's parser would refuse. */
export function parseMacro(text: string): MacroDoc {
  const root = readYaml(text);
  if (!(root instanceof Map)) fail();
  const top = mapping(root, TOP_KEYS);
  if (!top.has("dalkak")) fail();
  const formatVersion = int32(top.get("dalkak")) ?? 1;
  const id = string(top.get("id")) ?? "";
  const name = string(top.get("name")) ?? "";
  const version = string(top.get("version")) ?? "";
  string(top.get("description"));
  boolean(top.get("enabled"));
  const variables: VarDecl[] = [];
  for (const [varName, node] of mapping(top.get("vars"))) {
    const fields = mapping(node, new Set(["type", "default", "secret"]));
    variables.push({
      name: varName,
      type: string(fields.get("type")) ?? "",
      default: fields.get("default") ?? null,
      secret: boolean(fields.get("secret")) ?? false,
    });
  }
  return {
    id,
    name,
    version,
    formatVersion,
    variables,
    triggers: items(top.get("when"), "trigger"),
    conditions: items(top.get("if"), "condition"),
    steps: steps(top.get("do")),
    onError: steps(top.get("on_error")),
  };
}
