/**
 * The import tree of a SaC file: which modules a name can come from through `use` / `import`
 * statements, following modules that pass on what they import (`import M: all;` together with
 * `export all;` / `provide all;` or an export list naming the symbol).
 *
 * Used to keep hover and go-to-declaration to overloads the file can actually reach, to find
 * unused `use` / `import` entries, and to offer imports for functions the file does not reach.
 */
import * as fs from "fs";
import * as path from "path";
import { pathToFileURL } from "url";
import type { TextDocument } from "vscode-languageserver-textdocument";

import { uriToFsPath } from "$util/documentUtils";
import { maskNonCodeText } from "$util/sourceFile";

import { searchRoots } from "./modules";
import { discoverStdlibSourceRoots, parseSource, sacSourceFiles, type SacSourceModel } from "./sourceModel";

/** One `use` / `import` / `export` / `provide` statement. */
export interface ImportStatement {
  keyword: "use" | "import" | "export" | "provide";
  /** Module name; undefined for `export` / `provide` lists of the file's own symbols. */
  module?: string;
  /** `all` (possibly with `except`) versus an explicit list. */
  all: boolean;
  symbols: string[];
  except: string[];
  /** Offsets of the whole statement (through the `;`) and of each listed symbol. */
  start: number;
  end: number;
  symbolOffsets: number[];
}

const STATEMENT_PATTERN = /^[ \t]*(use|import|export|provide)\s+(?:([A-Za-z_]\w*)\s*:\s*)?(all\b(?:\s*except\s*\{[^}]*\})?|\{[^}]*\})\s*;/gm;

function listed(text: string, listStart: number): { names: string[]; offsets: number[] } {
  const names: string[] = [];
  const offsets: number[] = [];
  const body = text.slice(listStart);
  for (const match of body.matchAll(/[^\s,{}][^,{}]*?(?=\s*[,}])/g)) {
    const name = match[0].trim();
    if (name.length > 0) {
      names.push(name);
      offsets.push(listStart + (match.index ?? 0) + match[0].indexOf(name));
    }
  }
  return { names, offsets };
}

/** All import-like statements of a file, from its comment-masked text. */
export function importStatements(text: string): ImportStatement[] {
  const masked = maskNonCodeText(text);
  const statements: ImportStatement[] = [];
  const pattern = new RegExp(STATEMENT_PATTERN.source, STATEMENT_PATTERN.flags);
  for (let match = pattern.exec(masked); match; match = pattern.exec(masked)) {
    const spec = match[3];
    const specStart = match.index + match[0].lastIndexOf(spec);
    const brace = spec.indexOf("{");
    const list = brace >= 0 ? listed(masked.slice(0, specStart + spec.indexOf("}") + 1), specStart + brace + 1) : { names: [], offsets: [] };
    const all = spec.startsWith("all");
    statements.push({
      keyword: match[1] as ImportStatement["keyword"],
      module: match[2],
      all,
      symbols: all ? [] : list.names,
      except: all ? list.names : [],
      start: match.index + (match[0].length - match[0].trimStart().length),
      end: match.index + match[0].length,
      symbolOffsets: all ? [] : list.offsets,
    });
  }
  return statements;
}

function covers(statement: ImportStatement, name: string): boolean {
  return statement.all ? !statement.except.includes(name) : statement.symbols.includes(name);
}

// ---------------------------------------------------------------------------------------------
// Module index: module name -> its source files
// ---------------------------------------------------------------------------------------------

export interface ModuleSource {
  module: string;
  filePath: string;
  uri: string;
  text: string;
  model: SacSourceModel;
  statements: ImportStatement[];
  /** Workspace (project) source rather than Stdlib. */
  inProject: boolean;
}

const sourceCache = new Map<string, { mtimeMs: number; source: Omit<ModuleSource, "inProject"> | null }>();

function moduleSource(filePath: string): Omit<ModuleSource, "inProject"> | null {
  try {
    const stat = fs.statSync(filePath);
    const cached = sourceCache.get(filePath);
    if (cached && cached.mtimeMs === stat.mtimeMs) return cached.source;
    const text = fs.readFileSync(filePath, "utf8");
    const model = parseSource(text);
    const source = model.module
      ? { module: model.module, filePath, uri: pathToFileURL(filePath).toString(), text, model, statements: importStatements(text) }
      : null;
    sourceCache.set(filePath, { mtimeMs: stat.mtimeMs, source });
    return source;
  } catch {
    sourceCache.delete(filePath);
    return null;
  }
}

