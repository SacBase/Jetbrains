/**
 * Completion and type hover built on the source model (sourceModel.ts), local variable analysis
 * (variables.ts) and `sac2c -libstat`, which lists the symbols a compiled module exports.
 *
 * Types are best-effort: written types (parameters, declarations, struct fields) are exact; for
 * assignments the type is inferred from literals, struct constructors and the return type of the
 * called function when its overloads agree.
 */
import { execFile } from "child_process";
import * as fs from "fs";
import * as path from "path";
import type { TextDocument } from "vscode-languageserver-textdocument";
import type { CompletionItem, Hover, Position } from "vscode-languageserver/node";
import { CompletionItemKind } from "vscode-languageserver/node";

import { uriToFsPath } from "$util/documentUtils";
import { maskNonCodeText } from "$util/sourceFile";

import {
  discoverStdlibSourceRoots,
  formatSignature,
  installedModules,
  type ModelEntry,
  modelsUnder,
  parseSource,
  type SacFunction,
  type SacSourceModel,
  type SacStruct,
  splitTopLevelCommas,
} from "./sourceModel";
import { searchRoots } from "./modules";
import { providePragmaCompletion } from "./pragmas";
import { primitiveCompletionItems } from "./primitives";
import { BASIC_TYPES, isTypePosition, typeCompletionItems, type UserType, userTypes } from "./userTypes";
import { type Introduction, listLocals, resolveVariable } from "./variables";

export interface IntelligenceContext {
  document: TextDocument;
  workspaceRoots: string[];
  openDocuments: TextDocument[];
  excludedDirNames: Set<string>;
  /** Extra sac2c arguments (-L/-T paths locate the stdlib and its sources). */
  compilerArgs: string[];
  /** sac2c executable for `-libstat`, or null when unavailable. */
  compiler: string | null;
  /** Plugin folder holding the bundled docs (docs/builtins for primitive functions). */
  extensionInstallRoot: string;
  /** Whether the client accepts snippet completion items (`${1:placeholder}`). */
  hasSnippetSupport: boolean;
}

/** Trigger characters that only serve pragma completion (`#`, and arguments after `#pragma`). */
export const PRAGMA_TRIGGER_CHARACTERS = ["#", " ", "(", ","];

const KEYWORDS = [
  "if", "else", "for", "while", "do", "return", "with", "genarray", "modarray", "fold", "foldfix", "propagate",
  "use", "import", "export", "provide", "all", "except", "module", "class", "classtype", "objdef", "typedef",
  "struct", "external", "inline", "specialize", "true", "false", "void",
];

// ---------------------------------------------------------------------------------------------
// Models: current document, workspace, stdlib sources
// ---------------------------------------------------------------------------------------------

export interface Models {
  current: SacSourceModel;
  project: ModelEntry[];
  stdlib: ModelEntry[];
}

export function collectModels(context: IntelligenceContext): Models {
  const openTexts = new Map(context.openDocuments.map((document) => [document.uri, document.getText()]));
  const current = parseSource(context.document.getText());
  const project = modelsUnder(searchRoots(context.workspaceRoots, context.document.uri), context.excludedDirNames, openTexts).filter((entry) => entry.uri !== context.document.uri);
  const stdlibRoots = discoverStdlibSourceRoots(
    [...context.workspaceRoots, path.dirname(uriToFsPath(context.document.uri))],
    context.compilerArgs,
  );
  const stdlib = modelsUnder(stdlibRoots, context.excludedDirNames, new Map());
  return { current, project, stdlib };
}

/** Types the current file can name: its own class and typedefs, and those of the modules it uses. */
export function visibleUserTypes(models: Models): UserType[] {
  return userTypes(models.current, [...models.project, ...models.stdlib]);
}

function allModels(models: Models): SacSourceModel[] {
  return [models.current, ...models.project.map((entry) => entry.model), ...models.stdlib.map((entry) => entry.model)];
}

function findStruct(models: Models, name: string): SacStruct | undefined {
  for (const model of allModels(models)) {
    const found = model.structs.find((struct) => struct.name === name);
    if (found) {
      return found;
    }
  }
  return undefined;
}

function findFunctions(models: Models, name: string): SacFunction[] {
  return allModels(models).flatMap((model) => model.functions.filter((fn) => fn.name === name));
}

