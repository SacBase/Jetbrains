/**
 * JetBrains entry point of the SaC language server.
 *
 * This mirrors `vscode/src/lsp-server/server.ts` (diagnostics, hover, definition) and additionally
 * serves the features that the VS Code extension implements client-side:
 *   - textDocument/formatting and rangeFormatting (SaC formatter + `.sac-format`)
 *   - textDocument/documentSymbol (outline / structure view)
 *   - textDocument/references
 *   - hover / definition fallbacks when sac2c cannot answer (see fallbacks.ts)
 *   - variable type hover and textDocument/completion (see intelligence.ts)
 *
 * TODO: once these capabilities move into the upstream server, this file can shrink to a re-export.
 */
import { execFile } from "child_process";
import * as fs from "fs";
import { TextDocument } from "vscode-languageserver-textdocument";
import type {
  Definition,
  DefinitionParams,
  DocumentFormattingParams,
  DocumentRangeFormattingParams,
  DocumentSymbol,
  DocumentSymbolParams,
  CodeAction,
  CodeActionParams,
  CodeLens,
  Diagnostic,
  CodeLensParams,
  FoldingRange,
  FoldingRangeParams,
  CompletionItem,
  CompletionParams,
  Hover,
  HoverParams,
  Location,
  Position,
  ReferenceParams,
  SemanticTokens,
  SemanticTokensParams,
  TextEdit,
} from "vscode-languageserver/node";
import { CodeActionKind, createConnection, ProposedFeatures, TextDocuments, TextDocumentSyncKind } from "vscode-languageserver/node";

import { getDefaultSettings, type SacSettings, updateSettings } from "$extension/settings";
import { provideHover } from "$lsp-server/methods/textDocument/hover/hover";
import { provideDefinition } from "$lsp-server/methods/textDocument/navigation/provider";
import { getCompilerNavigationRuntime } from "$sac2c/invoke";
import { getSymbolAtPosition } from "$lsp-server/methods/textDocument/navigation/symbol";
import { uriToFsPath } from "$util/documentUtils";

import { createDiagnosticsWorkflow, type DiagnosticsDepth, readDiagnosticsDepth } from "./diagnostics";
import { configureFallbacks, type FallbackDefinitionQuery, provideFallbackDefinition, provideFallbackHover, reachableDefinitions } from "./fallbacks";
import { importStatements } from "./imports";
import {
  allModuleSymbols,
  clearModuleCache,
  collectModels,
  type IntelligenceContext,
  PRAGMA_TRIGGER_CHARACTERS,
  prewarm,
  provideCompletion,
  provideVariableHover,
  visibleUserTypes,
} from "./intelligence";
import { isCallSite } from "./variables";
import { DEFAULT_FORMAT_SETTINGS, type FormatSettings, provideDocumentFormatting, provideRangeFormatting, readFormatSettings } from "./formatting";
import { provideFoldingRanges } from "./folding";
import { provideImportCodeActions, unusedImportDiagnostics } from "./importActions";
import { provideCodeLenses } from "./lenses";
import { findModuleDeclarations, type ModuleQuery, provideModuleDefinition, provideModuleHover } from "./modules";
import { provideDocumentSymbols } from "./outline";
import { provideFunctionHover } from "./overloads";
import { provideReferences } from "./references";
import { provideSemanticTokens, TOKENS_LEGEND } from "./semanticTokens";

const connection = createConnection(ProposedFeatures.all);
const documents = new TextDocuments(TextDocument);
let workspaceRoot = process.cwd();
let workspaceRoots: string[] = [workspaceRoot];
let extensionInstallRoot = "";
let hasSnippetSupport = false;
let settings: SacSettings = getDefaultSettings();
let formatSettings: FormatSettings = DEFAULT_FORMAT_SETTINGS;

/**
 * When sac2c diagnostics run. The shared settings only know onSave / onType / manual, so the
 * JetBrains-only "both" (while typing and on save) is read from the raw configuration.
 */
