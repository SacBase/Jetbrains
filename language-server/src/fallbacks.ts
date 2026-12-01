/**
 * Hover and go-to-definition fallbacks for when sac2c cannot answer (older compilers without the
 * `-symbols` flag, missing stdlib, files that do not compile yet).
 *
 * The upstream server deliberately returns null in that case and leaves fallbacks to the client;
 * the VS Code extension has the fallback code but no JetBrains client can run it, so it is reused
 * here through the `vscode` shim. Fallback results come from the source text, the bundled
 * docs/ folder and the SaC stdlib sources, so they are best-effort.
 */
import * as fs from "fs";
import * as path from "path";
import { pathToFileURL } from "url";
import { TextDocument } from "vscode-languageserver-textdocument";
import type { Definition, Hover, Location, Position } from "vscode-languageserver/node";

import { CONTROL_OR_RETURN_HEADER_PATTERN } from "$constants/regex";
import { provideHoverFallback } from "$extension/fallback/hover-info/hoverProvider";
import { getSymbolAtPosition } from "$lsp-server/methods/textDocument/navigation/symbol";
import { uriToFsPath } from "$util/documentUtils";
import { splitNormalizedLines } from "$util/newlines";
import { cloneRegex, escapeRegExp } from "$util/regex";
import { maskNonCodeText } from "$util/sourceFile";

import { importStatements, moduleIndex, moduleOfFile, reachableModules } from "./imports";
import { findModuleDeclarations, searchRoots } from "./modules";
import { findVariableDefinition, isCallSite } from "./variables";
import { discoverStdlibSourceRoots, FUNCTION_HEADER_PATTERN, headerParameters, sacSourceFiles, splitTopLevelCommas } from "./sourceModel";
import * as shim from "./vscodeShim";

/**
 * Points the shimmed `vscode.workspace` / `vscode.extensions` at the current workspace.
 */
export function configureFallbacks(workspaceRoots: string[], extensionInstallRoot: string): void {
  shim.workspace.workspaceFolders = workspaceRoots.map((root) => ({ uri: { fsPath: root } }));
  shim.workspace.rootPath = workspaceRoots[0];
  shim.setExtensionInstallPath(extensionInstallRoot);
}

/**
 * Wraps an LSP TextDocument in the subset of `vscode.TextDocument` the fallback code uses.
 */
function toVscodeDocument(document: TextDocument): unknown {
  const text = document.getText();
  const lines = splitNormalizedLines(text);
  const uri = document.uri;

  return {
    uri: { scheme: uri.startsWith("file:") ? "file" : uri.split(":")[0], fsPath: uriToFsPath(uri), toString: () => uri },
    getText: () => text,
    positionAt: (offset: number) => document.positionAt(offset),
    lineAt: (line: number) => ({ text: lines[line] ?? "" }),
    lineCount: lines.length,
  };
}

export async function provideFallbackHover(document: TextDocument, position: Position): Promise<Hover | null> {
  const hover = await provideHoverFallback(
    toVscodeDocument(document) as Parameters<typeof provideHoverFallback>[0],
    new shim.Position(position.line, position.character) as unknown as Parameters<typeof provideHoverFallback>[1],
  );
  if (!hover) {
    return null;
  }

  const shimHover = hover as unknown as shim.Hover;
  return {
    contents: { kind: "markdown", value: shimHover.contents.value },
    range: shimHover.range
      ? {
          start: { line: shimHover.range.start.line, character: shimHover.range.start.character },
          end: { line: shimHover.range.end.line, character: shimHover.range.end.character },
        }
      : undefined,
  };
}

export interface FallbackDefinitionQuery {
  document: TextDocument;
  position: Position;
  workspaceRoots: string[];
  openDocuments: TextDocument[];
  excludedDirNames: Set<string>;
  /** Extra sac2c arguments; `-L/-T <Stdlib>/lib` paths hint at where the stdlib sources live. */
  compilerArgs: string[];
}

type DefinitionKind = "function" | "objdef" | "type";

/**
 * Definitions of [symbolName] in one file. Scans comment-masked source: the shared workspace
 * scanner runs its definition regex on raw text, so a doc comment such as
 * `@fn char[1] format(bool arr)` swallows the real definition below it.
 */
