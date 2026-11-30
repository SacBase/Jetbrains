/**
 * textDocument/references: port of the VS Code extension's references fallback.
 *
 * For a local variable or parameter: its occurrences in the enclosing function. Otherwise the
 * definitions of the symbol under the cursor followed by every textual occurrence of the identifier
 * in the workspace's .sac files (open documents take precedence over disk content).
 */
import * as fs from "fs";
import { pathToFileURL } from "url";
import { TextDocument } from "vscode-languageserver-textdocument";
import type { Location, Position } from "vscode-languageserver/node";

import { getSymbolAtPosition } from "$lsp-server/methods/textDocument/navigation/symbol";
import { queryWorkspaceDefinitions } from "$lsp-server/methods/textDocument/navigation/workspaceDefinitions";
import { escapeRegExp } from "$util/regex";
import { collectSacFiles } from "$util/documentUtils";

import { findVariableReferences, isCallSite } from "./variables";

export interface ReferencesQuery {
  document: TextDocument;
  position: Position;
  workspaceRoots: string[];
  openDocuments: TextDocument[];
  excludedDirNames: Set<string>;
}

function buildSymbolPattern(symbolName: string): RegExp {
  const escaped = escapeRegExp(symbolName);
  return /^[A-Za-z_][A-Za-z0-9_]*$/.test(symbolName) ? new RegExp(`\\b${escaped}\\b`, "g") : new RegExp(escaped, "g");
}

function locationKey(uri: string, line: number, character: number): string {
  return `${uri}:${line}:${character}`;
}

/**
 * Finds definitions and textual references of the symbol at the given position.
 */
export function provideReferences(query: ReferencesQuery): Location[] | null {
  const symbol = getSymbolAtPosition(query.document, query.position);
  if (!symbol) {
    return null;
  }

  // A local variable or parameter is only referenced inside its own function.
  const symbolEnd = query.document.offsetAt({ line: query.position.line, character: symbol.end });
  if (!isCallSite(query.document.getText(), symbolEnd)) {
    const local = findVariableReferences(query.document, query.position, symbol.name);
    if (local) {
      return local;
    }
  }

  if (query.workspaceRoots.length === 0) {
    return null;
  }

  const results: Location[] = [];
  const seen = new Set<string>();
  const push = (location: Location): void => {
    const key = locationKey(location.uri, location.range.start.line, location.range.start.character);
    if (!seen.has(key)) {
      seen.add(key);
      results.push(location);
    }
  };

  queryWorkspaceDefinitions({
    symbolName: symbol.name,
    currentDocumentUri: query.document.uri,
    workspaceRoots: query.workspaceRoots,
    openDocuments: query.openDocuments,
    excludedDirNames: query.excludedDirNames,
  }).forEach(push);

  const openTextByUri = new Map(query.openDocuments.map((document) => [document.uri, document.getText()]));
  const pattern = buildSymbolPattern(symbol.name);
  const seenFiles = new Set<string>();

  for (const root of query.workspaceRoots) {
    for (const filePath of collectSacFiles(root, query.excludedDirNames)) {
      const uri = pathToFileURL(filePath).toString();
      if (seenFiles.has(uri)) {
        continue;
      }
      seenFiles.add(uri);

      let text = openTextByUri.get(uri);
      if (text === undefined) {
        try {
          text = fs.readFileSync(filePath, "utf8");
        } catch {
          continue;
        }
      }

      // A throwaway TextDocument gives O(log n) offset-to-position lookups.
      const fileDocument = TextDocument.create(uri, "sac", 0, text);
      pattern.lastIndex = 0;
      for (let match = pattern.exec(text); match; match = pattern.exec(text)) {
        push({ uri, range: { start: fileDocument.positionAt(match.index), end: fileDocument.positionAt(match.index + match[0].length) } });
      }
    }
  }

  return results.length > 0 ? results : null;
}