type DiagnosticsTrigger = "onSave" | "onType" | "both" | "manual";
let diagnosticsTrigger: DiagnosticsTrigger = "onSave";
let diagnosticsDepth: DiagnosticsDepth = "typecheck";

function readDiagnosticsTrigger(configuration: unknown): DiagnosticsTrigger {
  const sac = (configuration as { sac?: { diagnostics?: { mode?: unknown } } } | null)?.sac;
  const mode = sac?.diagnostics?.mode;
  return mode === "onType" || mode === "both" || mode === "manual" ? mode : "onSave";
}

const checksWhileTyping = (): boolean => diagnosticsTrigger === "onType" || diagnosticsTrigger === "both";
const checksOnSave = (): boolean => diagnosticsTrigger === "onSave" || diagnosticsTrigger === "both";

/**
 * Diagnostics from two sources share one publish per document: sac2c's (through the shared
 * workflow, which calls sendDiagnostics) and the server's own unused-import hints.
 */
const compilerDiagnostics = new Map<string, Diagnostic[]>();
const importDiagnostics = new Map<string, Diagnostic[]>();

function publishDiagnostics(uri: string): void {
  void connection.sendDiagnostics({ uri, diagnostics: [...(compilerDiagnostics.get(uri) ?? []), ...(importDiagnostics.get(uri) ?? [])] });
}

const diagnosticsConnection = new Proxy(connection, {
  get(target, property, receiver) {
    if (property === "sendDiagnostics") {
      return (params: { uri: string; diagnostics: Diagnostic[] }) => {
        compilerDiagnostics.set(params.uri, params.diagnostics);
        publishDiagnostics(params.uri);
        return Promise.resolve();
      };
    }
    const value = Reflect.get(target, property, receiver);
    return typeof value === "function" ? value.bind(target) : value;
  },
});

const importTimers = new Map<string, ReturnType<typeof setTimeout>>();

/** Recomputes unused imports shortly after the document stops changing. */
function scheduleImportCheck(document: TextDocument): void {
  clearTimeout(importTimers.get(document.uri));
  importTimers.set(
    document.uri,
    setTimeout(() => {
      importTimers.delete(document.uri);
      const current = documents.get(document.uri);
      if (!current) return;
      runSafely(
        unusedImportDiagnostics(intelligenceContext(current)).then((diagnostics) => {
          if (documents.get(document.uri)?.version !== current.version) return;
          importDiagnostics.set(document.uri, diagnostics);
          publishDiagnostics(document.uri);
        }),
        `unused imports (${document.uri})`,
      );
    }, 400),
  );
}

const diagnosticsWorkflow = createDiagnosticsWorkflow({
  connection: diagnosticsConnection,
  documents,
  getSettings: () => settings,
  getDepth: () => diagnosticsDepth,
  getWorkspaceRoot: () => workspaceRoot,
  getWorkspaceRoots: () => workspaceRoots,
  runSafely,
});

/**
 * Whether each sac2c executable understands `-symbols` (compiler-backed hover / definition).
 * Older compilers reject the flag; without this cache every hover and Cmd+click would spawn
 * sac2c just to hear that again before falling back.
 */
const symbolsSupport = new Map<string, boolean>();

function probeSymbolsSupport(executable: string): void {
  if (symbolsSupport.has(executable)) {
    return;
  }
  symbolsSupport.set(executable, true); // optimistic until the probe answers
  execFile(executable, ["-symbols"], { timeout: 10_000 }, (_error, stdout, stderr) => {
    const output = `${stdout}${stderr}`;
    const unsupported = /invalid command line entry/i.test(output) && output.includes("-symbols");
    symbolsSupport.set(executable, !unsupported);
    if (unsupported) {
      console.error(`[server] ${executable} does not support -symbols; using source-based hover and navigation`);
    }
  });
}

/** Navigation runtime with the compiler switched off when it is known not to support `-symbols`. */
function navigationRuntime(): ReturnType<typeof getCompilerNavigationRuntime> {
  const runtime = getCompilerNavigationRuntime(settings, workspaceRoot);
  if (!runtime.executable) {
    return runtime;
  }
  probeSymbolsSupport(runtime.executable);
  return symbolsSupport.get(runtime.executable) === false ? { ...runtime, executable: null } : runtime;
}