function definitionsInText(uri: string, text: string, symbolName: string, kinds: DefinitionKind[]): Location[] {
  if (!text.includes(symbolName)) {
    return [];
  }

  const masked = maskNonCodeText(text);
  const fileDocument = TextDocument.create(uri, "sac", 0, text);
  const starts: number[] = [];

  if (kinds.includes("objdef")) {
    // Global objects: `objdef TermFile stdout = createStdOut();`
    const objdef = new RegExp(`^[ \\t]*objdef\\s+[^;=]*?\\b(${escapeRegExp(symbolName)})\\s*=`, "gm");
    for (let match = objdef.exec(masked); match; match = objdef.exec(masked)) {
      starts.push(match.index + match[0].lastIndexOf(symbolName));
    }
  }

  if (kinds.includes("type")) {
    // `struct Point { ... };` and `typedef double[2] complex;` / `external typedef string;`
    const id = escapeRegExp(symbolName);
    const typePatterns = [
      new RegExp(`^[ \\t]*struct\\s+(${id})\\s*\\{`, "gm"),
      new RegExp(`^[ \\t]*(?:external\\s+)?typedef\\s+(?:[^;]*?\\s+)?(${id})\\s*;`, "gm"),
    ];
    for (const typePattern of typePatterns) {
      for (let match = typePattern.exec(masked); match; match = typePattern.exec(masked)) {
        starts.push(match.index + match[0].lastIndexOf(symbolName));
      }
    }
  }

  if (kinds.includes("function")) {
    const pattern = cloneRegex(FUNCTION_HEADER_PATTERN);
    for (let match = pattern.exec(masked); match; match = pattern.exec(masked)) {
      if (!headerParameters(pattern, match)) {
        continue;
      }
      if (match[1] === symbolName && !CONTROL_OR_RETURN_HEADER_PATTERN.test(match[1])) {
        starts.push(match.index + match[0].indexOf(symbolName));
      }
    }
  }

  return starts.map((start) => ({ uri, range: { start: fileDocument.positionAt(start), end: fileDocument.positionAt(start + symbolName.length) } }));
}

/**
 * Definitions of [symbolName] in the .sac files under [roots] (open documents win over disk).
 */
function findDefinitionsByName(
  symbolName: string,
  kinds: DefinitionKind[],
  roots: string[],
  openDocuments: TextDocument[],
  excludedDirNames: Set<string>,
): Location[] {
  const openText = new Map(openDocuments.map((document) => [document.uri, document.getText()]));
  const locations: Location[] = [];
  const seenFiles = new Set<string>();

  for (const root of roots) {
    for (const filePath of sacSourceFiles(root, excludedDirNames)) {
      const uri = pathToFileURL(filePath).toString();
      if (seenFiles.has(uri)) {
        continue;
      }
      seenFiles.add(uri);

      let text = openText.get(uri);
      if (text === undefined) {
        try {
          text = fs.readFileSync(filePath, "utf8");
        } catch {
          continue;
        }
      }
      locations.push(...definitionsInText(uri, text, symbolName, kinds));
    }
  }

  return locations;
}

/**
 * Lookup order:
 *  1. local variables / parameters (when the identifier is not called),
 *  2. the current document (it may live outside the project, so the workspace scan can miss it)
 *     together with the rest of the workspace,
 *  3. SaC stdlib sources.
 * Identifiers that are not called look for global objects (`objdef`) and types (struct, typedef)
 * before functions.
 * Stdlib functions generated by macros in .xsac files (sum, iota, ...) have no literal definition
 * and are not found.
 */
/** Number of arguments in the parenthesised list starting at the first `(` after [from]. */
function argumentCount(text: string, from: number): number | null {
  const open = text.indexOf("(", from);
  if (open < 0 || text.slice(from, open).trim().length > 0) {
    return null;
  }
  let depth = 0;
  for (let index = open; index < text.length; index += 1) {
    const char = text[index];
    if (char === "(" || char === "[" || char === "{") {
      depth += 1;
    } else if (char === ")" || char === "]" || char === "}") {
      depth -= 1;
      if (depth === 0) {
        return splitTopLevelCommas(text.slice(open + 1, index)).filter((arg) => arg !== "void").length;
      }
    }
  }
  return null;
}

/**
 * Orders definitions so the most likely target comes first: same file and same number of
 * arguments as the call, then other files with the same number of arguments, then the rest
 * (JetBrains shows multiple targets as a list in this order).
 */
function rankDefinitions(locations: Location[], currentUri: string, currentText: string, callArity: number | null): Location[] {
  const texts = new Map<string, string>([[currentUri, currentText]]);
  const textOf = (uri: string): string => {
    let text = texts.get(uri);
    if (text === undefined) {
      try {
        text = fs.readFileSync(uriToFsPath(uri), "utf8");
      } catch {
        text = "";
      }
      texts.set(uri, text);
    }
    return text;
  };

  const score = (location: Location): number => {
    const sameFile = location.uri === currentUri;
    if (callArity === null) {
      return sameFile ? 0 : 1;
    }
    const text = textOf(location.uri);
    const nameOffset = TextDocument.create(location.uri, "sac", 0, text).offsetAt(location.range.end);
    const arityMatches = argumentCount(text, nameOffset) === callArity;
    return (arityMatches ? 0 : 2) + (sameFile ? 0 : 1);
  };

  return locations
    .map((location, index) => ({ location, index, score: score(location) }))
    .sort((left, right) => left.score - right.score || left.index - right.index)
    .map((entry) => entry.location);
}

