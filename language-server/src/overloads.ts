/**
 * Hover on a function call: the doc comments of the overloads the call can resolve to.
 *
 * Candidates come from the current file, the workspace and the stdlib sources (.sac and .xsac).
 * Overloads are ruled out cheaply and conservatively: by the number of arguments, and by argument
 * types when they are known, following the SaC subtype hierarchy (`int` and `int[3]` are
 * `int[*]`, `int[3]` is `int[.]` is `int[+]`) and type patterns (`int[n,n]`, `int[d:shp]`,
 * `int[3:shp]`). An overload is only dropped when the call definitely cannot match it.
 */
import * as fs from "fs";
import * as path from "path";
import { pathToFileURL } from "url";
import type { Hover, Position } from "vscode-languageserver/node";

import { getSymbolAtPosition } from "$lsp-server/methods/textDocument/navigation/symbol";
import { uriToFsPath } from "$util/documentUtils";
import { maskNonCodeText } from "$util/sourceFile";

import { collectModels, inferExpressionType, type IntelligenceContext, variableTypeResolver } from "./intelligence";
import { importStatements, moduleIndex, reachableModules } from "./imports";
import { cleanComment, sacSourceFiles, searchRoots } from "./modules";
import { discoverStdlibSourceRoots, formatSignature, parseSource, type SacFunction, type SacSourceModel, splitTopLevelCommas } from "./sourceModel";
import { isCallSite } from "./variables";

// ---------------------------------------------------------------------------------------------
// Types and type patterns
// ---------------------------------------------------------------------------------------------

const BASIC_TYPES = new Set([
  "int", "double", "float", "bool", "char", "byte", "short", "long", "longlong", "ubyte", "ushort", "uint", "ulong", "ulonglong",
]);

/** One entry of a shape: a single axis (`.`, `3`, `n`) or a run of axes (`*`, `+`, `3:shp`, `d:shp`). */
type Feature =
  | { kind: "axis"; extent: number | null; variable: string | null }
  | { kind: "axes"; min: number; max: number };

export interface ParsedType {
  /** Element type (`int`, `struct Point`, a typedef name). */
  base: string;
  features: Feature[];
}

function parseFeature(text: string): Feature | null {
  const feature = text.trim();
  if (feature === ".") return { kind: "axis", extent: null, variable: null };
  if (/^\d+$/.test(feature)) return { kind: "axis", extent: Number(feature), variable: null };
  if (/^[A-Za-z_]\w*$/.test(feature)) return { kind: "axis", extent: null, variable: feature };
  if (feature === "*") return { kind: "axes", min: 0, max: Infinity };
  if (feature === "+") return { kind: "axes", min: 1, max: Infinity };
  const slice = /^(\d+|[A-Za-z_]\w*)\s*:\s*[A-Za-z_]\w*$/.exec(feature);
  if (slice) {
    return /^\d+$/.test(slice[1]) ? { kind: "axes", min: Number(slice[1]), max: Number(slice[1]) } : { kind: "axes", min: 0, max: Infinity };
  }
  return null;
}

/** `int[n,.]`, `double[*]`, `struct Point`, `int` -> element type and shape features; null when unparseable. */
export function parseType(text: string): ParsedType | null {
  const match = /^\s*((?:struct\s+)?[A-Za-z_][\w:]*)\s*(?:\[([^\]]*)\])?\s*$/.exec(text);
  if (!match) {
    return null;
  }
  const base = match[1].replace(/\s+/g, " ");
  if (match[2] === undefined) {
    return { base, features: [] };
  }
  const features = match[2].trim() === "" ? [] : match[2].split(",").map(parseFeature);
  return features.every((feature) => feature !== null) ? { base, features: features as Feature[] } : null;
}

function rankRange(type: ParsedType): [number, number] {
  return type.features.reduce<[number, number]>(
    ([min, max], feature) => (feature.kind === "axis" ? [min + 1, max + 1] : [min + feature.min, max + feature.max]),
    [0, 0],
  );
}

/**
 * False only when a value of type [argument] can never be passed where [parameter] is expected.
 * [bindings] collects the extents bound to single-axis variables (`n` in `int[n,n]`) across the
 * parameters of one overload.
 */
