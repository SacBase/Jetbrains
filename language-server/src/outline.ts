/**
 * textDocument/documentSymbol: reuses the VS Code outline extractor through the `vscode` shim.
 */
import type { TextDocument } from "vscode-languageserver-textdocument";
import type { DocumentSymbol as LspDocumentSymbol, Range as LspRange } from "vscode-languageserver/node";

import { extractOutlineSymbols } from "$extension/fallback/parser/symbolExtractor";

import type { DocumentSymbol, Range } from "./vscodeShim";

function toLspRange(range: Range): LspRange {
  return {
    start: { line: range.start.line, character: range.start.character },
    end: { line: range.end.line, character: range.end.character },
  };
}

function toLspSymbol(symbol: DocumentSymbol): LspDocumentSymbol {
  return {
    name: symbol.name,
    detail: symbol.detail,
    kind: symbol.kind,
    range: toLspRange(symbol.range),
    selectionRange: toLspRange(symbol.selectionRange),
    children: symbol.children.map(toLspSymbol),
  };
}

/**
 * Builds the outline (structure view) for a SaC document.
 */
export function provideDocumentSymbols(document: TextDocument): LspDocumentSymbol[] {
  // The extractor is typed against `vscode.TextDocument` but only calls getText() and positionAt().
  const symbols = extractOutlineSymbols(document as unknown as Parameters<typeof extractOutlineSymbols>[0]);
  return (symbols as unknown as DocumentSymbol[]).map(toLspSymbol);
}