// ---------------------------------------------------------------------------------------------
// sac2c -libstat
// ---------------------------------------------------------------------------------------------

const libstatCache = new Map<string, Promise<string[]>>();

/**
 * Symbols exported by a compiled module, via `sac2c -libstat <Module>` (cached per module).
 * Operators are left out; an unknown module yields an empty list.
 */
export function moduleSymbols(compiler: string | null, compilerArgs: string[], module: string): Promise<string[]> {
  return allModuleSymbols(compiler, compilerArgs, module).then((symbols) => symbols.filter((symbol) => /^[A-Za-z_]\w*$/.test(symbol)));
}

/** Like [moduleSymbols], operators (`+`, `==`) included. */
export function allModuleSymbols(compiler: string | null, compilerArgs: string[], module: string): Promise<string[]> {
  if (!compiler) {
    return Promise.resolve([]);
  }
  const key = `${compiler}\u0000${compilerArgs.join("\u0000")}\u0000${module}`;
  let cached = libstatCache.get(key);
  if (!cached) {
    // Only path options matter for finding the library; keep -L/-T (and their values).
    const pathArgs = compilerArgs.flatMap((arg, index) =>
      (arg === "-L" || arg === "-T") && compilerArgs[index + 1] ? [arg, compilerArgs[index + 1]] : [],
    );
    cached = new Promise((resolve) => {
      execFile(compiler, [...pathArgs, "-libstat", module], { timeout: 15_000, maxBuffer: 16 * 1024 * 1024 }, (_error, stdout) => {
        const symbols = new Set<string>();
        for (const match of String(stdout).matchAll(/^Symbol:\s+(\S+)/gm)) {
          symbols.add(match[1]);
        }
        resolve([...symbols].sort());
      });
    });
    libstatCache.set(key, cached);
  }
  return cached;
}

export function clearModuleCache(): void {
  libstatCache.clear();
}

/**
 * Warms the caches completion needs (stdlib/workspace models, `-libstat` of used modules), so the
 * first completion in a file is fast. Called when a document is opened.
 */
export function prewarm(context: IntelligenceContext): void {
  setTimeout(() => {
    try {
      const models = collectModels(context);
      for (const use of models.current.uses) {
        void moduleSymbols(context.compiler, context.compilerArgs, use.module);
      }
    } catch {
      // Best effort only.
    }
  }, 0);
}

// ---------------------------------------------------------------------------------------------
// Type inference
// ---------------------------------------------------------------------------------------------

/** `struct Point[.]` -> "Point" (the struct name of a struct-typed value), else null. */
function structNameOf(type: string | null): string | null {
  const match = type ? /^struct\s+([A-Za-z_]\w*)\s*$/.exec(type.trim()) : null;
  return match ? match[1] : null;
}

function elementType(type: string): string {
  return type.replace(/\[[^\]]*\]\s*$/, "").trim();
}

/**
 * Best-effort type of an expression. [lookupVariable] resolves identifiers to their types.
 */
