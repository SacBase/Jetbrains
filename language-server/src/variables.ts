/**
 * Local variable navigation (go to definition, find usages, hover, completion) without compiler
 * support.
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

import { skipSwallowedHeader } from "./sourceModel";

export interface FunctionSpan {
  /** Offset of the function name in the header. */
  headerStart: number;
  /** Offsets of the parameter list, exclusive of the parentheses. */
  paramsStart: number;
  paramsEnd: number;
  /** Offset of the closing brace of the body. */
  bodyEnd: number;
}

export type IntroductionKind = "parameter" | "assignment" | "declaration" | "generator" | "comprehension";

/** One place where a variable comes into existence. */
export interface Introduction {
  /** Offset of the variable name. */
  offset: number;
  kind: IntroductionKind;
  /** Written type, for parameters and declarations (`int[.]`, `struct Point`). */
  declaredType?: string;
  /** Right-hand side of an assignment, for type inference (`iota(5)`). */
  expression?: string;
  /** For generator / comprehension indices: whether the name is a whole index vector (`iv`) or one component (`i` in `[i, j]`). */
  vectorIndex?: boolean;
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
export function findEnclosingFunction(masked: string, text: string, offset: number): FunctionSpan | null {
  const pattern = cloneRegex(FUNCTION_DEFINITION_CAPTURE_PATTERN);
  let best: FunctionSpan | null = null;

  for (let match = pattern.exec(masked); match; match = pattern.exec(masked)) {
    if (skipSwallowedHeader(pattern, match)) {
      continue;
    }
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

/** Text from [from] up to (not including) the next top-level `;`. */
function statementRest(masked: string, from: number, end: number): string {
  let depth = 0;
  for (let index = from; index < end; index += 1) {
    const char = masked[index];
    if (char === "(" || char === "[" || char === "{") {
      depth += 1;
    } else if (char === ")" || char === "]" || char === "}") {
      depth -= 1;
      if (depth < 0) {
        return masked.slice(from, index);
      }
    } else if (char === ";" && depth === 0) {
      return masked.slice(from, index);
    }
  }
  return masked.slice(from, end);
}

/**
 * Every place where [name] (or, with `name` undefined, any identifier) is introduced inside [span].
 */
export function findIntroductions(masked: string, span: FunctionSpan, name?: string): (Introduction & { name: string })[] {
  const id = name !== undefined ? escapeRegExp(name) : "[A-Za-z_]\\w*";
  const found: (Introduction & { name: string })[] = [];
  const bodyStart = span.paramsEnd;
  const bodyEnd = span.bodyEnd;
  const scan = (pattern: RegExp, from: number, to: number, handle: (match: RegExpExecArray, regionStart: number) => void): void => {
    const region = masked.slice(from, to);
    for (let match = pattern.exec(region); match; match = pattern.exec(region)) {
      handle(match, from);
    }
  };

  // Parameters: `int[.] a, int b`.
  scan(new RegExp(`([^,]*?)\\b(${id})\\s*(?=,|$)`, "g"), span.paramsStart, span.paramsEnd, (match, from) => {
    const declaredType = match[1].trim();
    if (declaredType.length > 0) {
      found.push({ name: match[2], offset: from + match.index + match[0].lastIndexOf(match[2]), kind: "parameter", declaredType });
    }
  });

  // Assignments: `x = ...`, `x += ...` (but not `==`). Generator bindings `iv=[i,j]` count too.
  scan(new RegExp(`(?<![\\w.])(${id})\\s*([-+*/%]?)=(?!=)`, "g"), bodyStart, bodyEnd, (match, from) => {
    const offset = from + match.index;
    const before = masked.slice(Math.max(bodyStart, offset - 64), offset);
    if (/\b(?:struct|typedef|objdef)\s+[\w\[\].,:]*\s*$/.test(before)) {
      return;
    }
    const expression = match[2] ? undefined : statementRest(masked, from + match.index + match[0].length, bodyEnd).trim();
    found.push({ name: match[1], offset, kind: "assignment", expression });
  });

  // Declarations: `int[.] x;` / `struct Point p;`.
  scan(new RegExp(`(?<![\\w.])((?:struct\\s+)?[A-Za-z_][\\w\\[\\].,:]*)\\s+(${id})\\s*;`, "g"), bodyStart, bodyEnd, (match, from) => {
    if (/^(?:return|else|do)$/.test(match[1])) {
      return;
    }
    found.push({ name: match[2], offset: from + match.index + match[0].lastIndexOf(match[2]), kind: "declaration", declaredType: match[1] });
  });

  // With-loop generators: `(lb <= iv < ub)`, `([0] <= [i, j] < shp)`, `(. <= iv=[i] < .)`.
  scan(/<=?\s*(\[[^\][;]*\]|[A-Za-z_]\w*)\s*(?:=\s*(\[[^\][;]*\])\s*)?<=?/g, bodyStart, bodyEnd, (match, from) => {
    const addAll = (group: string | undefined, vectorIndex: boolean): void => {
      if (!group) {
        return;
      }
      const groupOffset = from + match.index + match[0].indexOf(group);
      const names = new RegExp(`\\b(${id})\\b`, "g");
      for (let inner = names.exec(group); inner; inner = names.exec(group)) {
        found.push({ name: inner[1], offset: groupOffset + inner.index, kind: "generator", vectorIndex });
      }
    };
    addAll(match[1], !match[1].startsWith("["));
    addAll(match[2], false);
  });

  // Tensor comprehensions: `{ iv -> ... }`, `{ [i, j] -> ... }`.
  scan(/\{\s*(\[[^\][;]*\]|[A-Za-z_]\w*)\s*->/g, bodyStart, bodyEnd, (match, from) => {
    const group = match[1];
    const groupOffset = from + match.index + match[0].indexOf(group);
    const names = new RegExp(`\\b(${id})\\b`, "g");
    for (let inner = names.exec(group); inner; inner = names.exec(group)) {
      found.push({ name: inner[1], offset: groupOffset + inner.index, kind: "comprehension", vectorIndex: !group.startsWith("[") });
    }
  });

  return found.sort((left, right) => left.offset - right.offset);
}

/**
 * The introduction that defines the variable at [position]: the earliest one before the cursor,
 * or the first one when the cursor sits before all of them. Null when the identifier is not a
 * local of the enclosing function (then it is probably a function or a global).
 */
export function resolveVariable(document: TextDocument, position: Position, name: string): (Introduction & { name: string }) | null {
  const text = document.getText();
  const offset = document.offsetAt(position);
  const masked = maskNonCodeText(text);
  const span = findEnclosingFunction(masked, text, offset);
  if (!span) {
    return null;
  }

  const introductions = findIntroductions(masked, span, name);
  return introductions.find((candidate) => candidate.offset <= offset) ?? introductions[0] ?? null;
}

/**
 * Definition of the local variable or parameter at [position].
 */
export function findVariableDefinition(document: TextDocument, position: Position, name: string): Location | null {
  const introduction = resolveVariable(document, position, name);
  if (!introduction) {
    return null;
  }

  return {
    uri: document.uri,
    range: { start: document.positionAt(introduction.offset), end: document.positionAt(introduction.offset + name.length) },
  };
}

/**
 * Locals visible at [offset]: everything introduced in the enclosing function before the cursor
 * (the first introduction of each name, as that is its definition).
 */
export function listLocals(document: TextDocument, offset: number): Map<string, Introduction> {
  const text = document.getText();
  const masked = maskNonCodeText(text);
  const span = findEnclosingFunction(masked, text, offset);
  const locals = new Map<string, Introduction>();
  if (!span) {
    return locals;
  }

  for (const introduction of findIntroductions(masked, span)) {
    if (introduction.offset < offset && !locals.has(introduction.name)) {
      locals.set(introduction.name, introduction);
    }
  }
  return locals;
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
