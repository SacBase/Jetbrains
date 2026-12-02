/**
 * Completion for `#pragma`: the pragma itself (only where sac2c accepts one), the pragma names
 * allowed at that place, and the function vocabulary of `wlcomp` and `gpukernel`.
 *
 * The places and names follow `handle_pragmas` in sac2c's parser (scanparse/parser.c): every
 * caller passes a pragma type that decides which names are allowed. The `wlcomp` vocabulary comes
 * from wltransform/wlpragma_funs.mac and concurrent/scheduling.c, the `gpukernel` one from
 * cuda/gpukernel_funs.mac. Where the SaC 2.0 syntax page disagrees with the parser (`cachesim`,
 * pragmas on `external objdef`, the BvL0/Ubv/NoBlocking wlcomp functions), the parser wins.
 *
 * The place is found by looking at the code before the cursor, like the rest of completion: no
 * full parse, so an unrecognized place offers no `#pragma` and all names after `#pragma`.
 */
import type { CompletionItem, Range } from "vscode-languageserver/node";
import { CompletionItemKind, InsertTextFormat, MarkupKind } from "vscode-languageserver/node";

/** The places where sac2c's parser reads pragmas (its `enum pragma_type`). */
export type PragmaSlot = "global" | "fundec" | "fundef" | "typedef" | "withloop" | "generator" | "block" | "call";

interface PragmaSpec {
  name: string;
  /** How the argument looks, shown as the item's detail; empty when there is none. */
  argument: string;
  /** Text after the name, as a snippet; empty when there is no argument. */
  argumentSnippet: string;
  /** Plain-text fallback of `argumentSnippet` for clients without snippet support. */
  argumentText: string;
  /** Only these may appear twice in one place; sac2c reports "conflicting definitions" otherwise. */
  isRepeatable: boolean;
  slots: PragmaSlot[];
  documentation: string;
}

const STRING_ARGUMENT = { argumentSnippet: ' "$1"', argumentText: ' ""' };
const NUMS_ARGUMENT = { argumentSnippet: " [$1]", argumentText: " []" };
const NO_ARGUMENT = { argument: "", argumentSnippet: "", argumentText: "" };