export function inferExpressionType(expression: string, models: Models, lookupVariable: (name: string) => string | null, depth = 0): string | null {
  const expr = expression.trim().replace(/^\((.*)\)$/s, "$1").trim();
  if (depth > 6 || expr.length === 0) {
    return null;
  }

  if (/^-?\d+$/.test(expr)) return "int";
  if (/^-?\d+[lL]$/.test(expr)) return "long";
  if (/^-?\d+(?:\.\d*)?(?:[eE][-+]?\d+)?[fF]$/.test(expr)) return "float";
  if (/^-?(?:\d+\.\d*|\.\d+|\d+[eE][-+]?\d+)(?:[eE][-+]?\d+)?[dD]?$/.test(expr)) return "double";
  if (/^(?:true|false)$/.test(expr)) return "bool";
  if (/^'(?:\\.|[^'])'$/.test(expr)) return "char";
  if (/^"/.test(expr)) return "char[.]";

  // Casts: `(int) x`
  const cast = /^\(\s*([A-Za-z_]\w*(?:\[[^\]]*\])?)\s*\)\s*\S/.exec(expr);
  if (cast) return cast[1];

  // Array literals: `[1, 2, 3]` -> int[3]
  if (expr.startsWith("[") && expr.endsWith("]")) {
    const elements = splitTopLevelCommas(expr.slice(1, -1));
    const inner = elements.length > 0 ? inferExpressionType(elements[0], models, lookupVariable, depth + 1) : null;
    if (!inner) return null;
    const match = /^(.*?)(?:\[([^\]]*)\])?$/.exec(inner)!;
    return match[2] !== undefined ? `${match[1]}[${elements.length},${match[2]}]` : `${inner}[${elements.length}]`;
  }

  // Struct constructor: `Point{1, 2}`
  const constructor = /^([A-Za-z_]\w*)\s*\{/.exec(expr);
  if (constructor && findStruct(models, constructor[1])) return `struct ${constructor[1]}`;

  // With-loops: the result type follows the operator.
  const withLoop = /\)\s*:\s*(genarray|modarray|fold)\s*\(([\s\S]*)\)\s*$/.exec(expr) ?? /^with\b[\s\S]*:\s*(genarray|modarray|fold)\s*\(([\s\S]*)\)\s*$/.exec(expr);
  if (withLoop) {
    const args = splitTopLevelCommas(withLoop[2]);
    if (withLoop[1] === "modarray" && args[0]) return inferExpressionType(args[0], models, lookupVariable, depth + 1);
    if (withLoop[1] === "genarray") {
      const base = args[1] ? inferExpressionType(args[1], models, lookupVariable, depth + 1) : null;
      return base ? `${elementType(base)}[*]` : null;
    }
    if (withLoop[1] === "fold" && args[1]) return inferExpressionType(args[1], models, lookupVariable, depth + 1);
  }

  // Function calls: `f(x)` -> return type when all overloads with this many arguments agree.
  const call = /^([A-Za-z_]\w*(?:::[A-Za-z_]\w*)?)\s*\(([\s\S]*)\)$/.exec(expr);
  if (call) {
    const name = call[1].replace(/^.*::/, "");
    const arity = splitTopLevelCommas(call[2]).length;
    const candidates = findFunctions(models, name);
    const matching = candidates.filter((fn) => fn.parameters.length === arity);
    const returnTypes = new Set((matching.length > 0 ? matching : candidates).map((fn) => fn.returnType));
    return returnTypes.size === 1 ? [...returnTypes][0] : null;
  }

  // Field access: `p.x`, `a.inner.v`
  const access = /^([A-Za-z_]\w*)((?:\.[A-Za-z_]\w*)+)$/.exec(expr);
  if (access) {
    let type = lookupVariable(access[1]);
    for (const field of access[2].slice(1).split(".")) {
      const structName = structNameOf(type);
      const struct = structName ? findStruct(models, structName) : undefined;
      type = struct?.fields.find((candidate) => candidate.name === field)?.type ?? null;
    }
    return type;
  }

  // Selection `a[iv]` on a known-typed array -> element type (shape unknown).
  const selection = /^([A-Za-z_]\w*)\s*\[[^\]]*\]$/.exec(expr);
  if (selection) {
    const type = lookupVariable(selection[1]);
    return type ? elementType(type) : null;
  }

  if (/^[A-Za-z_]\w*$/.test(expr)) return lookupVariable(expr);

  return null;
}

/**
 * Type of a variable from its introduction (written type, generator index, or inferred).
 */
function typeOfIntroduction(introduction: Introduction, models: Models, lookupVariable: (name: string) => string | null): { type: string | null; how: string } {
  switch (introduction.kind) {
    case "parameter":
      return { type: introduction.declaredType ?? null, how: "parameter" };
    case "declaration":
      return { type: introduction.declaredType ?? null, how: "declared" };
    case "generator":
    case "comprehension":
      return { type: introduction.vectorIndex ? "int[.]" : "int", how: introduction.kind === "generator" ? "with-loop index" : "comprehension index" };
    case "assignment":
      return {
        type: introduction.expression ? inferExpressionType(introduction.expression, models, lookupVariable) : null,
        how: "inferred",
      };
  }
}

