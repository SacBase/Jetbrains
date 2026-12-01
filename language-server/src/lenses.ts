/**
 * Code lenses above function definitions: "3 overloads in 2 files" (only when there is more than
 * one) and "5 usages". Clicking one runs the client command `sac.showLocations`, which lists the
 * locations in its arguments.
 *
 * Counted over the current file and the workspace (.sac and .xsac). Usages are calls of the name,
 * whichever overload they resolve to.
 */
import * as fs from "fs";
import * as path from "path";
import { pathToFileURL } from "url";
import { TextDocument } from "vscode-languageserver-textdocument";
import type { CodeLens } from "vscode-languageserver/node";

import { uriToFsPath } from "$util/documentUtils";
import { maskNonCodeText } from "$util/sourceFile";

import { sacSourceFiles, searchRoots } from "./modules";
import { parseSource, type SacFunction } from "./sourceModel";

export const SHOW_LOCATIONS_COMMAND = "sac.showLocations";

export interface LensQuery {
  document: TextDocument;
  workspaceRoots: string[];
  openDocuments: TextDocument[];
  excludedDirNames: Set<string>;
}

/** A location the client can list: file, zero-based line and column, and a label. */
interface ListedLocation {
  uri: string;
  line: number;
  character: number;
  label: string;
}

interface IndexedFile {
  uri: string;
  fileName: string;
  document: TextDocument;
  masked: string;
  functions: SacFunction[];
}

const indexCache = new Map<string, { mtimeMs: number; file: IndexedFile }>();

function indexText(uri: string, filePath: string, text: string): IndexedFile {
  return {
    uri,
    fileName: path.basename(filePath),
    document: TextDocument.create(uri, "sac", 0, text),
    masked: maskNonCodeText(text),
    functions: parseSource(text).functions,
  };
}

function indexFile(filePath: string): IndexedFile | null {
  try {
    const stat = fs.statSync(filePath);
    const cached = indexCache.get(filePath);
    if (cached && cached.mtimeMs === stat.mtimeMs) return cached.file;
    const file = indexText(pathToFileURL(filePath).toString(), filePath, fs.readFileSync(filePath, "utf8"));
    indexCache.set(filePath, { mtimeMs: stat.mtimeMs, file });
    return file;
  } catch {
    indexCache.delete(filePath);
    return null;
  }
}

function lineText(document: TextDocument, line: number): string {
  return document.getText({ start: { line, character: 0 }, end: { line: line + 1, character: 0 } }).trim();
}

export function provideCodeLenses(query: LensQuery): CodeLens[] {
  const currentPath = path.resolve(uriToFsPath(query.document.uri));
  const current = indexText(query.document.uri, currentPath, query.document.getText());
  if (current.functions.length === 0) return [];

  const openTexts = new Map(query.openDocuments.map((document) => [path.resolve(uriToFsPath(document.uri)), document]));
  const files: IndexedFile[] = [current];
  const seen = new Set([currentPath]);
  for (const root of searchRoots(query.workspaceRoots, query.document.uri)) {
    for (const filePath of sacSourceFiles(root, query.excludedDirNames)) {
      const real = path.resolve(filePath);
      if (seen.has(real)) continue;
      seen.add(real);
      const open = openTexts.get(real);
      const file = open ? indexText(open.uri, real, open.getText()) : indexFile(real);
      if (file) files.push(file);
    }
  }

  const names = [...new Set(current.functions.map((fn) => fn.name).filter((name) => /^[A-Za-z_]\w*$/.test(name)))];
  const definitions = new Map<string, ListedLocation[]>(names.map((name) => [name, []]));
  const calls = new Map<string, ListedLocation[]>(names.map((name) => [name, []]));
  const callPattern = new RegExp(`\\b(${names.join("|")})\\s*\\(`, "g");

  for (const file of files) {
    const definitionOffsets = new Set<number>();
    for (const fn of file.functions) {
      definitionOffsets.add(fn.offset);
      const list = definitions.get(fn.name);
      if (list) {
        const position = file.document.positionAt(fn.offset);
        list.push({ uri: file.uri, line: position.line, character: position.character, label: `${file.fileName}:${position.line + 1}  ${lineText(file.document, position.line)}` });
      }
    }
    callPattern.lastIndex = 0;
    for (let match = callPattern.exec(file.masked); match; match = callPattern.exec(file.masked)) {
      if (definitionOffsets.has(match.index)) continue;
      // `x.foo(` is a field, not a call of foo; `Mod::foo(` still is.
      if (match.index > 0 && file.masked[match.index - 1] === ".") continue;
      const position = file.document.positionAt(match.index);
      calls.get(match[1])!.push({ uri: file.uri, line: position.line, character: position.character, label: `${file.fileName}:${position.line + 1}  ${lineText(file.document, position.line)}` });
    }
  }

  const plural = (count: number, word: string) => `${count} ${word}${count === 1 ? "" : "s"}`;
  const lenses: CodeLens[] = [];
  for (const fn of current.functions) {
    if (!definitions.has(fn.name)) continue;
    const start = current.document.positionAt(fn.offset);
    const range = { start, end: current.document.positionAt(fn.offset + fn.name.length) };
    const overloads = definitions.get(fn.name)!;
    // Every program has a main; other programs' mains are not overloads of this one.
    if (overloads.length > 1 && fn.name !== "main") {
      const fileCount = new Set(overloads.map((location) => location.uri)).size;
      const title = `${plural(overloads.length, "overload")} in ${plural(fileCount, "file")}`;
      lenses.push({ range, command: { title, command: SHOW_LOCATIONS_COMMAND, arguments: [`Overloads of ${fn.name}`, overloads] } });
    }
    const usages = calls.get(fn.name)!;
    if (fn.name === "main" && usages.length === 0) continue; // the program entry point is never called
    const title = usages.length === 0 ? "no usages" : plural(usages.length, "usage");
    lenses.push({ range, command: { title, command: SHOW_LOCATIONS_COMMAND, arguments: [`Usages of ${fn.name}`, usages] } });
  }
  return lenses;
}