export function couldMatch(argument: ParsedType, parameter: ParsedType, bindings: Map<string, number>): boolean {
  const argumentBase = argument.base.replace(/^.*::/, "");
  const parameterBase = parameter.base.replace(/^.*::/, "");
  const argumentKnown = BASIC_TYPES.has(argumentBase) || argumentBase.startsWith("struct ");
  const parameterKnown = BASIC_TYPES.has(parameterBase) || parameterBase.startsWith("struct ");
  if (argumentKnown && parameterKnown && argumentBase !== parameterBase) {
    return false;
  }

  const [argumentMin, argumentMax] = rankRange(argument);
  const [parameterMin, parameterMax] = rankRange(parameter);
  if (argumentMax < parameterMin || parameterMax < argumentMin) {
    return false;
  }

  // Axis by axis, when both shapes are written out axis by axis (same rank).
  const allAxes = (type: ParsedType) => type.features.every((feature) => feature.kind === "axis");
  if (allAxes(argument) && allAxes(parameter) && argument.features.length === parameter.features.length) {
    for (let index = 0; index < argument.features.length; index += 1) {
      const given = argument.features[index] as Extract<Feature, { kind: "axis" }>;
      const expected = parameter.features[index] as Extract<Feature, { kind: "axis" }>;
      if (given.extent === null) continue;
      if (expected.extent !== null && expected.extent !== given.extent) return false;
      if (expected.variable) {
        const bound = bindings.get(expected.variable);
        if (bound !== undefined && bound !== given.extent) return false;
        bindings.set(expected.variable, given.extent);
      }
    }
  }
  return true;
}

// ---------------------------------------------------------------------------------------------
// Candidates
// ---------------------------------------------------------------------------------------------

interface SourceFile {
  uri: string;
  filePath: string;
  text: string;
  model: SacSourceModel;
}

const fileCache = new Map<string, { mtimeMs: number; file: SourceFile }>();

function sourceFile(filePath: string): SourceFile | null {
  try {
    const stat = fs.statSync(filePath);
    const cached = fileCache.get(filePath);
    if (cached && cached.mtimeMs === stat.mtimeMs) {
      return cached.file;
    }
    const text = fs.readFileSync(filePath, "utf8");
    const file = { uri: pathToFileURL(filePath).toString(), filePath, text, model: parseSource(text) };
    fileCache.set(filePath, { mtimeMs: stat.mtimeMs, file });
    return file;
  } catch {
    fileCache.delete(filePath);
    return null;
  }
}

export interface Candidate {
  fn: SacFunction;
  file: SourceFile;
  doc: string | null;
  current: boolean;
  imported: boolean;
}

/**
 * The comment directly above a definition (block comment or a run of `//` lines), skipping the
 * header lines before the name (`inline`, the return type) and blank lines.
 */