function intelligenceContext(document: TextDocument): IntelligenceContext {
  return {
    document,
    workspaceRoots,
    openDocuments: documents.all(),
    excludedDirNames: new Set(settings.workspaceScanExcludeDirectories),
    compilerArgs: settings.compilerExtraArgs,
    compiler: getCompilerNavigationRuntime(settings, workspaceRoot).executable,
    extensionInstallRoot,
    hasSnippetSupport,
  };
}

function runSafely(work: Promise<void>, context: string): void {
  work.catch((error) => {
    const message = error instanceof Error ? error.stack || error.message : String(error);
    connection.console.error(`[sac-server] ${context} failed: ${message}`);
  });
}

function describeError(error: unknown): string {
  return error instanceof Error ? (error.stack ?? error.message) : String(error);
}

function createHoverDebugLogger(enabled: boolean, prefix: string): ((message: string, payload?: Record<string, unknown>) => void) | undefined {
  if (!enabled) {
    return undefined;
  }

  return (message: string, payload?: Record<string, unknown>): void => {
    const serialized = payload ? ` ${JSON.stringify(payload)}` : "";
    connection.console.error(`[${prefix}] ${message}${serialized}`);
  };
}

/**
 * Applies a `{ sac: {...} }` configuration object to all settings consumers.
 */
function applyConfiguration(configuration: unknown): void {
  const previousCompiler = JSON.stringify([settings.compilerPath, settings.compilerExtraArgs, settings.executionBackend]);
  settings = updateSettings(configuration);
  diagnosticsTrigger = readDiagnosticsTrigger(configuration);
  diagnosticsDepth = readDiagnosticsDepth(configuration);
  formatSettings = readFormatSettings(configuration);

  // Compiler-derived caches only depend on which sac2c runs and its library paths.
  if (JSON.stringify([settings.compilerPath, settings.compilerExtraArgs, settings.executionBackend]) !== previousCompiler) {
    symbolsSupport.clear();
    clearModuleCache();
    documents.all().forEach((document) => prewarm(intelligenceContext(document)));
  }
}

async function pullConfiguration(): Promise<void> {
  const sacConfig = await connection.workspace.getConfiguration("sac");
  applyConfiguration({ sac: sacConfig as unknown });
}

connection.onInitialize((params) => {
  const init = params.initializationOptions as { extensionPath?: unknown } | undefined;
  extensionInstallRoot = typeof init?.extensionPath === "string" ? init.extensionPath : "";
  hasSnippetSupport = params.capabilities.textDocument?.completion?.completionItem?.snippetSupport === true;

  if (params.workspaceFolders && params.workspaceFolders.length > 0) {
    workspaceRoot = uriToFsPath(params.workspaceFolders[0].uri);
    workspaceRoots = params.workspaceFolders.map((folder) => uriToFsPath(folder.uri));
  } else if (params.rootUri) {
    workspaceRoot = uriToFsPath(params.rootUri);
    workspaceRoots = [workspaceRoot];
  }

  configureFallbacks(workspaceRoots, extensionInstallRoot);
  console.error(`[server] Workspace roots: ${workspaceRoots.join(", ")}`);
  console.error(`[server] Extension install root: ${extensionInstallRoot}`);

  return {
    capabilities: {
      // Spelled out (instead of the bare kind) so clients that follow the spec strictly send didSave,
      // which the default "onSave" diagnostics mode relies on.
      textDocumentSync: { openClose: true, change: TextDocumentSyncKind.Incremental, save: { includeText: false } },
      hoverProvider: true,
      definitionProvider: true,
      referencesProvider: true,
      documentSymbolProvider: true,
      foldingRangeProvider: true,
      codeLensProvider: { resolveProvider: false },
      codeActionProvider: { codeActionKinds: [CodeActionKind.QuickFix] },
      documentFormattingProvider: true,
      documentRangeFormattingProvider: true,
      completionProvider: { triggerCharacters: [".", ":", ...PRAGMA_TRIGGER_CHARACTERS], resolveProvider: false },
      // Primitive function calls (`_add_SxS_`) and user types; the TextMate grammar colors everything else.
      semanticTokensProvider: { legend: TOKENS_LEGEND, full: true },
    },
    serverInfo: { name: "sac-language-server" },
  };
});

