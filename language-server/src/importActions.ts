/**
 * Unused imports (greyed out, with a quick fix to remove them) and a quick fix that imports the
 * module of a called function the file does not reach yet.
 */
import type { CodeAction, Diagnostic, Range, TextEdit } from "vscode-languageserver/node";
import { CodeActionKind, DiagnosticSeverity, DiagnosticTag } from "vscode-languageserver/node";

import { getSymbolAtPosition } from "$lsp-server/methods/textDocument/navigation/symbol";
import { maskNonCodeText } from "$util/sourceFile";

import { type ImportStatement, importStatements, moduleExportsFromSources, moduleIndex, reachableModules, usedIdentifiers } from "./imports";
import { allModuleSymbols, type IntelligenceContext } from "./intelligence";
import { collectCandidates, filterByCall } from "./overloads";
import { installedModules, parseSource } from "./sourceModel";
import { isCallSite } from "./variables";

export const UNUSED_IMPORT_CODE = "sac.unusedImport";

interface UnusedData {
  /** Statement offsets to delete, or the symbol to drop from a list. */
  statementStart: number;
  statementEnd: number;
  symbol?: string;
}

function rangeOf(context: IntelligenceContext, start: number, end: number): Range {
  return { start: context.document.positionAt(start), end: context.document.positionAt(end) };
}

/** What a module makes available: from `sac2c -libstat` when compiled, else from its sources. */
async function moduleExports(context: IntelligenceContext, module: string, index: ReturnType<typeof moduleIndex>): Promise<Set<string>> {
  const compiled = await allModuleSymbols(context.compiler, context.compilerArgs, module);
  return compiled.length > 0 ? new Set(compiled) : moduleExportsFromSources(module, index);
}

/**
 * `use` / `import` entries the file does not need: listed symbols it never mentions, and
 * `M: all` statements where nothing M provides is used. Modules whose contents are unknown
 * (not compiled and no sources found) are never reported.
 */
export async function unusedImportDiagnostics(context: IntelligenceContext): Promise<Diagnostic[]> {
  const text = context.document.getText();
  const all = importStatements(text);
  // A module that exports everything passes on all it imports, so its imports are used.
  const exportsEverything = all.some((statement) => (statement.keyword === "export" || statement.keyword === "provide") && !statement.module && statement.all);
  const statements = all.filter(
    (statement) => statement.module && (statement.keyword === "use" || (statement.keyword === "import" && !exportsEverything)),
  );
  if (statements.length === 0) return [];

  const used = usedIdentifiers(text, all);
  // Names in an export / provide list count as used (imported names passed on).
  all.filter((statement) => (statement.keyword === "export" || statement.keyword === "provide") && !statement.module)
    .forEach((statement) => statement.symbols.forEach((symbol) => used.add(symbol)));
  let code = maskNonCodeText(text);
  for (const statement of all) code = code.slice(0, statement.start) + " ".repeat(statement.end - statement.start) + code.slice(statement.end);
  const index = moduleIndex(context);
  const diagnostics: Diagnostic[] = [];
  const report = (start: number, end: number, message: string, data: UnusedData): void => {
    diagnostics.push({
      range: rangeOf(context, start, end),
      severity: DiagnosticSeverity.Information,
      tags: [DiagnosticTag.Unnecessary],
      code: UNUSED_IMPORT_CODE,
      source: "sac",
      message,
      data,
    });
  };

  for (const statement of statements) {
    const whole: UnusedData = { statementStart: statement.start, statementEnd: statement.end };
    if (!statement.all) {
      const unused = statement.symbols.filter((symbol) => (/^[A-Za-z_]\w*$/.test(symbol) ? !used.has(symbol) : !code.includes(symbol)));
      if (unused.length === statement.symbols.length) {
        report(statement.start, statement.end, `Unused ${statement.keyword} of ${statement.module}`, whole);
      } else {
        unused.forEach((symbol) => {
          const offset = statement.symbolOffsets[statement.symbols.indexOf(symbol)];
          report(offset, offset + symbol.length, `${symbol} from ${statement.module} is never used`, { ...whole, symbol });
        });
      }
      continue;
    }
    const exports = await moduleExports(context, statement.module!, index);
    if (exports.size === 0) continue;
    const anyUsed = [...exports].some((name) =>
      statement.except.includes(name) ? false : /^[A-Za-z_]\w*$/.test(name) ? used.has(name) : code.includes(name),
    );
    if (!anyUsed) {
      report(statement.start, statement.end, `Unused ${statement.keyword} of ${statement.module}: nothing it provides is used`, whole);
    }
  }
  return diagnostics;
}

/** Deletes a whole statement (with its line break when it is alone on its line) or one listed symbol. */
function removalEdit(context: IntelligenceContext, data: UnusedData): TextEdit {
  const text = context.document.getText();
  if (!data.symbol) {
    const lineStart = text.lastIndexOf("\n", data.statementStart - 1) + 1;
    const lineEnd = text.indexOf("\n", data.statementEnd);
    const alone = text.slice(lineStart, data.statementStart).trim() === "" && text.slice(data.statementEnd, lineEnd < 0 ? text.length : lineEnd).trim() === "";
    return alone
      ? { range: rangeOf(context, lineStart, lineEnd < 0 ? text.length : lineEnd + 1), newText: "" }
      : { range: rangeOf(context, data.statementStart, data.statementEnd), newText: "" };
  }
  const statement = text.slice(data.statementStart, data.statementEnd);
  const open = statement.indexOf("{");
  const close = statement.lastIndexOf("}");
  const symbols = statement.slice(open + 1, close).split(",").map((part) => part.trim()).filter((part) => part && part !== data.symbol);
  return {
    range: rangeOf(context, data.statementStart + open, data.statementStart + close + 1),
    newText: `{ ${symbols.join(", ")} }`,
  };
}