export function docCommentBefore(text: string, nameOffset: number): string | null {
  const lines = text.slice(0, nameOffset).split("\n");
  lines.pop(); // the line with the name
  let index = lines.length - 1;
  // Header lines without code endings belong to the signature (`inline`, `int[d:shp,d]`).
  while (index >= 0 && lines[index].trim() !== "" && !/[;{}]\s*$|\*\/\s*$|^\s*(?:\/\/|#)/.test(lines[index])) {
    index -= 1;
  }
  while (index >= 0 && lines[index].trim() === "") {
    index -= 1;
  }
  if (index < 0) {
    return null;
  }
  if (/\*\/\s*$/.test(lines[index])) {
    const end = lines.slice(0, index + 1).join("\n").length;
    const start = text.lastIndexOf("/*", end);
    const lineStart = text.lastIndexOf("\n", start - 1) + 1;
    if (start < 0 || text.slice(lineStart, start).trim() !== "") {
      return null; // a comment trailing code
    }
    const cleaned = cleanComment(text.slice(start, end).trim());
    return cleaned.length > 0 ? cleaned : null;
  }
  const commentLines: string[] = [];
  while (index >= 0 && /^\s*\/\//.test(lines[index])) {
    commentLines.unshift(lines[index]);
    index -= 1;
  }
  const cleaned = commentLines.length > 0 ? cleanComment(commentLines.join("\n")) : "";
  return cleaned.length > 0 && !/^\s*sac2c\s*:/.test(cleaned) ? cleaned : null;
}

export function collectCandidates(context: IntelligenceContext, name: string, module: string | null): Candidate[] {
  const currentText = context.document.getText();
  const currentPath = path.resolve(uriToFsPath(context.document.uri));
  const current: SourceFile = { uri: context.document.uri, filePath: currentPath, text: currentText, model: parseSource(currentText) };
  const usedModules = new Set(current.model.uses.map((use) => use.module));
  const openTexts = new Map(context.openDocuments.map((document) => [path.resolve(uriToFsPath(document.uri)), document]));

  const stdlibRoots = discoverStdlibSourceRoots([...context.workspaceRoots, path.dirname(currentPath)], context.compilerArgs);
  const files: SourceFile[] = [current];
  const seen = new Set([currentPath]);
  for (const root of [...searchRoots(context.workspaceRoots, context.document.uri), ...stdlibRoots]) {
    for (const filePath of sacSourceFiles(root, context.excludedDirNames)) {
      const real = path.resolve(filePath);
      if (seen.has(real)) continue;
      seen.add(real);
      const open = openTexts.get(real);
      const file = open
        ? { uri: open.uri, filePath: real, text: open.getText(), model: parseSource(open.getText()) }
        : sourceFile(real);
      if (file && file.text.includes(name)) files.push(file);
    }
  }

  const candidates: Candidate[] = [];
  for (const file of files) {
    if (module && file !== current && file.model.module !== module) continue;
    for (const fn of file.model.functions) {
      if (fn.name !== name) continue;
      candidates.push({
        fn,
        file,
        doc: docCommentBefore(file.text, fn.offset),
        current: file === current,
        imported: file === current || (file.model.module !== undefined && usedModules.has(file.model.module)),
      });
    }
  }
  return candidates;
}

// ---------------------------------------------------------------------------------------------
// Hover
// ---------------------------------------------------------------------------------------------

/** Argument expressions of the call whose name ends at [nameEnd], or null. */
function callArguments(masked: string, text: string, nameEnd: number): string[] | null {
  const open = masked.indexOf("(", nameEnd);
  if (open < 0 || masked.slice(nameEnd, open).trim() !== "") return null;
  let depth = 0;
  for (let index = open; index < masked.length; index += 1) {
    const char = masked[index];
    if (char === "(" || char === "[" || char === "{") depth += 1;
    else if (char === ")" || char === "]" || char === "}") {
      depth -= 1;
      if (depth === 0) {
        return splitTopLevelCommas(text.slice(open + 1, index));
      }
    }
  }
  return null;
}

/** Doxygen-style tags as Markdown; the `@fn` line repeats the signature and is dropped. */
function formatDoc(doc: string): string {
  return doc
    .split("\n")
    .filter((line) => !/^\s*[@\\]fn\b/.test(line))
    .map((line) =>
      line
        .replace(/^\s*[@\\]brief\s+/, "")
        .replace(/^\s*[@\\]param\s+(\S+)\s*/, "**Parameter** `$1`: ")
        .replace(/^\s*[@\\]returns?\s+/, "**Returns** "),
    )
    .join("\n")
    .replace(/^\s*\n+/, "")
    .replace(/\n/g, "  \n");
}

/**
 * Rules out overloads a call cannot reach: by argument count, then by argument types where they
 * can be inferred. [nameStart] / [nameEnd] are the offsets of the called name.
 */
export function filterByCall(
  context: IntelligenceContext,
  nameStart: number,
  nameEnd: number,
  candidates: Candidate[],
): { args: string[]; byArity: Candidate[]; byType: Candidate[] } {
  const document = context.document;
  const text = document.getText();
  const args = callArguments(maskNonCodeText(text), text, nameEnd) ?? [];
  const models = collectModels(context);
  const resolve = variableTypeResolver(document, models, nameStart);
  const argumentTypes = args.map((arg) => {
    const inferred = inferExpressionType(arg, models, resolve);
    return inferred ? parseType(inferred) : null;
  });
  const byArity = candidates.filter((candidate) => candidate.fn.parameters.length === args.length);
  const byType = byArity.filter((candidate) => {
    const bindings = new Map<string, number>();
    return candidate.fn.parameters.every((parameter, index) => {
      const argument = argumentTypes[index];
      const expected = parseType(parameter.type);
      return !argument || !expected || couldMatch(argument, expected, bindings);
    });
  });
  return { args, byArity, byType };
}

export function provideFunctionHover(context: IntelligenceContext, position: Position): Hover | null {
  const document = context.document;
  const symbol = getSymbolAtPosition(document, position);
  if (!symbol) return null;
  const text = document.getText();
  const nameStart = document.offsetAt({ line: position.line, character: symbol.start });
  const nameEnd = document.offsetAt({ line: position.line, character: symbol.end });
  if (!isCallSite(text, nameEnd)) return null;

  const masked = maskNonCodeText(text);
  const qualifier = /([A-Za-z_]\w*)\s*::\s*$/.exec(masked.slice(Math.max(0, nameStart - 64), nameStart));
  // Only overloads the file can reach through its imports (and its own); all when none is
  // reachable. `M::f` reaches M and what M passes on.
  const statements = qualifier
    ? [{ keyword: "use" as const, module: qualifier[1], all: true, symbols: [], except: [], start: 0, end: 0, symbolOffsets: [] }]
    : importStatements(text);
  const reachable = reachableModules(statements, symbol.name, moduleIndex(context));
  const found = collectCandidates(context, symbol.name, null).filter((candidate) => !qualifier || (candidate.file.model.module !== undefined && reachable.has(candidate.file.model.module)));
  if (found.length === 0) return null;
  const visible = found.filter((candidate) => candidate.current || (candidate.file.model.module !== undefined && reachable.has(candidate.file.model.module)));
  const candidates = visible.length > 0 ? visible : found;
  const notImported = found.length - candidates.length;

  const { args, byArity, byType } = filterByCall(context, nameStart, nameEnd, candidates);
  const shown = byType.length > 0 ? byType : byArity.length > 0 ? byArity : candidates;
  const ruledOut = candidates.length - shown.length;

  // Current file first, then documented overloads, then those from used / imported modules.
  const ordered = shown
    .map((candidate, index) => ({ candidate, index }))
    .sort((left, right) =>
      Number(!left.candidate.current) - Number(!right.candidate.current) ||
      Number(!left.candidate.doc) - Number(!right.candidate.doc) ||
      Number(!left.candidate.imported) - Number(!right.candidate.imported) ||
      left.index - right.index)
    .map((entry) => entry.candidate);

  const roots = [...searchRoots(context.workspaceRoots, context.document.uri), ...discoverStdlibSourceRoots(context.workspaceRoots, context.compilerArgs).map((root) => path.dirname(root))];
  const where = (candidate: Candidate): string => {
    const line = candidate.file.text.slice(0, candidate.fn.offset).split("\n").length;
    if (candidate.current) return `line ${line}`;
    const relative = roots.map((root) => path.relative(root, candidate.file.filePath)).find((rel) => !rel.startsWith("..") && !path.isAbsolute(rel));
    const module = candidate.file.model.module ? `\`${candidate.file.model.module}\` · ` : "";
    return `${module}\`${relative ?? candidate.file.filePath}:${line}\``;
  };
  const section = (candidate: Candidate): string => {
    const lines = ["```sac", formatSignature(candidate.fn), "```"];
    if (candidate.doc) lines.push("", formatDoc(candidate.doc));
    lines.push("", where(candidate));
    return lines.join("\n");
  };

  const header: string[] = [];
  const plural = (count: number, word: string) => `${count} ${word}${count === 1 ? "" : "s"}`;
  if (byArity.length === 0) {
    header.push(`_No overload of \`${symbol.name}\` takes ${plural(args.length, "argument")}; showing all ${candidates.length}._`, "");
  } else if (byType.length === 0) {
    header.push(`_No overload of \`${symbol.name}\` fits these argument types; showing the ${plural(byArity.length, "overload")} with ${plural(args.length, "argument")}._`, "");
  } else if (ordered.length > 1) {
    const notes = [ruledOut > 0 ? `${ruledOut} ruled out` : "", notImported > 0 ? `${notImported} not imported` : ""].filter((note) => note);
    header.push(`**${ordered.length} overloads of \`${symbol.name}\` can match this call**${notes.length > 0 ? ` (${notes.join(", ")})` : ""}`, "");
  }
  return {
    contents: { kind: "markdown", value: [...header, ordered.map(section).join("\n\n---\n\n")].join("\n") },
    range: { start: document.positionAt(nameStart), end: document.positionAt(nameEnd) },
  };
}