function moduleQuery(document: TextDocument, position: Position): ModuleQuery {
  return {
    document,
    position,
    workspaceRoots,
    openDocuments: documents.all(),
    excludedDirNames: new Set(settings.workspaceScanExcludeDirectories),
    compilerArgs: settings.compilerExtraArgs,
  };
}

connection.onHover(async (params: HoverParams): Promise<Hover | null> => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return null;
  }

  try {
    const moduleHover = provideModuleHover(moduleQuery(document, params.position));
    if (moduleHover) {
      return moduleHover;
    }

    const compilerHover = await provideHover(
      document,
      params.position,
      workspaceRoot,
      extensionInstallRoot,
      navigationRuntime(),
      createHoverDebugLogger(settings.compilerTrace !== "off", "hover"),
    );
    if (compilerHover) {
      return compilerHover;
    }

    // Function calls: doc comments of the overloads the call can reach.
    const functionHover = provideFunctionHover(intelligenceContext(document), params.position);
    if (functionHover) {
      return functionHover;
    }

    // Local variables and parameters: show their type.
    const symbol = getSymbolAtPosition(document, params.position);
    if (symbol) {
      const symbolEnd = document.offsetAt({ line: params.position.line, character: symbol.end });
      if (!isCallSite(document.getText(), symbolEnd)) {
        const range = { start: { line: params.position.line, character: symbol.start }, end: { line: params.position.line, character: symbol.end } };
        const variableHover = provideVariableHover(intelligenceContext(document), params.position, symbol.name, range);
        if (variableHover) {
          return variableHover;
        }
      }
    }

    return await provideFallbackHover(document, params.position);
  } catch (error) {
    connection.console.error(`[hover] provider crashed: ${describeError(error)}`);
    return null;
  }
});

/**
 * Go to definition on a call the compiler could not place in a reachable module: a reachable
 * source definition; else the declaration of a used module whose compiled library exports the
 * name (its definition may be generated by macros, as for `sel` in Array); else whatever the
 * source fallback found.
 */
async function definitionForCall(query: FallbackDefinitionQuery, name: string, nameStart: number): Promise<Definition | null> {
  const fallback = provideFallbackDefinition(query);
  const fallbackLocations = fallback ? (Array.isArray(fallback) ? fallback : [fallback]) : [];
  if (reachableDefinitions(query, name, nameStart, fallbackLocations as Location[]).length > 0) {
    return fallback;
  }
  const context = intelligenceContext(query.document);
  const text = query.document.getText();
  const qualifier = /([A-Za-z_]\w*)\s*::\s*$/.exec(text.slice(Math.max(0, nameStart - 64), nameStart));
  const candidates = qualifier
    ? [qualifier[1]]
    : importStatements(text)
        .filter((statement) => (statement.keyword === "use" || statement.keyword === "import") && statement.module && (statement.all ? !statement.except.includes(name) : statement.symbols.includes(name)))
        .map((statement) => statement.module!);
  const declarations: Location[] = [];
  for (const module of [...new Set(candidates)]) {
    if (!(await allModuleSymbols(context.compiler, context.compilerArgs, module)).includes(name)) continue;
    for (const declaration of findModuleDeclarations(moduleQuery(query.document, query.position), module)) {
      const moduleText = fs.readFileSync(declaration.filePath, "utf8");
      const moduleDocument = TextDocument.create(declaration.uri, "sac", 0, moduleText);
      declarations.push({ uri: declaration.uri, range: { start: moduleDocument.positionAt(declaration.offset), end: moduleDocument.positionAt(declaration.offset + declaration.name.length) } });
    }
  }
  return declarations.length > 0 ? declarations : fallback;
}

