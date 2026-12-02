/**
 * Lightweight, regex-based model of SaC source: function signatures, structs, typedefs, global
 * objects and `use` / `import` statements. Used for completion, hover types and ranking
 * go-to-declaration results. Comments and strings are masked first so they never match.
 */
import * as fs from "fs";
import * as os from "os";
import * as path from "path";
import { pathToFileURL } from "url";

import { CONTROL_OR_RETURN_HEADER_PATTERN } from "$constants/regex";
import { cloneRegex } from "$util/regex";
import { findMatchingBrace, maskNonCodeText } from "$util/sourceFile";

export interface SacParameter {
  type: string;
  name: string;
}

export interface SacFunction {
  name: string;
  returnType: string;
  parameters: SacParameter[];
  /** Offset of the name in the file. */
  offset: number;
  /** `external int f(int a);`: declared here, implemented in C. */
  external?: boolean;
}

export interface SacStruct {
  name: string;
  fields: SacParameter[];
  offset: number;
}

export interface SacTypedef {
  name: string;
  definition: string;
  offset: number;
}

export interface SacObject {
  name: string;
  type: string;
  offset: number;
}

/** `use Array: all;`, `import StdIO: { printf, fprintf };`, `use Array: all except { sum };` */
export interface SacModuleUse {
  module: string;
  all: boolean;
  symbols: string[];
}

export interface SacSourceModel {
  module?: string;
  /** `class X;` rather than `module X;`: the file also defines the type X. */
  isClass: boolean;
  functions: SacFunction[];
  structs: SacStruct[];
  typedefs: SacTypedef[];
  objects: SacObject[];
  uses: SacModuleUse[];
}

/** Splits on commas that are not nested in brackets or parentheses. */
export function splitTopLevelCommas(text: string): string[] {
  const parts: string[] = [];
  let depth = 0;
  let start = 0;
  for (let index = 0; index < text.length; index += 1) {
    const char = text[index];
    if (char === "(" || char === "[" || char === "{") {
      depth += 1;
    } else if (char === ")" || char === "]" || char === "}") {
      depth -= 1;
    } else if (char === "," && depth === 0) {
      parts.push(text.slice(start, index));
      start = index + 1;
    }
  }
  parts.push(text.slice(start));
  return parts.map((part) => part.trim()).filter((part) => part.length > 0);
}

/** `int[.] a` -> { type: "int[.]", name: "a" } */
function parseParameter(text: string): SacParameter | null {
  const match = /^(.*?)\s*\b([A-Za-z_]\w*)$/.exec(text.replace(/\s+/g, " ").trim());
  return match ? { type: match[1].trim(), name: match[2] } : null;
}

/**
 * Function definition headers: name, parameter list, an optional type-pattern guard and the
 * opening brace (`int[.] f(int[n] a) | n > 0 {`). Extends the shared pattern with the guard.
 */