export interface ImportContext {
  document: TextDocument;
  workspaceRoots: string[];
  openDocuments: TextDocument[];
  excludedDirNames: Set<string>;
  compilerArgs: string[];
}

/** Module sources in the workspace and the Stdlib sources, by module name. */
export function moduleIndex(context: ImportContext): Map<string, ModuleSource[]> {
  const open = new Map(context.openDocuments.map((document) => [path.resolve(uriToFsPath(document.uri)), document]));
  const projectRoots = searchRoots(context.workspaceRoots, context.document.uri);
  const stdlibRoots = discoverStdlibSourceRoots([...projectRoots], context.compilerArgs);
  const index = new Map<string, ModuleSource[]>();
  const seen = new Set<string>();
  const add = (roots: string[], inProject: boolean): void => {
    for (const root of roots) {
      for (const filePath of sacSourceFiles(root, context.excludedDirNames)) {
        const real = path.resolve(filePath);
        if (seen.has(real)) continue;
        seen.add(real);
        const document = open.get(real);
        let source: Omit<ModuleSource, "inProject"> | null;
        if (document) {
          const model = parseSource(document.getText());
          source = model.module
            ? { module: model.module, filePath: real, uri: document.uri, text: document.getText(), model, statements: importStatements(document.getText()) }
            : null;
        } else {
          source = moduleSource(real);
        }
        if (source) index.set(source.module, [...(index.get(source.module) ?? []), { ...source, inProject }]);
      }
    }
  };
  add(projectRoots, true);
  add(stdlibRoots, false);
  return index;
}

/** Whether module source [source] passes [name] on to its users (export / provide). */
function passesOn(source: ModuleSource, name: string): boolean {
  const exports = source.statements.filter((statement) => (statement.keyword === "export" || statement.keyword === "provide") && !statement.module);
  return exports.some((statement) => covers(statement, name));
}

/**
 * Modules whose definitions of [name] the file with [statements] can see: modules it uses or
 * imports covering [name], and, through each of those, modules they import and pass on.
 */
export function reachableModules(statements: ImportStatement[], name: string, index: Map<string, ModuleSource[]>): Set<string> {
  const reachable = new Set<string>();
  const queue: string[] = [];
  for (const statement of statements) {
    if ((statement.keyword === "use" || statement.keyword === "import") && statement.module && covers(statement, name)) {
      queue.push(statement.module);
    }
  }
  while (queue.length > 0) {
    const module = queue.shift()!;
    if (reachable.has(module)) continue;
    reachable.add(module);
    for (const source of index.get(module) ?? []) {
      if (!passesOn(source, name)) continue;
      for (const statement of source.statements) {
        if (statement.keyword === "import" && statement.module && covers(statement, name)) queue.push(statement.module);
      }
    }
  }
  return reachable;
}

/**
 * Names a module makes available, from its sources: its own functions, types and globals plus
 * what it passes on from modules it imports. Empty when the module has no sources here.
 */
export function moduleExportsFromSources(module: string, index: Map<string, ModuleSource[]>, depth = 0, visited = new Set<string>()): Set<string> {
  const names = new Set<string>();
  if (depth > 6 || visited.has(module)) return names;
  visited.add(module);
  for (const source of index.get(module) ?? []) {
    const own = [
      ...source.model.functions.map((fn) => fn.name),
      ...source.model.structs.map((struct) => struct.name),
      ...source.model.typedefs.map((typedef) => typedef.name),
      ...source.model.objects.map((object) => object.name),
    ];
    own.filter((name) => passesOn(source, name)).forEach((name) => names.add(name));
    for (const statement of source.statements) {
      if (statement.keyword !== "import" || !statement.module) continue;
      for (const name of moduleExportsFromSources(statement.module, index, depth + 1, visited)) {
        if (covers(statement, name) && passesOn(source, name)) names.add(name);
      }
    }
  }
  return names;
}

/** Identifiers the file uses outside its import statements (masked text, so not in comments). */
export function usedIdentifiers(text: string, statements: ImportStatement[]): Set<string> {
  let masked = maskNonCodeText(text);
  for (const statement of statements) {
    masked = masked.slice(0, statement.start) + " ".repeat(statement.end - statement.start) + masked.slice(statement.end);
  }
  return new Set(masked.match(/[A-Za-z_]\w*/g) ?? []);
}


/** Module declared by the file at [filePath], or undefined (programs, unreadable files). */
export function moduleOfFile(filePath: string): string | undefined {
  return moduleSource(path.resolve(filePath))?.module;
}