connection.onDefinition(async (params: DefinitionParams): Promise<Definition | null> => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return null;
  }

  const excludedDirNames = new Set(settings.workspaceScanExcludeDirectories);
  try {
    const moduleDefinition = provideModuleDefinition(moduleQuery(document, params.position));
    if (moduleDefinition) {
      return moduleDefinition;
    }

    const compilerDefinition = await provideDefinition({
      document,
      position: params.position,
      workspaceRoot,
      workspaceRoots,
      openDocuments: documents.all(),
      excludedDirNames,
      runtime: navigationRuntime(),
    });
    const query = {
      document,
      position: params.position,
      workspaceRoots,
      openDocuments: documents.all(),
      excludedDirNames,
      compilerArgs: settings.compilerExtraArgs,
    };

    // For calls, keep compiler answers the file can reach through its imports; when there are
    // none (say, same-named helpers in unrelated test files), the source fallback looks further,
    // including the Stdlib sources.
    const symbol = getSymbolAtPosition(document, params.position);
    const compilerLocations = compilerDefinition ? (Array.isArray(compilerDefinition) ? compilerDefinition : [compilerDefinition]) : [];
    if (symbol && compilerLocations.length > 0) {
      const nameStart = document.offsetAt({ line: params.position.line, character: symbol.start });
      const nameEnd = document.offsetAt({ line: params.position.line, character: symbol.end });
      if (isCallSite(document.getText(), nameEnd)) {
        const reachable = reachableDefinitions(query, symbol.name, nameStart, compilerLocations as Location[]);
        if (reachable.length > 0) {
          return reachable;
        }
        return (await definitionForCall(query, symbol.name, nameStart)) ?? compilerDefinition;
      }
    }
    if (symbol && isCallSite(document.getText(), document.offsetAt({ line: params.position.line, character: symbol.end }))) {
      const nameStart = document.offsetAt({ line: params.position.line, character: symbol.start });
      return (await definitionForCall(query, symbol.name, nameStart)) ?? compilerDefinition;
    }
    return compilerDefinition ?? provideFallbackDefinition(query);
  } catch (error) {
    connection.console.error(`[definition] provider crashed: ${describeError(error)}`);
    return null;
  }
});

connection.onReferences((params: ReferenceParams): Location[] | null => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return null;
  }

  try {
    return provideReferences({
      document,
      position: params.position,
      workspaceRoots,
      openDocuments: documents.all(),
      excludedDirNames: new Set(settings.workspaceScanExcludeDirectories),
    });
  } catch (error) {
    connection.console.error(`[references] provider crashed: ${describeError(error)}`);
    return null;
  }
});

connection.onCompletion(async (params: CompletionParams): Promise<CompletionItem[]> => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return [];
  }

  try {
    return await provideCompletion(intelligenceContext(document), params.position, params.context?.triggerCharacter);
  } catch (error) {
    connection.console.error(`[completion] provider crashed: ${describeError(error)}`);
    return [];
  }
});

connection.onDocumentSymbol((params: DocumentSymbolParams): DocumentSymbol[] => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return [];
  }

  try {
    return provideDocumentSymbols(document);
  } catch (error) {
    connection.console.error(`[outline] provider crashed: ${describeError(error)}`);
    return [];
  }
});

connection.languages.semanticTokens.on((params: SemanticTokensParams): SemanticTokens => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return { data: [] };
  }

  try {
    const userTypes = visibleUserTypes(collectModels(intelligenceContext(document)));
    return provideSemanticTokens(document, userTypes);
  } catch (error) {
    connection.console.error(`[semanticTokens] provider crashed: ${describeError(error)}`);
    return { data: [] };
  }
});

connection.onFoldingRanges((params: FoldingRangeParams): FoldingRange[] => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return [];
  }

  try {
    return provideFoldingRanges(document);
  } catch (error) {
    connection.console.error(`[folding] provider crashed: ${describeError(error)}`);
    return [];
  }
});

