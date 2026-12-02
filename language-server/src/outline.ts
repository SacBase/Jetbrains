/**
 * textDocument/documentSymbol: reuses the VS Code outline extractor through the `vscode` shim and
 * adds the type definitions it does not cover (structs with their fields, typedefs).
 */
import type { TextDocument } from "vscode-languageserver-textdocument";
import type { DocumentSymbol as LspDocumentSymbol, Range as LspRange } from "vscode-languageserver/node";
import { SymbolKind } from "vscode-languageserver/node";

import { extractOutlineSymbols } from "$extension/fallback/parser/symbolExtractor";
import { findMatchingBrace, maskNonCodeText } from "$util/sourceFile";

import { formatSignature, parseSource } from "./sourceModel";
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

  // Brace depth before each offset, so nested structs are handled by their parent.
  const depth: number[] = new Array(masked.length + 1);
  for (let index = 0, level = 0; index <= masked.length; index += 1) {
    depth[index] = level;
    if (masked[index] === "{") level += 1;
    else if (masked[index] === "}") level = Math.max(0, level - 1);
  }

  /** A struct whose `struct` keyword is at `start`: fields, nested structs and the fields they declare. */
  const structSymbol = (start: number, name: string, nameStart: number, openBrace: number): LspDocumentSymbol => {
    const closeBrace = findMatchingBrace(text, openBrace, masked);
    const semicolon = masked.indexOf(";", closeBrace);
    const end = semicolon >= 0 && masked.slice(closeBrace + 1, semicolon).trim() === "" ? semicolon + 1 : closeBrace + 1;
    const bodyStart = openBrace + 1;
    const bodyDepth = depth[bodyStart];
    const children: LspDocumentSymbol[] = [];

    // Nested struct definitions directly in this body. Their bodies are blanked below, so
    // `struct Inner { ... } inner;` reads as a field `inner` of type `struct Inner`.
    let flat = masked.slice(bodyStart, closeBrace);
    const nestedPattern = /\bstruct\s+([A-Za-z_]\w*)\s*\{/g;
    for (let nested = nestedPattern.exec(flat); nested; nested = nestedPattern.exec(flat)) {
      const nestedStart = bodyStart + nested.index;
      if (depth[nestedStart] !== bodyDepth) {
        continue;
      }
      const nestedOpen = nestedStart + nested[0].lastIndexOf("{");
      const nestedNameStart = nestedStart + nested[0].indexOf(nested[1], "struct".length);
      const child = structSymbol(nestedStart, nested[1], nestedNameStart, nestedOpen);
      children.push(child);
      const nestedClose = findMatchingBrace(text, nestedOpen, masked);
      flat = flat.slice(0, nestedOpen - bodyStart) + " ".repeat(nestedClose - nestedOpen + 1) + flat.slice(nestedClose + 1 - bodyStart);
      nestedPattern.lastIndex = nestedClose + 1 - bodyStart;
    }

    const fieldPattern = new RegExp(STRUCT_FIELD_PATTERN.source, STRUCT_FIELD_PATTERN.flags);
    for (let field = fieldPattern.exec(flat); field; field = fieldPattern.exec(flat)) {
      const fieldNameStart = bodyStart + field.index + field[0].lastIndexOf(field[2]);
      const fieldStart = bodyStart + field.index + (field[0].length - field[0].trimStart().length);
      children.push({
        name: field[2],
        detail: field[1].trim().replace(/\s+/g, " "),
        kind: SymbolKind.Field,
        range: range(fieldStart, bodyStart + field.index + field[0].length),
        selectionRange: range(fieldNameStart, fieldNameStart + field[2].length),
      });
    }
    children.sort((left, right) => left.selectionRange.start.line - right.selectionRange.start.line || left.selectionRange.start.character - right.selectionRange.start.character);

    return {
      name,
      detail: "struct",
      kind: SymbolKind.Struct,
      range: range(start, end),
      selectionRange: range(nameStart, nameStart + name.length),
      children,
    };
  };

  const structPattern = new RegExp(STRUCT_DEFINITION_PATTERN.source, STRUCT_DEFINITION_PATTERN.flags);
  for (let match = structPattern.exec(masked); match; match = structPattern.exec(masked)) {
    const start = match.index + (match[0].length - match[0].trimStart().length);
    if (depth[start] !== 0) {
      continue; // nested: listed under its parent
    }
    const name = match[1];
    const nameStart = match.index + match[0].indexOf(name, match[0].indexOf("struct") + "struct".length);
    symbols.push(structSymbol(start, name, nameStart, match.index + match[0].lastIndexOf("{")));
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

  // Functions the shared extractor misses, such as ones with a type-pattern guard
  // (`double f(double[x] a) | x > 0 {`).
  const text = document.getText();
  const masked = maskNonCodeText(text);
  for (const fn of parseSource(text).functions) {
    const start = document.positionAt(fn.offset);
    if (all.some((symbol) => symbol.name === fn.name && symbol.selectionRange.start.line === start.line)) {
      continue;
    }
    const lineStart = text.lastIndexOf("\n", fn.offset - 1) + 1;
    const openBrace = fn.external ? -1 : masked.indexOf("{", fn.offset);
    const closeBrace = fn.external
      ? masked.indexOf(";", fn.offset) // a declaration ends at its `;`
      : openBrace >= 0
        ? findMatchingBrace(text, openBrace, masked)
        : fn.offset + fn.name.length;
    all.push({
      name: fn.name,
      detail: formatSignature(fn),
      kind: SymbolKind.Function,
      range: { start: document.positionAt(lineStart), end: document.positionAt(closeBrace + 1) },
      selectionRange: { start, end: document.positionAt(fn.offset + fn.name.length) },
      children: [],
    });
  }

  return all.sort((left, right) => left.range.start.line - right.range.start.line || left.range.start.character - right.range.start.character);
}
