/**
 * Module names after `use` / `import` (and `Module::` prefixes): go to declaration jumps to the
 * `module Name;` (or `class Name;`) line of every matching source file, and hover shows each one's
 * header comment.
 *
 * Module sources are searched in the workspace and the stdlib sources (`.sac` and `.xsac`).
 */
import * as fs from "fs";
import * as path from "path";
import { pathToFileURL } from "url";
import { TextDocument } from "vscode-languageserver-textdocument";
import type { Hover, Location, Position } from "vscode-languageserver/node";

import { uriToFsPath } from "$util/documentUtils";
import { maskNonCodeText } from "$util/sourceFile";

import { discoverStdlibSourceRoots } from "./sourceModel";

export interface ModuleQuery {
  document: TextDocument;
  position: Position;
  workspaceRoots: string[];
  openDocuments: TextDocument[];
  excludedDirNames: Set<string>;
  compilerArgs: string[];
}

export interface ModuleDeclaration {
  name: string;
  uri: string;
  filePath: string;
  kind: "module" | "class";
  /** Offset of the name in `module Name;`. */
  offset: number;
  /** The file's header comment, cleaned up, or null. */
  comment: string | null;
  /** Modules this one imports or uses. */
  imports: string[];
}

const DECLARATION_PATTERN = /^[ \t]*(module|class)\s+([A-Za-z_]\w*)\s*;/m;

/** The module name under the cursor when it is one: `use Array`, `import Array: { ... }`, `Array::sel`. */
export function moduleNameAt(document: TextDocument, position: Position): { name: string; start: number; end: number } | null {
  const text = document.getText();
  const masked = maskNonCodeText(text);
  const offset = document.offsetAt(position);
  let start = offset;
  let end = offset;
  while (start > 0 && /\w/.test(masked[start - 1])) start -= 1;
  while (end < masked.length && /\w/.test(masked[end])) end += 1;
  if (start === end || !/^[A-Za-z_]/.test(masked.slice(start, end))) {
    return null;
  }
  const name = masked.slice(start, end);
  const before = masked.slice(Math.max(0, start - 32), start);
  const after = masked.slice(end, end + 8);
  if (/(?:^|[^\w])(?:use|import)\s+$/.test(before) || /^\s*::/.test(after)) {
    return { name, start, end };
  }
  return null;
}