export const FUNCTION_HEADER_PATTERN = /(?:\b|(?=[+\-*/=<>&|!%^~]))([A-Za-z_][A-Za-z0-9_]*|[+\-*/=<>&|!%^~]+)\s*\([^;{}]*\)(?:\s*\|[^;{}]*)?\s*\{/g;

/**
 * Offsets (within the match) of the parameter list of a header match, from its first `(` to the
 * matching `)`; null when the match is not one header. The pattern can span several macro lines
 * without semicolons (`BUILT_IN(DIM)\nBUILT_IN(SHAPE)\n... int f(int x) {`); then only a guard
 * (`| ...`) may come between the parameters and the brace, which is not the case. For such
 * matches the scan restarts right after the first `(`.
 */
export function headerParameters(pattern: RegExp, match: RegExpExecArray): { start: number; end: number } | null {
  const text = match[0];
  const open = text.indexOf("(");
  let depth = 0;
  let close = -1;
  for (let index = open; index < text.length; index += 1) {
    if (text[index] === "(") depth += 1;
    else if (text[index] === ")" && --depth === 0) {
      close = index;
      break;
    }
  }
  const between = close < 0 ? "x" : text.slice(close + 1, text.length - 1).trim();
  if (between !== "" && !between.startsWith("|")) {
    pattern.lastIndex = match.index + open + 1;
    return null;
  }
  return { start: open + 1, end: close };
}

/**
 * External function declarations, which end in `;` instead of a body:
 * `external int, Mooi f(int a);` (with any `#pragma` lines after the `;`).
 */
const EXTERNAL_FUNCTION_PATTERN = /^[ \t]*external\s+([^;{}()=#]*?)\s*(?:\b([A-Za-z_]\w*)|\s([+\-*/=<>&|!%^~]+))\s*\(([^;{}]*)\)\s*;/gm;

function parseParameters(params: string): SacParameter[] {
  return splitTopLevelCommas(params)
    .filter((param) => param !== "void" && param !== "...")
    .map(parseParameter)
    .filter((param): param is SacParameter => param !== null);
}

/** Parses a whole file. */
export function parseSource(text: string): SacSourceModel {
  const masked = maskNonCodeText(text);
  const model: SacSourceModel = { isClass: false, functions: [], structs: [], typedefs: [], objects: [], uses: [] };

  const moduleMatch = /^\s*(module|class)\s+([A-Za-z_]\w*)\s*;/m.exec(masked);
  if (moduleMatch) {
    model.isClass = moduleMatch[1] === "class";
    model.module = moduleMatch[2];
  }

  const functionPattern = cloneRegex(FUNCTION_HEADER_PATTERN);
  for (let match = functionPattern.exec(masked); match; match = functionPattern.exec(masked)) {
    const parameterSpan = headerParameters(functionPattern, match);
    if (!parameterSpan) {
      continue;
    }
    const name = match[1];
    if (CONTROL_OR_RETURN_HEADER_PATTERN.test(name)) {
      continue;
    }
    const nameOffset = match.index + match[0].indexOf(name);
    // Return types are written before the name, possibly on the previous line (`inline\nint f(...)`).
    const lineStart = masked.lastIndexOf("\n", nameOffset - 1) + 1;
    let returnType = masked.slice(lineStart, nameOffset).trim();
    if (returnType.length === 0) {
      const previousLineStart = masked.lastIndexOf("\n", lineStart - 2) + 1;
      returnType = masked.slice(previousLineStart, lineStart).trim();
    }
    returnType = returnType.replace(/^(?:inline|external|specialize|noinline)\s+/, "").trim();
    // A statement like `x = foo(...) {` cannot be a definition; the pattern only fires on headers.
    if (/[=;{}]/.test(returnType)) {
      continue;
    }

    const parameters = parseParameters(match[0].slice(parameterSpan.start, parameterSpan.end));
    model.functions.push({ name, returnType: returnType || "void", parameters, offset: nameOffset });
  }

  const externalPattern = cloneRegex(EXTERNAL_FUNCTION_PATTERN);
  for (let match = externalPattern.exec(masked); match; match = externalPattern.exec(masked)) {
    const name = match[2] ?? match[3];
    const nameOffset = match.index + match[0].indexOf(name, match[0].indexOf("external") + 8 + match[1].length);
    model.functions.push({ name, returnType: match[1].trim() || "void", parameters: parseParameters(match[4]), offset: nameOffset, external: true });
  }
  model.functions.sort((a, b) => a.offset - b.offset);

  const structPattern = /^[ \t]*struct\s+([A-Za-z_]\w*)\s*\{/gm;
  for (let match = structPattern.exec(masked); match; match = structPattern.exec(masked)) {
    const openBrace = match.index + match[0].lastIndexOf("{");
    const closeBrace = findMatchingBrace(text, openBrace, masked);
    const fields = masked
      .slice(openBrace + 1, closeBrace)
      .split(";")
      .map((field) => parseParameter(field))
      .filter((field): field is SacParameter => field !== null && field.type.length > 0);
    model.structs.push({ name: match[1], fields, offset: match.index + match[0].indexOf(match[1], match[0].indexOf("struct") + 6) });
  }

  const typedefPattern = /^[ \t]*(?:external\s+)?typedef\s+(?:([^;]*?)\s+)?([A-Za-z_]\w*)\s*;/gm;
  for (let match = typedefPattern.exec(masked); match; match = typedefPattern.exec(masked)) {
    model.typedefs.push({ name: match[2], definition: (match[1] ?? "").trim(), offset: match.index + match[0].lastIndexOf(match[2]) });
  }

  const objectPattern = /^[ \t]*objdef\s+([^;=]*?)\s+([A-Za-z_]\w*)\s*=/gm;
  for (let match = objectPattern.exec(masked); match; match = objectPattern.exec(masked)) {
    model.objects.push({ name: match[2], type: match[1].trim(), offset: match.index + match[0].lastIndexOf(match[2]) });
  }

  const usePattern = /^[ \t]*(?:use|import)\s+([A-Za-z_]\w*)\s*:\s*(all\b[^;]*|\{[^}]*\})\s*;/gm;
  for (let match = usePattern.exec(masked); match; match = usePattern.exec(masked)) {
    const spec = match[2];
    model.uses.push({
      module: match[1],
      all: spec.startsWith("all"),
      symbols: spec.startsWith("{") ? splitTopLevelCommas(spec.slice(1, -1)) : [],
    });
  }

  return model;
}

/** Signature as written: `int[.] scale(int[.] vec, int factor)`. */
export function formatSignature(fn: SacFunction): string {
  return `${fn.external ? "external " : ""}${fn.returnType} ${fn.name}(${fn.parameters.map((param) => `${param.type} ${param.name}`).join(", ")})`;
}

interface CachedModel {
  mtimeMs: number;
  model: SacSourceModel;
}

const fileModels = new Map<string, CachedModel>();

/** Parsed model of a file on disk (cached by modification time). */
export function modelForFile(filePath: string): SacSourceModel | null {
  try {
    const stat = fs.statSync(filePath);
    const cached = fileModels.get(filePath);
    if (cached && cached.mtimeMs === stat.mtimeMs) {
      return cached.model;
    }
    const model = parseSource(fs.readFileSync(filePath, "utf8"));
    fileModels.set(filePath, { mtimeMs: stat.mtimeMs, model });
    return model;
  } catch {
    fileModels.delete(filePath);
    return null;
  }
}

/** .sac and .xsac files under [root]. */
export function sacSourceFiles(root: string, excludedDirNames: Set<string>): string[] {
  const files: string[] = [];
  const visit = (dir: string, depth: number): void => {
    let entries: fs.Dirent[];
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) {
        if (depth < 12 && !excludedDirNames.has(entry.name) && !entry.name.startsWith(".")) visit(full, depth + 1);
      } else if (/\.x?sac$/i.test(entry.name)) {
        files.push(full);
      }
    }
  };
  visit(root, 0);
  return files;
}

export interface ModelEntry {
  uri: string;
  filePath: string;
  model: SacSourceModel;
}

/**
 * Models of every .sac file under [roots]; [openTexts] (uri -> text) override disk content.
 */
export function modelsUnder(roots: string[], excludedDirNames: Set<string>, openTexts: Map<string, string>): ModelEntry[] {
  const entries: ModelEntry[] = [];
  const seen = new Set<string>();
  for (const root of roots) {
    for (const filePath of sacSourceFiles(root, excludedDirNames)) {
      const uri = pathToFileURL(filePath).toString();
      if (seen.has(uri)) {
        continue;
      }
      seen.add(uri);
      const openText = openTexts.get(uri);
      const model = openText !== undefined ? parseSource(openText) : modelForFile(filePath);
      if (model) {
        entries.push({ uri, filePath, model });
      }
    }
  }
  return entries;
}

let packageLibDirsCache: { at: number; dirs: string[] } | undefined;

/**
 * Library folders registered with sac2c through `~/.sac2crc/sac2crc.package.*` (what the stdlib's
 * install target writes): `TREE_OUTPUTDIR += ":/path/to/Stdlib/lib"`. Cached for a minute.
 */
export function sac2crcPackageLibDirs(): string[] {
  if (packageLibDirsCache && Date.now() - packageLibDirsCache.at < 60_000) {
    return packageLibDirsCache.dirs;
  }
  const dirs = new Set<string>();
  const rcDir = path.join(os.homedir(), ".sac2crc");
  try {
    for (const file of fs.readdirSync(rcDir)) {
      if (!file.startsWith("sac2crc.package.")) {
        continue;
      }
      const content = fs.readFileSync(path.join(rcDir, file), "utf8");
      for (const match of content.matchAll(/^\s*(?:TREE_OUTPUTDIR|LIB_OUTPUTDIR|TREEPATH|LIBPATH)\s*\+?=\s*"([^"]*)"/gm)) {
        match[1].split(":").filter((dir) => dir.length > 0 && fs.existsSync(dir)).forEach((dir) => dirs.add(dir));
      }
    }
  } catch {
    // No ~/.sac2crc: nothing registered.
  }
  packageLibDirsCache = { at: Date.now(), dirs: [...dirs] };
  return packageLibDirsCache.dirs;
}