/** Where a new `use` goes: after the last use/import, else after `module X;` / `#pragma` lines, else at the top. */
function insertionOffset(text: string, statements: ImportStatement[]): { offset: number; prefix: string } {
  const imports = statements.filter((statement) => statement.keyword === "use" || statement.keyword === "import");
  if (imports.length > 0) {
    const last = imports[imports.length - 1];
    return { offset: last.end, prefix: "\n" };
  }
  const masked = maskNonCodeText(text);
  const header = /^(?:[ \t]*(?:#pragma[^\n]*|(?:module|class)\s+\w+\s*;)[ \t]*\n|[ \t]*\n)*/.exec(masked);
  const offset = header ? header[0].length : 0;
  return { offset, prefix: offset > 0 && !/\n\n$/.test(text.slice(0, offset)) ? "\n" : "" };
}

export async function provideImportCodeActions(context: IntelligenceContext, range: Range, diagnostics: Diagnostic[]): Promise<CodeAction[]> {
  const actions: CodeAction[] = [];
  const uri = context.document.uri;

  // 1. Remove unused imports reported for this range.
  for (const diagnostic of diagnostics) {
    if (diagnostic.code !== UNUSED_IMPORT_CODE || !diagnostic.data) continue;
    const data = diagnostic.data as UnusedData;
    actions.push({
      title: data.symbol ? `Remove unused '${data.symbol}' from import` : "Remove unused import",
      kind: CodeActionKind.QuickFix,
      diagnostics: [diagnostic],
      isPreferred: true,
      edit: { changes: { [uri]: [removalEdit(context, data)] } },
    });
  }

  // 2. Import the module of a called function the file does not reach.
  const document = context.document;
  const symbol = getSymbolAtPosition(document, range.start);
  if (!symbol) return actions;
  const text = document.getText();
  const nameStart = document.offsetAt({ line: range.start.line, character: symbol.start });
  const nameEnd = document.offsetAt({ line: range.start.line, character: symbol.end });
  const masked = maskNonCodeText(text);
  if (!isCallSite(text, nameEnd) || /::\s*$/.test(masked.slice(Math.max(0, nameStart - 8), nameStart))) return actions;
  if (parseSource(text).functions.some((fn) => fn.name === symbol.name)) return actions;

  const statements = importStatements(text);
  const index = moduleIndex(context);
  if (reachableModules(statements, symbol.name, index).size > 0) return actions;

  // Modules with a fitting overload in their sources, then compiled modules exporting the name.
  const found = collectCandidates(context, symbol.name, null).filter((candidate) => !candidate.current && candidate.file.model.module);
  const { byArity, byType } = filterByCall(context, nameStart, nameEnd, found);
  const fitting = byType.length > 0 ? byType : byArity.length > 0 ? byArity : found;
  const modules = new Map<string, { inProject: boolean }>();
  for (const candidate of fitting) {
    const module = candidate.file.model.module!;
    const inProject = (index.get(module) ?? []).some((source) => source.inProject);
    modules.set(module, { inProject });
  }
  // Modules that pass a fitting one on (Array re-exports ArrayBasics' iota).
  for (const [module, sources] of index) {
    if (modules.has(module)) continue;
    if (moduleExportsFromSources(module, index).has(symbol.name) && [...modules.keys()].some((origin) => reachableModules([{ keyword: "use", module, all: true, symbols: [], except: [], start: 0, end: 0, symbolOffsets: [] }], symbol.name, index).has(origin))) {
      modules.set(module, { inProject: sources.some((source) => source.inProject) });
    }
  }
  if (modules.size === 0 && context.compiler) {
    for (const module of installedModules(context.compilerArgs)) {
      if ((await allModuleSymbols(context.compiler, context.compilerArgs, module)).includes(symbol.name)) {
        modules.set(module, { inProject: false });
      }
    }
  }
  if (modules.size === 0) return actions;

  // Modules the file already uses, then project modules, then the Stdlib.
  const usedModules = new Set(statements.filter((statement) => statement.module).map((statement) => statement.module!));
  const ordered = [...modules.entries()].sort(
    ([left, a], [right, b]) => Number(!usedModules.has(left)) - Number(!usedModules.has(right)) || Number(!a.inProject) - Number(!b.inProject) || left.localeCompare(right),
  );

  for (const [module] of ordered) {
    const existing = statements.find((statement) => statement.keyword === "use" && statement.module === module && !statement.all);
    let edit: TextEdit;
    if (existing) {
      const statementText = text.slice(existing.start, existing.end);
      const open = statementText.indexOf("{");
      const close = statementText.lastIndexOf("}");
      edit = {
        range: rangeOf(context, existing.start + open, existing.start + close + 1),
        newText: `{ ${[...existing.symbols, symbol.name].join(", ")} }`,
      };
    } else {
      const { offset, prefix } = insertionOffset(text, statements);
      edit = { range: rangeOf(context, offset, offset), newText: `${prefix}use ${module}: { ${symbol.name} };${prefix ? "" : "\n"}` };
    }
    actions.push({
      title: existing ? `Add '${symbol.name}' to use ${module}` : `Import '${symbol.name}' from ${module} (use ${module}: { ${symbol.name} })`,
      kind: CodeActionKind.QuickFix,
      isPreferred: ordered.length === 1,
      edit: { changes: { [uri]: [edit] } },
    });
  }
  return actions;
}