const PRAGMAS: PragmaSpec[] = [
  { name: "linkname", argument: '"c_name"', ...STRING_ARGUMENT, isRepeatable: false, slots: ["fundec", "fundef"], documentation: "Name of the C function that implements this function." },
  { name: "cudalinkname", argument: '"c_name"', ...STRING_ARGUMENT, isRepeatable: false, slots: ["fundec"], documentation: "Name of the CUDA implementation of this external function." },
  { name: "linkwith", argument: '"library"', ...STRING_ARGUMENT, isRepeatable: true, slots: ["fundec", "typedef"], documentation: "External library to link with (`-l`); may be given more than once." },
  { name: "linkobj", argument: '"file.o"', ...STRING_ARGUMENT, isRepeatable: true, slots: ["fundec", "typedef"], documentation: "Object file to link with; may be given more than once." },
  { name: "header", argument: '"file.h" or "<file.h>"', ...STRING_ARGUMENT, isRepeatable: true, slots: ["fundec", "fundef", "typedef"], documentation: "C header that declares this symbol; `\"<stdio.h>\"` is included as a system header." },
  { name: "linksign", argument: "[nums]", ...NUMS_ARGUMENT, isRepeatable: false, slots: ["fundec"], documentation: "Position of each result and argument in the C signature, one number per parameter." },
  { name: "refcounting", argument: "[nums]", ...NUMS_ARGUMENT, isRepeatable: false, slots: ["fundec"], documentation: "Results and arguments (by position) that the C function reference-counts itself." },
  { name: "gpumem", argument: "[nums]", ...NUMS_ARGUMENT, isRepeatable: false, slots: ["fundec"], documentation: "Results and arguments (by position) that live in GPU memory." },
  { name: "sacarg", argument: "[nums]", ...NUMS_ARGUMENT, isRepeatable: false, slots: ["fundec"], documentation: "Results and arguments (by position) passed as `SACarg` to the C function." },
  { name: "refcountdots", ...NO_ARGUMENT, isRepeatable: true, slots: ["fundec"], documentation: "Reference-count the variable arguments (`...`) too." },
  { name: "effect", argument: "Obj, Module::Obj", argumentSnippet: " $1", argumentText: " ", isRepeatable: false, slots: ["fundec"], documentation: "Global objects (objdefs) this function reads or changes." },
  { name: "noinline", ...NO_ARGUMENT, isRepeatable: true, slots: ["fundec", "fundef"], documentation: "Never inline this function." },
  { name: "copyfun", argument: '"c_function"', ...STRING_ARGUMENT, isRepeatable: false, slots: ["typedef"], documentation: "C function that copies a value of this external type." },
  { name: "freefun", argument: '"c_function"', ...STRING_ARGUMENT, isRepeatable: false, slots: ["typedef"], documentation: "C function that frees a value of this external type." },
  { name: "ctype", argument: '"c_type"', ...STRING_ARGUMENT, isRepeatable: false, slots: ["typedef"], documentation: "C type that represents this external type." },
  { name: "wlcomp", argument: "Cubes() | Scheduling(…, …) | …", argumentSnippet: " $1", argumentText: " ", isRepeatable: false, slots: ["withloop"], documentation: "How sac2c compiles this with-loop (segmentation and scheduling)." },
  { name: "nocuda", ...NO_ARGUMENT, isRepeatable: true, slots: ["withloop"], documentation: "Do not turn this with-loop into a CUDA kernel." },
  { name: "safe", ...NO_ARGUMENT, isRepeatable: true, slots: ["global", "block", "call", "withloop"], documentation: "Leave out the runtime checks here (whole file at the top, a block, a with-loop or a call)." },
  { name: "gpukernel", argument: "GridBlock(num, Gen)", argumentSnippet: " GridBlock(${1:1}, ${2:Gen})", argumentText: " GridBlock(", isRepeatable: false, slots: ["generator"], documentation: "How this generator is mapped onto a CUDA grid." },
];

const SLOT_NAMES: Record<PragmaSlot, string> = {
  global: "top of the file",
  fundec: "external function declaration",
  fundef: "function definition",
  typedef: "external type",
  withloop: "with-loop",
  generator: "with-loop generator",
  block: "block",
  call: "function call",
};

// ---------------------------------------------------------------------------------------------
// Where is the cursor?
// ---------------------------------------------------------------------------------------------

/** Keywords followed by `(` that are not function calls. */
const NON_CALL_KEYWORDS = new Set(["if", "while", "for", "with", "return", "genarray", "modarray", "fold", "foldfix", "propagate"]);