export function variableTypeResolver(document: TextDocument, models: Models, offset: number): (name: string) => string | null {
  const locals = listLocals(document, offset + 1);
  const visiting = new Set<string>();
  const resolve = (name: string): string | null => {
    const introduction = locals.get(name);
    if (introduction) {
      if (visiting.has(name)) return null;
      visiting.add(name);
      try {
        return typeOfIntroduction(introduction, models, resolve).type;
      } finally {
        visiting.delete(name);
      }
    }
    const object = allModels(models).flatMap((model) => model.objects).find((candidate) => candidate.name === name);
    return object?.type ?? null;
  };
  return resolve;
}

// ---------------------------------------------------------------------------------------------
// Hover
// ---------------------------------------------------------------------------------------------

/**
 * Hover for a local variable or parameter: its type and where it comes from.
 */
export function provideVariableHover(context: IntelligenceContext, position: Position, name: string, range: Hover["range"]): Hover | null {
  const introduction = resolveVariable(context.document, position, name);
  if (!introduction) {
    return null;
  }

  const models = collectModels(context);
  const resolve = variableTypeResolver(context.document, models, introduction.offset);
  const { type, how } = typeOfIntroduction(introduction, models, resolve);
  const line = context.document.positionAt(introduction.offset).line + 1;

  const lines = ["```sac", `${type ?? "?"} ${name}`, "```", ""];
  if (introduction.kind === "assignment" && introduction.expression) {
    const shown = introduction.expression.length > 80 ? `${introduction.expression.slice(0, 77)}...` : introduction.expression;
    lines.push(type ? `Inferred from \`${shown.replace(/\s+/g, " ")}\` (line ${line}).` : `Type not inferred; defined as \`${shown.replace(/\s+/g, " ")}\` (line ${line}).`);
  } else {
    lines.push(`${how[0].toUpperCase()}${how.slice(1)} (line ${line}).`);
  }

  const structName = structNameOf(type);
  const struct = structName ? findStruct(models, structName) : undefined;
  if (struct && struct.fields.length > 0) {
    lines.push("", `Fields: ${struct.fields.map((field) => `\`${field.type} ${field.name}\``).join(", ")}`);
  }

  return { contents: { kind: "markdown", value: lines.join("\n") }, range };
}

// ---------------------------------------------------------------------------------------------
// Completion
// ---------------------------------------------------------------------------------------------

function functionItems(functions: SacFunction[], source: string): CompletionItem[] {
  const byName = new Map<string, SacFunction[]>();
  for (const fn of functions) {
    byName.set(fn.name, [...(byName.get(fn.name) ?? []), fn]);
  }
  return [...byName.entries()].map(([name, overloads]) => ({
    label: name,
    kind: CompletionItemKind.Function,
    detail: overloads.length === 1 ? formatSignature(overloads[0]) : `${overloads.length} overloads (${source})`,
    documentation: overloads.length > 1 ? overloads.map(formatSignature).join("\n") : undefined,
  }));
}

function modelItems(model: SacSourceModel, source: string): CompletionItem[] {
  const classItems = model.isClass && model.module ? [{ label: model.module, kind: CompletionItemKind.Class, detail: `class ${model.module}` }] : [];
  return [
    ...classItems,
    ...functionItems(model.functions, source),
    ...model.structs.map((struct) => ({ label: struct.name, kind: CompletionItemKind.Struct, detail: `struct ${struct.name}` })),
    ...model.typedefs.map((typedef) => ({ label: typedef.name, kind: CompletionItemKind.TypeParameter, detail: `typedef ${typedef.definition}`.trim() })),
    ...model.objects.map((object) => ({ label: object.name, kind: CompletionItemKind.Variable, detail: `objdef ${object.type}` })),
  ];
}

/** Adds items, keeping the first item per label. */
function addItems(target: Map<string, CompletionItem>, items: CompletionItem[], sortGroup: number): void {
  for (const item of items) {
    if (!target.has(item.label)) {
      target.set(item.label, { ...item, sortText: `${sortGroup}_${item.label}` });
    }
  }
}

/** Known module names: compiled modules sac2c can find, plus `module X;` in the workspace and stdlib sources. */
function knownModules(models: Models, compilerArgs: string[]): string[] {
  const names = new Set<string>(installedModules(compilerArgs));
  for (const entry of [...models.project, ...models.stdlib]) {
    if (entry.model.module) names.add(entry.model.module);
  }
  for (const entry of models.stdlib) {
    // Stdlib modules are named after their file (`Array.sac` defines `module Array`).
    names.add(path.basename(entry.filePath, ".sac"));
  }
  return [...names].sort();
}

/** Modules a module file imports whole (`import M: all;`); given a path or the text itself. */
function reexportedModules(fileOrText: string): string[] {
  let text = fileOrText;
  if (!fileOrText.includes("\n")) {
    try {
      text = fs.readFileSync(fileOrText, "utf8");
    } catch {
      return [];
    }
  }
  return [...maskNonCodeText(text).matchAll(/^[ \t]*import\s+([A-Za-z_]\w*)\s*:\s*all\b/gm)].map((match) => match[1]);
}

export async function provideCompletion(context: IntelligenceContext, position: Position, triggerCharacter?: string): Promise<CompletionItem[]> {
  const text = context.document.getText();
  const offset = context.document.offsetAt(position);
  const masked = maskNonCodeText(text);
  const lineStart = text.lastIndexOf("\n", offset - 1) + 1;
  const linePrefix = masked.slice(lineStart, offset);
  const models = collectModels(context);
  const items = new Map<string, CompletionItem>();

  // 0a. `#pragma effect A, B` -> global objects (objdef) from this file, the project and the Stdlib.
  if (/^\s*#\s*pragma\s+effect\b[^\n]*$/.test(text.slice(lineStart, offset))) {
    const ownModule = models.current.module;
    const sources: { model: SacSourceModel; label: string }[] = [
      { model: models.current, label: "this file" },
      ...[...models.project, ...models.stdlib].map((entry) => ({ model: entry.model, label: path.basename(entry.filePath) })),
    ];
    for (const { model, label } of sources) {
      for (const object of model.objects) {
        const detail = `objdef ${object.type}${model.module ? ` (${model.module})` : ` (${label})`}`;
        addItems(items, [{ label: object.name, kind: CompletionItemKind.Variable, detail }], model === models.current ? 0 : 1);
        if (model.module && model.module !== ownModule) {
          addItems(items, [{ label: `${model.module}::${object.name}`, kind: CompletionItemKind.Variable, detail }], 2);
        }
      }
    }
    return [...items.values()];
  }

  // 0b. `#`, `#pragma name`, `#pragma wlcomp …` -> pragmas allowed here and their arguments.
  const pragmaItems = providePragmaCompletion({
    text,
    masked,
    offset,
    positionAt: (at) => context.document.positionAt(at),
    hasSnippets: context.hasSnippetSupport,
  });
  if (pragmaItems !== null) {
    return pragmaItems;
  }
  // 0c. Return and parameter types of a function header: user types first, then basic types.
  if (isTypePosition(masked, offset)) {
    return typeCompletionItems(visibleUserTypes(models));
  }

  const isPragmaTrigger = triggerCharacter !== undefined && PRAGMA_TRIGGER_CHARACTERS.includes(triggerCharacter);
  if (isPragmaTrigger) {
    return [];
  }

  // 0. After `Module::` -> the symbols that module exports (compiled module), else the functions in its sources.
  const qualified = /([A-Za-z_]\w*)\s*::\s*([A-Za-z_]\w*)?$/.exec(linePrefix);
  if (qualified) {
    const module = qualified[1];
    let symbols = await moduleSymbols(context.compiler, context.compilerArgs, module);
    // The module's own sources, plus modules it re-exports through `import M: all` (Array -> ArrayBasics, ...).
    const entries = [...models.project, ...models.stdlib];
    const sources: ModelEntry[] = [];
    const visited = new Set<string>();
    const visit = (name: string, depth: number): void => {
      if (visited.has(name) || depth > 4) return;
      visited.add(name);
      for (const entry of entries.filter((candidate) => candidate.model.module === name)) {
        sources.push(entry);
        const text = entry.uri === context.document.uri ? context.document.getText() : null;
        for (const reexport of reexportedModules(text ?? entry.filePath)) visit(reexport, depth + 1);
      }
    };
    visit(module, 0);
    if (symbols.length === 0) {
      symbols = [...new Set(sources.flatMap((entry) => entry.model.functions.map((fn) => fn.name)))].filter((name) => /^[A-Za-z_]\w*$/.test(name)).sort();
    }
    const signatures = new Map<string, SacFunction[]>();
    for (const fn of sources.flatMap((entry) => entry.model.functions)) {
      signatures.set(fn.name, [...(signatures.get(fn.name) ?? []), fn]);
    }
    return symbols.map((symbol) => {
      const overloads = signatures.get(symbol) ?? [];
      return {
        label: symbol,
        kind: CompletionItemKind.Function,
        detail: overloads.length === 1 ? formatSignature(overloads[0]) : overloads.length > 1 ? `${overloads.length} overloads (${module})` : module,
        documentation: overloads.length > 1 ? overloads.map(formatSignature).join("\n") : undefined,
      };
    });
  }

  // 1. Struct fields after a dot: `p.` / `a.inner.`
  const access = /([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)\.([A-Za-z_]\w*)?$/.exec(linePrefix);
  if (access) {
    const resolve = variableTypeResolver(context.document, models, offset);
    const type = inferExpressionType(access[1], models, resolve);
    const structName = structNameOf(type);
    const struct = structName ? findStruct(models, structName) : undefined;
    if (struct) {
      return struct.fields.map((field) => ({ label: field.name, kind: CompletionItemKind.Field, detail: field.type }));
    }
    return [];
  }

  // 2. Inside `use|import|export|provide Module: { ... }` -> that module's symbols.
  const statementStart = Math.max(masked.lastIndexOf(";", offset - 1), masked.lastIndexOf("}", offset - 1)) + 1;
  const statement = masked.slice(statementStart, offset);
  const moduleList = /^\s*(use|import|export|provide)\s+(?:([A-Za-z_]\w*)\s*:\s*)?(?:all\s+except\s*)?\{[^}]*$/.exec(statement);
  if (moduleList) {
    const ownModule = moduleList[1] === "export" || moduleList[1] === "provide";
    if (ownModule) {
      addItems(items, modelItems(models.current, "this module"), 0);
    } else if (moduleList[2]) {
      const symbols = await moduleSymbols(context.compiler, context.compilerArgs, moduleList[2]);
      addItems(items, symbols.map((symbol) => ({ label: symbol, kind: CompletionItemKind.Function, detail: moduleList[2] })), 0);
    }
    return [...items.values()];
  }

  // 3. Module name after `use` / `import`.
  if (/^\s*(?:use|import)\s+[A-Za-z_]*$/.test(statement)) {
    return knownModules(models, context.compilerArgs).map((module) => ({ label: module, kind: CompletionItemKind.Module }));
  }

  // 4. A word starting with `_` -> primitive functions (`_add_SxS_`) first; they are left out otherwise.
  const isTypingPrimitive = /(?:^|[^\w])_\w*$/.test(linePrefix);
  if (isTypingPrimitive) {
    addItems(items, primitiveCompletionItems(context.extensionInstallRoot), 0);
  }

  // 5. Everything else: locals, this file, used modules, project, stdlib sources, keywords, types.
  for (const [name, introduction] of listLocals(context.document, offset)) {
    const resolve = variableTypeResolver(context.document, models, introduction.offset);
    const { type } = typeOfIntroduction(introduction, models, resolve);
    addItems(items, [{ label: name, kind: CompletionItemKind.Variable, detail: type ?? introduction.kind }], 0);
  }
  addItems(items, modelItems(models.current, "this file"), 1);

  for (const use of models.current.uses) {
    const symbols = use.all ? await moduleSymbols(context.compiler, context.compilerArgs, use.module) : use.symbols;
    addItems(items, symbols.map((symbol) => ({ label: symbol, kind: CompletionItemKind.Function, detail: use.module })), 2);
  }

  for (const entry of models.project) {
    addItems(items, modelItems(entry.model, path.basename(entry.filePath)), 3);
  }
  addItems(items, KEYWORDS.map((keyword) => ({ label: keyword, kind: CompletionItemKind.Keyword })), 4);
  addItems(items, BASIC_TYPES.map((type) => ({ label: type, kind: CompletionItemKind.TypeParameter, detail: "basic type" })), 4);

  // Stdlib structs/typedefs/objects only (its functions arrive through `use` above).
  for (const entry of models.stdlib) {
    addItems(
      items,
      modelItems({ ...entry.model, functions: [] }, path.basename(entry.filePath)),
      5,
    );
  }

  return [...items.values()];
}
