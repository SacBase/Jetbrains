/**
 * textDocument/documentSymbol: reuses the VS Code outline extractor through the `vscode` shim and
 * adds the type definitions it does not cover (structs with their fields, typedefs).
 */
import type { TextDocument } from "vscode-languageserver-textdocument";
import type { DocumentSymbol as LspDocumentSymbol, Range as LspRange } from "vscode-languageserver/node";
import { SymbolKind } from "vscode-languageserver/node";

import { extractOutlineSymbols } from "$extension/fallback/parser/symbolExtractor";
import { findMatchingBrace, maskNonCodeText } from "$util/sourceFile";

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

/** Struct definitions (`struct Point { int x; int y; };`, not uses such as `struct Point p`). */
const STRUCT_DEFINITION_PATTERN = /^[ \t]*struct\s+([A-Za-z_]\w*)\s*\{/gm;

/** Struct fields: `int[2,3] v;` -> type and name. */
const STRUCT_FIELD_PATTERN = /([A-Za-z_][\w\[\]\s.,:*>]*?)\s+([A-Za-z_]\w*)\s*;/g;

/** `typedef double[2] complex;` and `external typedef string;`. */
const TYPEDEF_PATTERN = /^[ \t]*(external\s+)?typedef\s+(?:([^;]*?)\s+)?([A-Za-z_]\w*)\s*;/gm;

/**
 * Structs (with their fields as children) and typedefs, which the shared extractor skips.
 */
export function extractTypeSymbols(document: TextDocument): LspDocumentSymbol[] {
  const text = document.getText();
  const masked = maskNonCodeText(text);
  const symbols: LspDocumentSymbol[] = [];
  const range = (start: number, end: number): LspRange => ({ start: document.positionAt(start), end: document.positionAt(end) });

  const structPattern = new RegExp(STRUCT_DEFINITION_PATTERN.source, STRUCT_DEFINITION_PATTERN.flags);
  for (let match = structPattern.exec(masked); match; match = structPattern.exec(masked)) {
    const name = match[1];
    const nameStart = match.index + match[0].indexOf(name, match[0].indexOf("struct") + "struct".length);
    const openBrace = match.index + match[0].lastIndexOf("{");
    const closeBrace = findMatchingBrace(text, openBrace, masked);
    const semicolon = masked.indexOf(";", closeBrace);
    const end = semicolon >= 0 && masked.slice(closeBrace + 1, semicolon).trim() === "" ? semicolon + 1 : closeBrace + 1;

    const fields: LspDocumentSymbol[] = [];
    const body = masked.slice(openBrace + 1, closeBrace);
    const fieldPattern = new RegExp(STRUCT_FIELD_PATTERN.source, STRUCT_FIELD_PATTERN.flags);
    for (let field = fieldPattern.exec(body); field; field = fieldPattern.exec(body)) {
      const fieldNameStart = openBrace + 1 + field.index + field[0].lastIndexOf(field[2]);
      const fieldStart = openBrace + 1 + field.index + (field[0].length - field[0].trimStart().length);
      fields.push({
        name: field[2],
        detail: field[1].trim(),
        kind: SymbolKind.Field,
        range: range(fieldStart, openBrace + 1 + field.index + field[0].length),
        selectionRange: range(fieldNameStart, fieldNameStart + field[2].length),
      });
    }

    symbols.push({
      name,
      detail: "struct",
      kind: SymbolKind.Struct,
      range: range(match.index + (match[0].length - match[0].trimStart().length), end),
      selectionRange: range(nameStart, nameStart + name.length),
      children: fields,
    });
  }

  const typedefPattern = new RegExp(TYPEDEF_PATTERN.source, TYPEDEF_PATTERN.flags);
  for (let match = typedefPattern.exec(masked); match; match = typedefPattern.exec(masked)) {
    const name = match[3];
    const nameStart = match.index + match[0].lastIndexOf(name);
    const statementStart = match.index + (match[0].length - match[0].trimStart().length);
    const definedAs = match[2]?.trim();
    symbols.push({
      name,
      detail: match[1] ? "external typedef" : definedAs ? `typedef ${definedAs}` : "typedef",
      kind: SymbolKind.TypeParameter,
      range: range(statementStart, match.index + match[0].length),
      selectionRange: range(nameStart, nameStart + name.length),
    });
  }

  return symbols;
}

/**
 * Builds the outline (structure view) for a SaC document, in source order.
 */
export function provideDocumentSymbols(document: TextDocument): LspDocumentSymbol[] {
  // The extractor is typed against `vscode.TextDocument` but only calls getText() and positionAt().
  const symbols = extractOutlineSymbols(document as unknown as Parameters<typeof extractOutlineSymbols>[0]);
  const all = [...(symbols as unknown as DocumentSymbol[]).map(toLspSymbol), ...extractTypeSymbols(document)];

  return all.sort((left, right) => left.range.start.line - right.range.start.line || left.range.start.character - right.range.start.character);
}