/** Strips comment markers and decoration (`/****`, leading ` * `). */
export function cleanComment(comment: string): string {
  const body = comment.startsWith("/*") ? comment.replace(/^\/\*+[ \t]?/, "").replace(/\*+\/$/, "") : comment.replace(/^[ \t]*\/\/+ ?/gm, "");
  const lines = body.split("\n").map((line) => line.replace(/^\s*\*+ ?/, "").replace(/\s+$/, ""));
  const kept = lines.filter((line) => !/^[*=#\-\s]*$/.test(line) || line.length === 0);
  while (kept.length > 0 && kept[0].trim() === "") kept.shift();
  while (kept.length > 0 && kept[kept.length - 1].trim() === "") kept.pop();
  return kept.join("\n");
}

/**
 * The header comment of a module file: the first block comment that starts on its own line
 * (comments trailing code, such as `#endif /* X *\/`, do not count), as long as it comes before
 * the first definition.
 */
function headerComment(text: string): string | null {
  const blockComment = /\/\*[\s\S]*?\*\//g;
  for (let match = blockComment.exec(text); match; match = blockComment.exec(text)) {
    const lineStart = text.lastIndexOf("\n", match.index - 1) + 1;
    if (text.slice(lineStart, match.index).trim() !== "") {
      continue;
    }
    if (/\)\s*\{|\bstruct\s+\w+\s*\{/.test(maskNonCodeText(text.slice(0, match.index)))) {
      return null; // past the first function or struct: not a header
    }
    const cleaned = cleanComment(match[0]);
    if (cleaned.length > 0) {
      return cleaned;
    }
  }
  return null;
}

interface CachedDeclaration {
  mtimeMs: number;
  declaration: Omit<ModuleDeclaration, "uri" | "filePath"> | null;
}

const declarationCache = new Map<string, CachedDeclaration>();

function declarationIn(text: string): Omit<ModuleDeclaration, "uri" | "filePath"> | null {
  const masked = maskNonCodeText(text);
  const match = DECLARATION_PATTERN.exec(masked);
  if (!match) {
    return null;
  }
  const imports = [...masked.matchAll(/^[ \t]*(?:use|import)\s+([A-Za-z_]\w*)/gm)].map((use) => use[1]);
  return {
    name: match[2],
    kind: match[1] as "module" | "class",
    offset: match.index + match[0].lastIndexOf(match[2]),
    comment: headerComment(text),
    imports: [...new Set(imports)],
  };
}

function declarationInFile(filePath: string): Omit<ModuleDeclaration, "uri" | "filePath"> | null {
  try {
    const stat = fs.statSync(filePath);
    const cached = declarationCache.get(filePath);
    if (cached && cached.mtimeMs === stat.mtimeMs) {
      return cached.declaration;
    }
    // Only the start of the file matters for the declaration and its header comment.
    const declaration = declarationIn(fs.readFileSync(filePath, "utf8"));
    declarationCache.set(filePath, { mtimeMs: stat.mtimeMs, declaration });
    return declaration;
  } catch {
    return null;
  }
}

/**
 * Folders to search: the workspace roots, plus the current file's folder when the file lies
 * outside all of them (a file opened from elsewhere still sees its neighbours).
 */
export function searchRoots(workspaceRoots: string[], documentUri: string): string[] {
  const dir = path.dirname(path.resolve(uriToFsPath(documentUri)));
  const inside = workspaceRoots.some((root) => {
    const relative = path.relative(path.resolve(root), dir);
    return !relative.startsWith("..") && !path.isAbsolute(relative);
  });
  return inside ? workspaceRoots : [...workspaceRoots, dir];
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

/** Every source file that declares module (or class) [name]: workspace first, then stdlib sources. */
export function findModuleDeclarations(query: ModuleQuery, name: string): ModuleDeclaration[] {
  const openTexts = new Map(query.openDocuments.map((document) => [uriToFsPath(document.uri), document.getText()]));
  const stdlibRoots = discoverStdlibSourceRoots(
    [...query.workspaceRoots, path.dirname(uriToFsPath(query.document.uri))],
    query.compilerArgs,
  );
  const found: ModuleDeclaration[] = [];
  const seen = new Set<string>();
  for (const root of [...searchRoots(query.workspaceRoots, query.document.uri), ...stdlibRoots]) {
    for (const filePath of sacSourceFiles(root, query.excludedDirNames)) {
      const real = path.resolve(filePath);
      if (seen.has(real)) continue;
      seen.add(real);
      const open = openTexts.get(real);
      const declaration = open !== undefined ? declarationIn(open) : declarationInFile(real);
      if (declaration && declaration.name === name) {
        found.push({ ...declaration, uri: pathToFileURL(real).toString(), filePath: real });
      }
    }
  }
  return found;
}

function locationOf(declaration: ModuleDeclaration): Location {
  let text = "";
  try {
    text = fs.readFileSync(declaration.filePath, "utf8");
  } catch {
    // The file vanished; point at its start.
  }
  const document = TextDocument.create(declaration.uri, "sac", 0, text);
  return {
    uri: declaration.uri,
    range: { start: document.positionAt(declaration.offset), end: document.positionAt(declaration.offset + declaration.name.length) },
  };
}

/** Go to declaration on a module name: all files declaring it (the IDE shows a list when there are several). */
export function provideModuleDefinition(query: ModuleQuery): Location[] | null {
  const target = moduleNameAt(query.document, query.position);
  if (!target) {
    return null;
  }
  const declarations = findModuleDeclarations(query, target.name);
  return declarations.length > 0 ? declarations.map(locationOf) : null;
}

function relativePath(filePath: string, roots: string[]): string {
  for (const root of roots) {
    const relative = path.relative(root, filePath);
    if (!relative.startsWith("..") && !path.isAbsolute(relative)) {
      return relative;
    }
  }
  return filePath;
}

/** Hover on a module name: each matching module's header comment, one after the other. */
export function provideModuleHover(query: ModuleQuery): Hover | null {
  const target = moduleNameAt(query.document, query.position);
  if (!target) {
    return null;
  }
  const declarations = findModuleDeclarations(query, target.name);
  if (declarations.length === 0) {
    return null;
  }
  const stdlibRoots = discoverStdlibSourceRoots([...query.workspaceRoots], query.compilerArgs).map((root) => path.dirname(root));
  const sections = declarations.map((declaration) => {
    const lines = ["```sac", `${declaration.kind} ${declaration.name};`, "```"];
    if (declaration.comment) {
      lines.push("", declaration.comment.replace(/\n/g, "  \n"));
    }
    const details = [`\`${relativePath(declaration.filePath, [...searchRoots(query.workspaceRoots, query.document.uri), ...stdlibRoots])}\``];
    if (declaration.imports.length > 0) {
      details.push(`imports ${declaration.imports.map((name) => `\`${name}\``).join(", ")}`);
    }
    lines.push("", details.join(" · "));
    return lines.join("\n");
  });
  const header = declarations.length > 1 ? [`**${declarations.length} modules named \`${target.name}\`**`, ""] : [];
  return {
    contents: { kind: "markdown", value: [...header, sections.join("\n\n---\n\n")].join("\n") },
    range: { start: query.document.positionAt(target.start), end: query.document.positionAt(target.end) },
  };
}
