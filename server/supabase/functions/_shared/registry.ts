// The engine's registry as exported by `:engine:exportMarketData` (copied by scripts/sync-market-data.sh).
// Only what the market needs: which type ids exist, their parameters, permissions, risk and build variants.
import data from "./registry.json" with { type: "json" };

export type Kind = "trigger" | "condition" | "action";
export type Risk = "low" | "medium" | "high";

export interface Definition {
  id: string;
  kind: Kind;
  risk: Risk;
  permissions: string[];
  variants: string[];
  parameters: { name: string; type: string; required: boolean; default: unknown; permissions: string[] }[];
}

const registry = data as unknown as { registryVersion: number; contentHash: string; definitions: Definition[] };

export const REGISTRY_VERSION: number = registry.registryVersion;
export const RISK_ORDER: Record<Risk, number> = { low: 0, medium: 1, high: 2 };

const table = new Map<string, Definition>();
for (const definition of registry.definitions) table.set(`${definition.kind}:${definition.id}`, definition);

export function find(id: string, kind: Kind): Definition | undefined {
  return table.get(`${kind}:${id}`);
}

/** Engine `Definition.requiredPermissions`: its own permissions plus those of parameters that are set or have a default. */
export function requiredPermissions(definition: Definition, configured: Map<string, unknown>): string[] {
  const result = new Set(definition.permissions);
  for (const parameter of definition.parameters) {
    if (configured.has(parameter.name) || parameter.default !== null) parameter.permissions.forEach((p) => result.add(p));
  }
  return [...result];
}
