/**
 * JetBrains entry point of the SaC language server.
 *
 * This mirrors `vscode/src/lsp-server/server.ts` (diagnostics, hover, definition) and additionally
 * serves the features that the VS Code extension implements client-side:
 *   - textDocument/formatting and rangeFormatting (SaC formatter + `.sac-format`)
 *   - textDocument/documentSymbol (outline / structure view)
 *   - textDocument/references
 *   - hover / definition fallbacks when sac2c cannot answer (see fallbacks.ts)
 *
 * TODO: once these capabilities move into the upstream server, this file can shrink to a re-export.
 */
import { TextDocument } from "vscode-languageserver-textdocument";
import type {
  Definition,
  DefinitionParams,
  DocumentFormattingParams,
  DocumentRangeFormattingParams,
  DocumentSymbol,
  DocumentSymbolParams,
  Hover,
  HoverParams,
  Location,
  ReferenceParams,
  TextEdit,
} from "vscode-languageserver/node";
import { createConnection, ProposedFeatures, TextDocuments, TextDocumentSyncKind } from "vscode-languageserver/node";

import { getDefaultSettings, type SacSettings, updateSettings } from "$extension/settings";
import { createDiagnosticsWorkflow } from "$lsp-server/methods/textDocument/diagnostics/workflow";
import { provideHover } from "$lsp-server/methods/textDocument/hover/hover";
import { provideDefinition } from "$lsp-server/methods/textDocument/navigation/provider";
import { getCompilerNavigationRuntime } from "$sac2c/invoke";
import { uriToFsPath } from "$util/documentUtils";

import { configureFallbacks, provideFallbackDefinition, provideFallbackHover } from "./fallbacks";
import { DEFAULT_FORMAT_SETTINGS, type FormatSettings, provideDocumentFormatting, provideRangeFormatting, readFormatSettings } from "./formatting";
import { provideDocumentSymbols } from "./outline";
import { provideReferences } from "./references";

const connection = createConnection(ProposedFeatures.all);
const documents = new TextDocuments(TextDocument);
let workspaceRoot = process.cwd();
let workspaceRoots: string[] = [workspaceRoot];
let extensionInstallRoot = "";
let settings: SacSettings = getDefaultSettings();
let formatSettings: FormatSettings = DEFAULT_FORMAT_SETTINGS;
const pendingTimers = new Map<string, ReturnType<typeof setTimeout>>();

const diagnosticsWorkflow = createDiagnosticsWorkflow({
  connection,
  documents,
  pendingTimers,
  getSettings: () => settings,
  getWorkspaceRoot: () => workspaceRoot,
  getWorkspaceRoots: () => workspaceRoots,
  runSafely,
});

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
  settings = updateSettings(configuration);
  formatSettings = readFormatSettings(configuration);
}

async function pullConfiguration(): Promise<void> {
  const sacConfig = await connection.workspace.getConfiguration("sac");
  applyConfiguration({ sac: sacConfig as unknown });
}

connection.onInitialize((params) => {
  const init = params.initializationOptions as { extensionPath?: unknown } | undefined;
  extensionInstallRoot = typeof init?.extensionPath === "string" ? init.extensionPath : "";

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
      documentFormattingProvider: true,
      documentRangeFormattingProvider: true,
    },
    serverInfo: { name: "sac-language-server" },
  };
});

connection.onHover(async (params: HoverParams): Promise<Hover | null> => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return null;
  }

  try {
    const compilerHover = await provideHover(
      document,
      params.position,
      workspaceRoot,
      extensionInstallRoot,
      getCompilerNavigationRuntime(settings, workspaceRoot),
      createHoverDebugLogger(settings.compilerTrace !== "off", "hover"),
    );
    return compilerHover ?? (await provideFallbackHover(document, params.position));
  } catch (error) {
    connection.console.error(`[hover] provider crashed: ${describeError(error)}`);
    return null;
  }
});

connection.onDefinition(async (params: DefinitionParams): Promise<Definition | null> => {
  const document = documents.get(params.textDocument.uri);
  if (!document) {
    return null;
  }

  const excludedDirNames = new Set(settings.workspaceScanExcludeDirectories);
  try {
    const compilerDefinition = await provideDefinition({
      document,
      position: params.position,
      workspaceRoot,
      workspaceRoots,
      openDocuments: documents.all(),
      excludedDirNames,
      runtime: getCompilerNavigationRuntime(settings, workspaceRoot),
    });
    return (
      compilerDefinition ??
      provideFallbackDefinition({
        document,
        position: params.position,
        workspaceRoots,
        openDocuments: documents.all(),
        excludedDirNames,
        compilerArgs: settings.compilerExtraArgs,
      })
    );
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
      console.error(`[server] Configuration loaded. Diagnostics mode: ${settings.diagnosticsMode}`);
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

      await Promise.all(documents.all().map((document) => diagnosticsWorkflow.validateDocument(document)));
    })(),
    "configuration change",
  );
});

documents.onDidOpen((event) => {
  if (settings.diagnosticsMode === "manual") {
    return;
  }

  if (settings.diagnosticsMode === "onType") {
    diagnosticsWorkflow.scheduleOnTypeValidation(event.document);
    return;
  }

  runSafely(diagnosticsWorkflow.validateDocument(event.document), `open document validate (${event.document.uri})`);
});

documents.onDidChangeContent((event) => {
  if (settings.diagnosticsMode === "onType") {
    diagnosticsWorkflow.scheduleOnTypeValidation(event.document);
  }
});

documents.onDidSave((event) => {
  if (settings.diagnosticsMode === "onSave") {
    runSafely(diagnosticsWorkflow.validateDocument(event.document), `save document validate (${event.document.uri})`);
  }
});

documents.onDidClose((event) => {
  diagnosticsWorkflow.handleDocumentClose(event.document.uri);
});

documents.listen(connection);
connection.listen();