/** Removes preprocessor lines and pragmas, keeping the length. */
function withoutDirectives(code: string): string {
  return code.replace(/#[^\n]*/g, (directive) => " ".repeat(directive.length));
}

function braceDepth(code: string): number {
  let depth = 0;
  for (const char of code) {
    if (char === "{") depth += 1;
    if (char === "}") depth = Math.max(0, depth - 1);
  }
  return depth;
}

/** Offset of the `(` that matches the `)` at `closeOffset`, or -1. */
function matchingOpenParen(code: string, closeOffset: number): number {
  let depth = 0;
  for (let index = closeOffset; index >= 0; index -= 1) {
    const char = code[index];
    if (char === ")") depth += 1;
    if (char === "(") depth -= 1;
    if (depth === 0) return index;
  }
  return -1;
}

/** The statement or declaration that ends at `end` (exclusive), from the previous `;`, `{` or `}`. */
function statementBefore(code: string, end: number): string {
  const start = Math.max(code.lastIndexOf(";", end - 1), code.lastIndexOf("{", end - 1), code.lastIndexOf("}", end - 1)) + 1;
  return code.slice(start, end).trim();
}

function slotAfterSemicolon(code: string, semicolonOffset: number): PragmaSlot | null {
  const declaration = statementBefore(code, semicolonOffset);
  const isExternalType = /^external\s+(typedef|classtype)\b/.test(declaration);
  if (isExternalType) return "typedef";
  const isExternalObject = /^external\s+objdef\b/.test(declaration);
  if (isExternalObject) return null;
  const isFunctionDeclaration = /^(external|specialize)\b/.test(declaration) && declaration.includes("(");
  return isFunctionDeclaration ? "fundec" : null;
}

function slotAfterOpenBrace(code: string, braceOffset: number): PragmaSlot | null {
  const beforeBrace = code.slice(0, braceOffset).trimEnd();
  const isWithLoop = /\bwith$/.test(beforeBrace);
  if (isWithLoop) return "withloop";
  // Statement blocks follow `)` (functions, if/while/for, generators), `else` and `do`.
  const isStatementBlock = beforeBrace.endsWith(")") || /\b(else|do)$/.test(beforeBrace);
  return isStatementBlock ? "block" : null;
}

function slotAfterCloseParen(code: string, parenOffset: number): PragmaSlot | null {
  const isTopLevel = braceDepth(code.slice(0, parenOffset)) === 0;
  if (isTopLevel) {
    // Between a function definition's signature and its body.
    const declaration = statementBefore(code, parenOffset + 1);
    const isDeclarationKeyword = /^(external|specialize|typedef|objdef|use|import|export|provide|module|class)\b/.test(declaration);
    return isDeclarationKeyword ? null : "fundef";
  }

  const openOffset = matchingOpenParen(code, parenOffset);
  if (openOffset < 0) return null;
  const beforeParen = code.slice(0, openOffset).trimEnd();
  const calledName = /([A-Za-z_]\w*)$/.exec(beforeParen)?.[1];
  const isCall = calledName !== undefined && !NON_CALL_KEYWORDS.has(calledName);
  if (isCall) return "call";

  // A generator `(lower <= iv < upper)` opens a with-loop part.
  const isPartStart = /[{;}]$/.test(beforeParen);
  const hasBounds = code.slice(openOffset, parenOffset).includes("<");
  return isPartStart && hasBounds ? "generator" : null;
}

/** The pragma place at `offset` in comment- and string-masked code, or null when it is not one. */
export function pragmaSlotAt(masked: string, offset: number): PragmaSlot | null {
  const code = withoutDirectives(masked.slice(0, offset));
  const trimmed = code.trimEnd();
  if (!trimmed) return "global";

  const lastOffset = trimmed.length - 1;
  switch (trimmed[lastOffset]) {
    case ";":
      return slotAfterSemicolon(trimmed, lastOffset);
    case "{":
      return slotAfterOpenBrace(trimmed, lastOffset);
    case ")":
      return slotAfterCloseParen(trimmed, lastOffset);
    default:
      return null;
  }
}

// ---------------------------------------------------------------------------------------------
// Items
// ---------------------------------------------------------------------------------------------

function pragmaDocumentation(spec: PragmaSpec): { kind: typeof MarkupKind.Markdown; value: string } {
  const places = spec.slots.map((slot) => SLOT_NAMES[slot]).join(", ");
  const usage = `#pragma ${spec.name}${spec.argument ? ` ${spec.argument}` : ""}`;
  return { kind: MarkupKind.Markdown, value: `\`${usage}\`\n\n${spec.documentation}\n\nAllowed on: ${places}.` };
}

/** Names already given in this place that may not be repeated. */
function pragmasAlreadyGiven(placeText: string): Set<string> {
  const given = [...placeText.matchAll(/#\s*pragma\s+([A-Za-z_]\w*)/g)].map((match) => match[1]);
  return new Set(given.filter((name) => !PRAGMAS.find((spec) => spec.name === name)?.isRepeatable));
}

/** The text between the code before the place and the cursor: the pragmas already written there. */
function placeText(masked: string, text: string, offset: number): string {
  const code = withoutDirectives(masked.slice(0, offset)).trimEnd();
  return text.slice(code.length, offset);
}

function pragmaItem(spec: PragmaSpec, prefix: string, range: Range, hasSnippets: boolean, sortGroup: number): CompletionItem {
  const argument = hasSnippets ? spec.argumentSnippet : spec.argumentText;
  return {
    label: `${prefix}${spec.name}`,
    kind: CompletionItemKind.Keyword,
    detail: spec.argument || undefined,
    documentation: pragmaDocumentation(spec),
    filterText: `${prefix}${spec.name}`,
    sortText: `${sortGroup}_${spec.name}`,
    textEdit: { range, newText: `${prefix}${spec.name}${argument}` },
    insertTextFormat: hasSnippets ? InsertTextFormat.Snippet : InsertTextFormat.PlainText,
  };
}

/** After `#pragma `: the names allowed here; all names when the place is unknown. */
function pragmaNameItems(slot: PragmaSlot | null, given: Set<string>, range: Range, hasSnippets: boolean): CompletionItem[] {
  const isAllowed = (spec: PragmaSpec): boolean => slot === null || spec.slots.includes(slot);
  return PRAGMAS.filter((spec) => isAllowed(spec) && !given.has(spec.name)).map((spec) => pragmaItem(spec, "", range, hasSnippets, 0));
}

// ---------------------------------------------------------------------------------------------
// wlcomp / gpukernel arguments
// ---------------------------------------------------------------------------------------------

/** What an argument of a pragma function holds; `chain` and `inner` take the next function. */
type ArgumentKind = "chain" | "scheduler" | "tasksel" | "selfFirst" | "inner" | "value";

interface PragmaFunction {
  name: string;
  /** Argument kinds by position; the last one repeats. Empty when the function takes none. */
  arguments: ArgumentKind[];
  signature: string;
  documentation: string;
}

const WLCOMP_FUNCTIONS: PragmaFunction[] = [
  { name: "Default", arguments: [], signature: "Default", documentation: "Ends the chain: sac2c's default compilation." },
  { name: "All", arguments: [], signature: "All()", documentation: "The whole index space as one segment." },
  { name: "Cubes", arguments: [], signature: "Cubes()", documentation: "Every cube of the generators as its own segment." },
  { name: "ConstSegs", arguments: ["value", "value", "chain"], signature: "ConstSegs([lower], [upper], …, next)", documentation: "Segments given as pairs of lower and upper index vectors (constant generators only)." },
  { name: "Scheduling", arguments: ["scheduler", "chain"], signature: "Scheduling(scheduler, next)", documentation: "Scheduler for the segments; ignored without multithreading." },
  { name: "Tasksel", arguments: ["tasksel", "chain"], signature: "Tasksel(selector, next)", documentation: "Task selector for the segments; ignored without multithreading." },
  { name: "Naive", arguments: [], signature: "Naive()", documentation: "Compile this with-loop naively." },
  { name: "APL", arguments: ["value"], signature: "APL(array, size, cachelevel)", documentation: "Array placement for cache level 1, 2 or 3." },
];

const SCHEDULERS: PragmaFunction[] = [
  { name: "Block", arguments: [], signature: "Block()", documentation: "Constant segments, one block per thread." },
  { name: "Static", arguments: [], signature: "Static()", documentation: "Static scheduling." },
  { name: "Self", arguments: ["selfFirst"], signature: "Self(FirstStatic | FirstDynamic | FirstAutomatic)", documentation: "Self scheduling; the argument decides how the first task is picked." },
  { name: "Affinity", arguments: [], signature: "Affinity()", documentation: "Affinity scheduling." },
];

const TASK_SELECTORS: PragmaFunction[] = [
  { name: "Even", arguments: ["value"], signature: "Even(dimension, tasks_per_thread)", documentation: "Even task distribution along a dimension." },
  { name: "Factoring", arguments: ["value"], signature: "Factoring(dimension)", documentation: "Factoring task distribution along a dimension." },
];

const SELF_FIRST_TASKS: PragmaFunction[] = ["FirstStatic", "FirstDynamic", "FirstAutomatic"].map((name) => ({
  name,
  arguments: [],
  signature: name,
  documentation: "How Self scheduling picks the first task.",
}));

const GRID_BLOCK: PragmaFunction = { name: "GridBlock", arguments: ["value", "inner"], signature: "GridBlock(grid_dims, inner)", documentation: "Number of grid dimensions; the rest of the index space goes into blocks." };

const GPUKERNEL_FUNCTIONS: PragmaFunction[] = [
  { name: "Gen", arguments: [], signature: "Gen", documentation: "Ends the chain: the generator itself." },
  { name: "ShiftLB", arguments: ["inner"], signature: "ShiftLB(inner)", documentation: "Shift the lower bound to zero." },
  { name: "CompressGrid", arguments: ["value", "inner"], signature: "CompressGrid([0/1, …], inner)", documentation: "Compress the grid in the dimensions marked 1." },
  { name: "Permute", arguments: ["value", "inner"], signature: "Permute([permutation], inner)", documentation: "Permute the dimensions." },
  { name: "FoldLast2", arguments: ["inner"], signature: "FoldLast2(inner)", documentation: "Fold the last two dimensions into one." },
  { name: "SplitLast", arguments: ["value", "inner"], signature: "SplitLast(num, inner)", documentation: "Split the last dimension in two." },
  { name: "PadLast", arguments: ["value", "inner"], signature: "PadLast(num, inner)", documentation: "Pad the last dimension to a multiple of num." },
];

const FUNCTIONS_BY_KIND: Record<ArgumentKind, PragmaFunction[]> = {
  chain: WLCOMP_FUNCTIONS,
  scheduler: SCHEDULERS,
  tasksel: TASK_SELECTORS,
  selfFirst: SELF_FIRST_TASKS,
  inner: GPUKERNEL_FUNCTIONS,
  value: [],
};

const ALL_FUNCTIONS = [...WLCOMP_FUNCTIONS, ...SCHEDULERS, ...TASK_SELECTORS, ...SELF_FIRST_TASKS, GRID_BLOCK, ...GPUKERNEL_FUNCTIONS];

/**
 * What the argument text of `#pragma wlcomp` / `gpukernel` expects at its end: the innermost
 * open call and the argument position decide it. Inside `[...]` nothing is expected.
 */
function expectedArgumentKind(pragma: "wlcomp" | "gpukernel", argumentText: string): ArgumentKind {
  const openCalls: { name: string; argumentIndex: number }[] = [];
  let bracketDepth = 0;
  for (const match of argumentText.matchAll(/([A-Za-z_]\w*)\s*\(|[()[\],]/g)) {
    const token = match[0];
    if (match[1] !== undefined) openCalls.push({ name: match[1], argumentIndex: 0 });
    else if (token === ")") openCalls.pop();
    else if (token === "[") bracketDepth += 1;
    else if (token === "]") bracketDepth = Math.max(0, bracketDepth - 1);
    else if (token === "," && bracketDepth === 0 && openCalls.length > 0) openCalls[openCalls.length - 1].argumentIndex += 1;
  }

  const isInsideVector = bracketDepth > 0;
  if (isInsideVector) return "value";
  const innermost = openCalls[openCalls.length - 1];
  if (innermost === undefined) return pragma === "wlcomp" ? "chain" : "inner";

  const known = ALL_FUNCTIONS.find((fn) => fn.name === innermost.name);
  if (known === undefined || known.arguments.length === 0) return "value";
  const lastKind = known.arguments[known.arguments.length - 1];
  return known.arguments[innermost.argumentIndex] ?? lastKind;
}

function functionItem(fn: PragmaFunction, range: Range, hasSnippets: boolean): CompletionItem {
  const isBareName = fn.signature === fn.name;
  const takesArguments = fn.arguments.length > 0;
  let newText = isBareName ? fn.name : `${fn.name}()`;
  if (takesArguments) newText = hasSnippets ? `${fn.name}($1)` : `${fn.name}(`;
  return {
    label: fn.name,
    kind: isBareName ? CompletionItemKind.Constant : CompletionItemKind.Function,
    detail: fn.signature,
    documentation: fn.documentation,
    textEdit: { range, newText },
    insertTextFormat: hasSnippets ? InsertTextFormat.Snippet : InsertTextFormat.PlainText,
  };
}

function pragmaArgumentItems(pragma: "wlcomp" | "gpukernel", argumentText: string, range: Range, hasSnippets: boolean): CompletionItem[] {
  const isPragmaStart = argumentText.trim() === "" || /^\s*[A-Za-z_]\w*$/.test(argumentText);
  if (pragma === "gpukernel" && isPragmaStart) return [functionItem(GRID_BLOCK, range, hasSnippets)];
  const kind = expectedArgumentKind(pragma, argumentText);
  return FUNCTIONS_BY_KIND[kind].map((fn) => functionItem(fn, range, hasSnippets));
}

// ---------------------------------------------------------------------------------------------
// Entry point
// ---------------------------------------------------------------------------------------------

export interface PragmaCompletionRequest {
  /** The document text, and the same text with comments and strings masked. */
  text: string;
  masked: string;
  offset: number;
  /** Turns an offset into a position, for the replaced range. */
  positionAt: (offset: number) => Range["start"];
  hasSnippets: boolean;
}

/**
 * Pragma completion at the cursor, or null when the cursor is not on a pragma (the caller then
 * goes on with ordinary completion). `#pragma effect` is left to the caller (it lists objdefs).
 */
export function providePragmaCompletion(request: PragmaCompletionRequest): CompletionItem[] | null {
  const { text, masked, offset, positionAt, hasSnippets } = request;
  const lineStart = text.lastIndexOf("\n", offset - 1) + 1;
  const linePrefix = text.slice(lineStart, offset);
  const rangeFrom = (start: number): Range => ({ start: positionAt(start), end: positionAt(offset) });

  // `#pragma wlcomp Scheduling(` / `#pragma gpukernel GridBlock(1, ` -> that pragma's functions.
  const argumentPragma = /#\s*pragma\s+(wlcomp|gpukernel)\s(.*)$/.exec(linePrefix);
  if (argumentPragma) {
    const argumentText = argumentPragma[2];
    const word = /[A-Za-z_]\w*$/.exec(argumentText)?.[0] ?? "";
    return pragmaArgumentItems(argumentPragma[1] as "wlcomp" | "gpukernel", argumentText, rangeFrom(offset - word.length), hasSnippets);
  }

  // `#pragma na` -> the names allowed at this place.
  const pragmaName = /#\s*pragma\s+([A-Za-z_]\w*)?$/.exec(linePrefix);
  if (pragmaName) {
    const hashOffset = lineStart + pragmaName.index;
    const slot = pragmaSlotAt(masked, hashOffset);
    const given = pragmasAlreadyGiven(placeText(masked, text, hashOffset));
    const word = pragmaName[1] ?? "";
    return pragmaNameItems(slot, given, rangeFrom(offset - word.length), hasSnippets);
  }

  // `#`, `#pr`, `#pragma` being typed -> `#pragma <name>` for each name allowed here, only at a pragma place.
  const directive = /#\s*([A-Za-z_]\w*)?$/.exec(linePrefix);
  if (!directive) {
    // Inside a pragma's argument (`#pragma linkname "…`) ordinary completion does not fit either.
    const isInsidePragma = /#\s*pragma\b/.test(linePrefix);
    return isInsidePragma ? [] : null;
  }
  const hashOffset = lineStart + directive.index;
  const isPragmaWord = "pragma".startsWith(directive[1] ?? "");
  if (!isPragmaWord) return null;
  const slot = pragmaSlotAt(masked, hashOffset);
  if (slot === null) return [];
  const given = pragmasAlreadyGiven(placeText(masked, text, hashOffset));
  const range = rangeFrom(hashOffset);
  return PRAGMAS.filter((spec) => spec.slots.includes(slot) && !given.has(spec.name)).map((spec) => pragmaItem(spec, "#pragma ", range, hasSnippets, 0));
}
