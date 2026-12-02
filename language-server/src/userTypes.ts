/**
 * User-defined types: the class a file declares (`class Mooi;` defines the type `Mooi`) and its
 * typedefs, plus those of the modules and classes it uses or imports.
 *
 * They are completed in type positions (return types and parameter types of a function header),
 * together with the basic types, and colored as "Class / user type" through semantic tokens of
 * type `type`.
 */
import type { CompletionItem } from "vscode-languageserver/node";
import { CompletionItemKind } from "vscode-languageserver/node";

import type { ModelEntry, SacSourceModel } from "./sourceModel";

export interface UserType {
  name: string;
  /** `class Mooi`, `typedef int[3] vec` (`from Geo` when imported). */
  detail: string;
  isImported: boolean;
}

/** Basic types in the order they are offered: the common ones first. */
export const BASIC_TYPES = [
  "int", "float", "double", "bool", "char", "byte", "short", "long", "longlong",
  "ubyte", "ushort", "uint", "ulong", "ulonglong",
];

function ownTypes(model: SacSourceModel, suffix: string): Omit<UserType, "isImported">[] {
  const types = model.typedefs.map((typedef) => ({ name: typedef.name, detail: `typedef ${typedef.definition}`.trim() + suffix }));
  const isClassFile = model.isClass && model.module !== undefined;
  if (isClassFile) {
    types.unshift({ name: model.module!, detail: `class ${model.module}${suffix}` });
  }
  return types;
}

/** Types of the current file first, then those of the modules it uses or imports (by their sources). */
export function userTypes(current: SacSourceModel, sources: ModelEntry[]): UserType[] {
  const types = new Map<string, UserType>();
  for (const type of ownTypes(current, "")) {
    types.set(type.name, { ...type, isImported: false });
  }
  for (const use of current.uses) {
    const moduleSources = sources.filter((entry) => entry.model.module === use.module);
    for (const entry of moduleSources) {
      for (const type of ownTypes(entry.model, ` (${use.module})`)) {
        const isListed = use.all || use.symbols.includes(type.name);
        const isKnown = types.has(type.name);
        if (isListed && !isKnown) {
          types.set(type.name, { ...type, isImported: true });
        }
      }
    }
  }
  return [...types.values()];
}

// ---------------------------------------------------------------------------------------------
// Type positions
// ---------------------------------------------------------------------------------------------

const TYPE = String.raw`[A-Za-z_]\w*(?:::[A-Za-z_]\w*)?(?:\s*\[[^\]]*\])?`;
const ATTRIBUTES = String.raw`(?:(?:inline|noinline|specialize|thread|external)\s+)*`;
const FUNCTION_NAME = String.raw`(?:[A-Za-z_]\w*|[+\-*/=<>&|!%^~]+)`;
/** `int, Mo` : the next return type after a comma. */
const NEXT_RETURN_TYPE = new RegExp(String.raw`^\s*${ATTRIBUTES}(?:${TYPE}\s*,\s*)+[A-Za-z_]?\w*$`);
/**
 * `int, Mooi foo(int a, M` : everything up to the parameter list (the parameters are checked apart).
 * The comma between return types may still be missing (`int Mooi foo(`).
 */
const HEADER_UP_TO_PARAMETERS = new RegExp(String.raw`^\s*${ATTRIBUTES}${TYPE}(?:\s*,?\s*${TYPE})*\s+${FUNCTION_NAME}\s*\(`);
/** The parameter being typed is still at its type: `M`, or nothing yet. */
const PARAMETER_TYPE_START = /^\s*[A-Za-z_]?\w*$/;

function count(text: string, char: string): number {
  return text.split(char).length - 1;
}

/** The top-level declaration being typed at `offset`, or null inside a function body. */
function topLevelStatement(masked: string, offset: number): string | null {
  const before = masked.slice(0, offset);
  const isInsideBody = count(before, "{") > count(before, "}");
  if (isInsideBody) {
    return null;
  }
  const statementStart = Math.max(before.lastIndexOf(";"), before.lastIndexOf("}")) + 1;
  // Preprocessor lines (`#pragma`, `#include`) end without a semicolon.
  return before
    .slice(statementStart)
    .split("\n")
    .filter((line) => !line.trimStart().startsWith("#"))
    .join("\n");
}

/**
 * Whether `offset` is where a type goes in a top-level function header: a return type after a
 * comma (`int, |`) or a parameter type right after `(` or `,` (`int f(|`, `int f(int a, M|`).
 * `masked` is the text with comments and strings blanked out.
 */
export function isTypePosition(masked: string, offset: number): boolean {
  const statement = topLevelStatement(masked, offset);
  if (statement === null) {
    return false;
  }
  if (NEXT_RETURN_TYPE.test(statement)) {
    return true;
  }
  const header = HEADER_UP_TO_PARAMETERS.exec(statement);
  if (!header) {
    return false;
  }
  const parameters = statement.slice(header[0].length);
  const isInsideBracketsOrParens = count(parameters, "[") > count(parameters, "]") || parameters.includes("(") || parameters.includes(")");
  if (isInsideBracketsOrParens) {
    return false;
  }
  const currentParameter = parameters.slice(parameters.lastIndexOf(",") + 1);
  return PARAMETER_TYPE_START.test(currentParameter);
}

/** User types of this file, then imported ones, then the basic types (int first). */
export function typeCompletionItems(types: UserType[]): CompletionItem[] {
  const userItems = types.map((type) => ({
    label: type.name,
    kind: CompletionItemKind.Class,
    detail: type.detail,
    sortText: `${type.isImported ? 1 : 0}_${type.name}`,
  }));
  const userTypeNames = new Set(types.map((type) => type.name));
  const basicItems = BASIC_TYPES.filter((name) => !userTypeNames.has(name)).map((name, index) => ({
    label: name,
    kind: CompletionItemKind.TypeParameter,
    detail: "basic type",
    sortText: `2_${String(index).padStart(2, "0")}`,
  }));
  return [...userItems, ...basicItems];
}

// ---------------------------------------------------------------------------------------------
// Semantic tokens
// ---------------------------------------------------------------------------------------------

export interface TokenSpan {
  offset: number;
  length: number;
}

/** Uses of the user type names in code (masked text); calls of a same-named function are left out. */
export function userTypeSpans(masked: string, types: UserType[]): TokenSpan[] {
  // `classtype int;` makes a class of a basic type; only the class name itself is a user type.
  const names = types.map((type) => type.name).filter((name) => !BASIC_TYPES.includes(name));
  if (!names.length) {
    return [];
  }
  const pattern = new RegExp(String.raw`(?<![\w$.])(?:${names.join("|")})(?!\w)(?!\s*\()`, "g");
  return [...masked.matchAll(pattern)].map((match) => ({ offset: match.index, length: match[0].length }));
}