function symbolStartOffset(document: TextDocument, position: Position, character: number): number {
  return document.offsetAt({ line: position.line, character });
}

/**
 * The [locations] of definitions of [name] (called at [nameStart]) that the document can reach:
 * its own, and those in modules reachable through its imports. For `M::name`, only modules
 * reachable from M. Empty when none is reachable.
 */
export function reachableDefinitions(
  query: Pick<FallbackDefinitionQuery, "document" | "workspaceRoots" | "openDocuments" | "excludedDirNames" | "compilerArgs">,
  name: string,
  nameStart: number,
  locations: Location[],
): Location[] {
  const text = query.document.getText();
  const qualifier = /([A-Za-z_]\w*)\s*::\s*$/.exec(maskNonCodeText(text).slice(Math.max(0, nameStart - 64), nameStart));
  const statements = qualifier
    ? [{ keyword: "use" as const, module: qualifier[1], all: true, symbols: [], except: [], start: 0, end: 0, symbolOffsets: [] }]
    : importStatements(text);
  const reachable = reachableModules(statements, name, moduleIndex(query));
  return locations.filter((location) => {
    if (!qualifier && location.uri === query.document.uri) return true;
    const module = moduleOfFile(uriToFsPath(location.uri));
    return module !== undefined && reachable.has(module);
  });
}

export function provideFallbackDefinition(query: FallbackDefinitionQuery): Definition | null {
  const symbol = getSymbolAtPosition(query.document, query.position);
  if (!symbol) {
    return null;
  }

  const symbolEnd = query.document.offsetAt({ line: query.position.line, character: symbol.end });
  const called = isCallSite(query.document.getText(), symbolEnd);
  if (!called) {
    const variable = findVariableDefinition(query.document, query.position, symbol.name);
    if (variable) {
      return [variable];
    }
  }

  const kinds: DefinitionKind[] = called ? ["function"] : ["objdef", "type", "function"];
  // Current document first, then the rest of the workspace (overloads may live in other files).
  const seen = new Set<string>();
  const projectLocations = [
    ...definitionsInText(query.document.uri, query.document.getText(), symbol.name, kinds),
    ...findDefinitionsByName(symbol.name, kinds, searchRoots(query.workspaceRoots, query.document.uri), query.openDocuments, query.excludedDirNames),
  ].filter((location) => {
    const key = `${location.uri}:${location.range.start.line}:${location.range.start.character}`;
    return !seen.has(key) && seen.add(key) !== undefined;
  });
  const callArity = called ? argumentCount(query.document.getText(), symbolEnd) : null;

  // Functions: prefer definitions the file reaches through its imports (or its own).
  const reachableOnly = (locations: Location[]): Location[] =>
    called ? reachableDefinitions(query, symbol.name, symbolStartOffset(query.document, query.position, symbol.start), locations) : locations;
  const rank = (locations: Location[]) => rankDefinitions(locations, query.document.uri, query.document.getText(), callArity);

  const reachableProject = reachableOnly(projectLocations);
  if (reachableProject.length > 0) {
    return rank(reachableProject);
  }

  const stdlibRoots = discoverStdlibSourceRoots(
    [...query.workspaceRoots, path.dirname(uriToFsPath(query.document.uri))],
    query.compilerArgs,
  );
  const stdlibLocations = stdlibRoots.length > 0 ? findDefinitionsByName(symbol.name, kinds, stdlibRoots, [], query.excludedDirNames) : [];
  const reachableStdlib = reachableOnly(stdlibLocations);
  if (reachableStdlib.length > 0) {
    return rank(reachableStdlib);
  }
  // `M::f` with no reachable f: M itself rather than unrelated files.
  const qualifier = called ? /([A-Za-z_]\w*)\s*::\s*$/.exec(maskNonCodeText(query.document.getText()).slice(Math.max(0, symbolStartOffset(query.document, query.position, symbol.start) - 64), symbolStartOffset(query.document, query.position, symbol.start))) : null;
  if (qualifier) {
    const modules = findModuleDeclarations({ ...query }, qualifier[1]);
    if (modules.length > 0) {
      return modules.map((declaration) => {
        const document = TextDocument.create(declaration.uri, "sac", 0, fs.readFileSync(declaration.filePath, "utf8"));
        return { uri: declaration.uri, range: { start: document.positionAt(declaration.offset), end: document.positionAt(declaration.offset + declaration.name.length) } };
      });
    }
  }
  // Nothing reachable: everything found, project first.
  if (projectLocations.length > 0) return rank(projectLocations);
  return stdlibLocations.length > 0 ? rank(stdlibLocations) : null;
}
