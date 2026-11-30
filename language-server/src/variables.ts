/**
 * Local variable navigation (go to definition, find usages) without compiler support.
 *
 * SaC has no variable declarations in the usual sense: a variable comes into existence at its first
 * assignment, as a function parameter, or as an index variable of a with-loop generator or tensor
 * comprehension. The "definition" of a variable is therefore the earliest of those within the
 * enclosing function, before the cursor. Nested scopes (with-loop bodies) are not modelled.
 */
import type { TextDocument } from "vscode-languageserver-textdocument";
import type { Location, Position } from "vscode-languageserver/node";

import { CONTROL_OR_RETURN_HEADER_PATTERN, FUNCTION_DEFINITION_CAPTURE_PATTERN } from "$constants/regex";
import { cloneRegex, escapeRegExp } from "$util/regex";
import { findMatchingBrace, maskNonCodeText } from "$util/sourceFile";

interface FunctionSpan {
  /** Offset of the function header (return type line start is not needed). */
  headerStart: number;
  /** Offsets of the parameter list, exclusive of the parentheses. */
  paramsStart: number;
  paramsEnd: number;
  /** Offset of the closing brace of the body. */
  bodyEnd: number;
}

/**
 * True when the identifier at [end] is followed by `(`, i.e. it is used as a function call.
 */
export function isCallSite(text: string, end: number): boolean {
  return /^\s*\(/.test(text.slice(end, end + 64));
}

/**
 * Finds the innermost function whose header or body contains [offset].
 */
function findEnclosingFunction(masked: string, text: string, offset: number): FunctionSpan | null {
  const pattern = cloneRegex(FUNCTION_DEFINITION_CAPTURE_PATTERN);
  let best: FunctionSpan | null = null;

  for (let match = pattern.exec(masked); match; match = pattern.exec(masked)) {
    // `if (...) {`, `while (...) {` etc. look like function headers to the pattern.
    if (CONTROL_OR_RETURN_HEADER_PATTERN.test(match[1])) {
      continue;
    }
    const headerStart = match.index;
    const openBrace = headerStart + match[0].lastIndexOf("{");
    const bodyEnd = findMatchingBrace(text, openBrace, masked);
    if (offset < headerStart || offset > bodyEnd) {
      continue;
    }

    const paramsStart = headerStart + match[0].indexOf("(") + 1;
    const paramsEnd = headerStart + match[0].lastIndexOf(")");
    if (!best || headerStart > best.headerStart) {
      best = { headerStart, paramsStart, paramsEnd, bodyEnd };
    }
  }

  return best;
}

/**
 * Returns the offsets (start of the name) of every place [name] is introduced inside [span].
 */
function findIntroductions(masked: string, span: FunctionSpan, name: string): number[] {
  const id = escapeRegExp(name);
  const offsets: number[] = [];
  const collect = (pattern: RegExp, from: number, to: number, nameOffset: (match: RegExpExecArray) => number): void => {
    const region = masked.slice(from, to);
    for (let match = pattern.exec(region); match; match = pattern.exec(region)) {
      offsets.push(from + nameOffset(match));
    }
  };
  const nameIn = (match: RegExpExecArray): number => match.index + match[0].search(new RegExp(`\\b${id}\\b`));

  // Parameters: `int[.] a, int b` -> the name right before `,` or the end of the list.
  collect(new RegExp(`\\b${id}\\s*(?=,|$)`, "g"), span.paramsStart, span.paramsEnd, (m) => m.index);

  const bodyStart = span.paramsEnd;
  const bodyEnd = span.bodyEnd;

  // Assignments: `x = ...`, `x += ...` (but not `==`), also `iv=[i,j]` inside generators.
  collect(new RegExp(`(?<![\\w.])${id}\\s*(?:[-+*/%]?=)(?!=)`, "g"), bodyStart, bodyEnd, (m) => m.index);

  // Declarations: `int[.] x;` / `int x, y;`.
  collect(new RegExp(`\\b[A-Za-z_][\\w\\[\\].,:]*\\s+(?:[A-Za-z_]\\w*\\s*,\\s*)*${id}\\s*[;,]`, "g"), bodyStart, bodyEnd, nameIn);

  // With-loop generators: `(lb <= iv < ub)`, `([0] <= [i, j] < shp)`.
  collect(new RegExp(`<=?\\s*(?:\\[[^\\]\\[;]*\\b${id}\\b[^\\]\\[;]*\\]|${id})\\s*(?:=\\s*\\[[^\\]]*\\]\\s*)?<=?`, "g"), bodyStart, bodyEnd, nameIn);

  // Tensor comprehensions: `{ iv -> ... }`, `{ [i, j] -> ... }`.
  collect(new RegExp(`\\{\\s*(?:\\[[^\\]\\[;]*\\b${id}\\b[^\\]\\[;]*\\]|${id})\\s*->`, "g"), bodyStart, bodyEnd, nameIn);

  // Generator index vectors bound with `=`: `iv=[i,j]` binds i and j too.
  collect(new RegExp(`[A-Za-z_]\\w*\\s*=\\s*\\[[^\\]\\[;]*\\b${id}\\b[^\\]\\[;]*\\]\\s*<`, "g"), bodyStart, bodyEnd, nameIn);

  return offsets.sort((left, right) => left - right);
}

/**
 * Definition of the local variable or parameter at [position], or null when the identifier is not
 * introduced in the enclosing function (then it is probably a function or a global).
 */
export function findVariableDefinition(document: TextDocument, position: Position, name: string): Location | null {
  const text = document.getText();
  const offset = document.offsetAt(position);
  const masked = maskNonCodeText(text);
  const span = findEnclosingFunction(masked, text, offset);
  if (!span) {
    return null;
  }

  const introductions = findIntroductions(masked, span, name);
  // The earliest introduction before the cursor; if the cursor sits before all of them (or on the
  // first one), the first introduction is the best answer.
  const definition = introductions.find((candidate) => candidate <= offset) ?? introductions[0];
  if (definition === undefined) {
    return null;
  }

  return {
    uri: document.uri,
    range: { start: document.positionAt(definition), end: document.positionAt(definition + name.length) },
  };
}

/**
 * All occurrences of a local variable inside its enclosing function, or null when the identifier
 * is not a local of that function.
 */
export function findVariableReferences(document: TextDocument, position: Position, name: string): Location[] | null {
  const text = document.getText();
  const offset = document.offsetAt(position);
  const masked = maskNonCodeText(text);
  const span = findEnclosingFunction(masked, text, offset);
  if (!span || findIntroductions(masked, span, name).length === 0) {
    return null;
  }

  const locations: Location[] = [];
  const pattern = new RegExp(`(?<![\\w.])${escapeRegExp(name)}\\b(?!\\s*\\()`, "g");
  const region = masked.slice(span.paramsStart, span.bodyEnd);
  for (let match = pattern.exec(region); match; match = pattern.exec(region)) {
    const start = span.paramsStart + match.index;
    locations.push({ uri: document.uri, range: { start: document.positionAt(start), end: document.positionAt(start + name.length) } });
  }

  return locations;
}