connection.onCodeLens((params: CodeLensParams): CodeLens[] => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return [];
  }

  try {
    return provideCodeLenses({
      document,
      workspaceRoots,
      openDocuments: documents.all(),
      excludedDirNames: new Set(settings.workspaceScanExcludeDirectories),
    });
  } catch (error) {
    connection.console.error(`[codeLens] provider crashed: ${describeError(error)}`);
    return [];
  }
});

connection.onCodeAction(async (params: CodeActionParams): Promise<CodeAction[]> => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return [];
  }

  try {
    return await provideImportCodeActions(intelligenceContext(document), params.range, params.context.diagnostics);
  } catch (error) {
    connection.console.error(`[codeAction] provider crashed: ${describeError(error)}`);
    return [];
  }
});

connection.onDocumentFormatting((params: DocumentFormattingParams): TextEdit[] => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return [];
  }

  try {
    return provideDocumentFormatting(document, formatSettings, workspaceRoots);
  } catch (error) {
    connection.console.error(`[format] formatter crashed: ${describeError(error)}`);
    return [];
  }
});

connection.onDocumentRangeFormatting((params: DocumentRangeFormattingParams): TextEdit[] => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return [];
  }

  try {
    return provideRangeFormatting(document, params.range, formatSettings, workspaceRoots);
  } catch (error) {
    connection.console.error(`[format] range formatter crashed: ${describeError(error)}`);
    return [];
  }
});

connection.onInitialized(() => {
  runSafely(
    (async () => {
      await pullConfiguration();
      console.error(`[server] Configuration loaded. Diagnostics mode: ${diagnosticsTrigger}`);
      navigationRuntime(); // probe -symbols support up front so the first hover is already fast
      if (settings.workspaceScanEnabled && settings.workspaceScanOnInitialize) {
        await diagnosticsWorkflow.validateAllWorkspaceSacFiles();
      }
    })(),
    "onInitialized",
  );
});

connection.onDidChangeConfiguration((change) => {
  runSafely(
    (async () => {
      const pushed = change.settings as Record<string, unknown> | null | undefined;
      if (pushed && typeof pushed === "object" && "sac" in pushed) {
        applyConfiguration(pushed);
      } else {
        await pullConfiguration();
      }

      if (settings.workspaceScanEnabled && settings.workspaceScanOnConfigurationChange) {
        await diagnosticsWorkflow.validateAllWorkspaceSacFiles();
        return;
      }

      if (diagnosticsTrigger !== "manual") {
        await Promise.all(documents.all().map((document) => diagnosticsWorkflow.validateDocument(document)));
      }
    })(),
    "configuration change",
  );
});

documents.onDidOpen((event) => {
  prewarm(intelligenceContext(event.document));
  scheduleImportCheck(event.document);

  if (diagnosticsTrigger === "manual") {
    return;
  }

  runSafely(diagnosticsWorkflow.validateDocument(event.document), `open document validate (${event.document.uri})`);
});

documents.onDidChangeContent((event) => {
  scheduleImportCheck(event.document);
  if (checksWhileTyping()) {
    diagnosticsWorkflow.scheduleOnTypeValidation(event.document);
  }
});

documents.onDidSave((event) => {
  if (checksOnSave()) {
    // Check right away instead of waiting for the typing pause; skipped if this text was just checked.
    diagnosticsWorkflow.cancelScheduled(event.document.uri);
    runSafely(diagnosticsWorkflow.validateDocument(event.document), `save document validate (${event.document.uri})`);
    // Files using a saved module are checked again (and the module rebuilt first); the others
    // are skipped, as their text and used modules did not change.
    for (const other of documents.all()) {
      if (other.uri !== event.document.uri) {
        runSafely(diagnosticsWorkflow.validateDocument(other), `dependent document validate (${other.uri})`);
      }
    }
  }
});

documents.onDidClose((event) => {
  clearTimeout(importTimers.get(event.document.uri));
  importTimers.delete(event.document.uri);
  importDiagnostics.delete(event.document.uri);
  compilerDiagnostics.delete(event.document.uri);
  diagnosticsWorkflow.handleDocumentClose(event.document.uri);
});

documents.listen(connection);
connection.listen();