/**
 * Names of compiled modules found in registered and -L/-T library folders
 * (`<lib>/tree/<target>/<variant>/lib<Module>Tree.<ext>`).
 */
export function installedModules(compilerArgs: string[]): string[] {
  const libDirs = new Set(sac2crcPackageLibDirs());
  compilerArgs.forEach((arg, index) => {
    if ((arg === "-L" || arg === "-T") && compilerArgs[index + 1]) {
      libDirs.add(path.resolve(compilerArgs[index + 1]));
    }
  });

  const modules = new Set<string>();
  const visit = (dir: string, depth: number): void => {
    let entries: fs.Dirent[];
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      if (entry.isDirectory() && depth < 4) {
        visit(path.join(dir, entry.name), depth + 1);
      } else {
        const match = /^lib(.+)Tree(?:-checks)?\.(?:so|dylib|dll)$/.exec(entry.name);
        if (match) {
          modules.add(match[1]);
        }
      }
    }
  };
  libDirs.forEach((dir) => visit(path.join(dir, "tree"), 0));
  return [...modules].sort();
}

/**
 * Finds SaC stdlib source folders (`<Stdlib>/src`): next to or above [startDirs], next to any
 * `lib` folder passed to sac2c with -L or -T, and next to library folders registered in
 * `~/.sac2crc`.
 */
export function discoverStdlibSourceRoots(startDirs: string[], compilerArgs: string[]): string[] {
  const candidates: string[] = [];

  for (const startDir of startDirs) {
    let current = path.resolve(startDir);
    for (let depth = 0; depth < 5; depth += 1) {
      candidates.push(path.join(current, "Stdlib", "src"));
      const parent = path.dirname(current);
      if (parent === current) {
        break;
      }
      current = parent;
    }
  }

  compilerArgs.forEach((arg, index) => {
    if ((arg === "-L" || arg === "-T") && compilerArgs[index + 1]) {
      candidates.push(path.join(path.dirname(path.resolve(compilerArgs[index + 1])), "src"));
    }
  });
  sac2crcPackageLibDirs().forEach((libDir) => candidates.push(path.join(path.dirname(libDir), "src")));

  return [...new Set(candidates)].filter((candidate) => fs.existsSync(candidate));
}
