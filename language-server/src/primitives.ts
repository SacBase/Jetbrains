/**
 * Completion and highlighting for sac2c's primitive functions (prfs) such as `_add_SxS_` and `_sel_VxA_`.
 *
 * The list is generated from sac2c's sources (primitives.generated.ts, see
 * scripts/generate-primitives.py). Prfs are only offered once the word being typed starts with
 * `_`, so they do not crowd ordinary completion. The documentation is the builtin hover doc of the
 * prf's family (`_add_SxS_` -> docs/builtins/_add_.md).
 *
 * Calls of known prfs become semantic tokens of type `function` with the `defaultLibrary`
 * modifier (semanticTokens.ts), which the plugin colors as "Primitive function".
 */
import type { CompletionItem } from "vscode-languageserver/node";
import { CompletionItemKind, MarkupKind } from "vscode-languageserver/node";

import { resolveHoverDocumentation } from "$lsp-server/methods/textDocument/hover/hoverDocs";

import { PRIMITIVES } from "./primitives.generated";
import type { TokenSpan } from "./userTypes";

/** S = scalar, V = vector, A = array. */
export type ShapeClass = "S" | "V" | "A";

export interface Primitive {
  name: string;
  /** Number of arguments; 0 when it varies. */
  arity: number;
  /** Shape class of the leading arguments, as far as sac2c's prf_info.mac records them. */
  arguments: ShapeClass[];
}

const SHAPE_CLASS_NAMES: Record<ShapeClass, string> = { S: "scalar", V: "vector", A: "array" };

/** `_add_SxS_(scalar, scalar)`; `_noteminval_(…)` when the argument count varies. */
export function primitiveSignature(primitive: Primitive): string {
  const hasVariableArity = primitive.arity === 0;
  if (hasVariableArity) {
    return `${primitive.name}(…)`;
  }
  const argumentNames = Array.from({ length: primitive.arity }, (_, index) => {
    const shapeClass = primitive.arguments[index];
    return shapeClass ? SHAPE_CLASS_NAMES[shapeClass] : "any";
  });
  return `${primitive.name}(${argumentNames.join(", ")})`;
}

/**
 * The builtin doc of the prf's family: `_add_SxS_` -> `_add_.md` (the hover lookup), and for
 * families with underscores in their name `_double_as_ulong_S_` -> `_double_as_ulong_.md`.
 */
function primitiveDocumentation(extensionInstallRoot: string, name: string): string | null {
  const familyName = name.replace(/[SVAMx]+_$/, "");
  for (const docName of [name, familyName]) {
    const target = { kind: "builtin" as const, name: docName, summary: "", callForm: "" };
    const documentation = resolveHoverDocumentation("", extensionInstallRoot, target, "");
    if (documentation !== null) {
      return documentation;
    }
  }
  return null;
}

/** The items only depend on the bundled docs, so they are built once. */
let cachedItems: CompletionItem[] | null = null;

export function primitiveCompletionItems(extensionInstallRoot: string): CompletionItem[] {
  cachedItems ??= PRIMITIVES.map((primitive) => {
    const documentation = primitiveDocumentation(extensionInstallRoot, primitive.name);
    return {
      label: primitive.name,
      kind: CompletionItemKind.Function,
      detail: `primitive ${primitiveSignature(primitive)}`,
      documentation: documentation === null ? undefined : { kind: MarkupKind.Markdown, value: documentation },
    };
  });
  return cachedItems;
}

// ---------------------------------------------------------------------------------------------
// Semantic tokens
// ---------------------------------------------------------------------------------------------

const PRIMITIVE_NAMES = new Set(PRIMITIVES.map((primitive) => primitive.name));
/** `_name_` followed by `(`. */
const PRIMITIVE_CALL = /(?<![\w$])_\w+_(?=\s*\()/g;

/** Calls of known prfs in code (`masked` is the text with comments and strings blanked out). */
export function primitiveCallSpans(masked: string): TokenSpan[] {
  return [...masked.matchAll(PRIMITIVE_CALL)]
    .filter((match) => PRIMITIVE_NAMES.has(match[0]))
    .map((match) => ({ offset: match.index, length: match[0].length }));
}
