/**
 * sac2c diagnostics for the JetBrains server. Replaces the shared
 * `lsp-server/methods/textDocument/diagnostics/workflow.ts` (whose parsing and presentation it reuses)
 * to make checks cheap enough to run while typing:
 *
 *   - The editor text is checked, not the file on disk: unsaved text goes to a temporary copy that
 *     sac2c compiles from the file's own directory, so local modules still resolve.
 *   - By default sac2c stops after type inference (`-btc -noPAB`) instead of compiling all the way
 *     to a binary. Full compiles never write `a.out*` next to the source.
 *   - A new check of a document kills the one still running for it, and a result that arrives
 *     for an older version of the text is dropped.
 *   - Text that was already checked with the same settings is not checked again (e.g. saving
 *     right after the while-typing check).
 *   - Whether a compiler rejects the `-cti-*` messaging flags is remembered, so it is not run
 *     twice on every check.
 *   - The file's own sac2c flags (`// sac2c: -check sp` above `main`) are passed as Build passes
 *     them, so used modules are loaded in the same library variant that Build loads.
 *   - Outdated libraries of used modules next to the file are rebuilt first (see moduleBuilds.ts):
 *     sac2c reads a used module's compiled library, not its source.
 */
import { type ChildProcess, spawn } from "child_process";
import { createHash } from "crypto";
import * as fs from "fs";
import * as os from "os";
import * as path from "path";

import type { TextDocument } from "vscode-languageserver-textdocument";
import { type Connection, type Diagnostic, DiagnosticSeverity, type TextDocuments } from "vscode-languageserver/node";

import type { SacSettings } from "$extension/settings";
import { groupDiagnostics, parseCompilerOutput, presentDiagnostics } from "$lsp-server/methods/textDocument/diagnostics/adapter";
import { buildDiagnosticWithRange } from "$lsp-server/methods/textDocument/diagnostics/range";
import { buildRelatedInformation } from "$lsp-server/methods/textDocument/diagnostics/relatedInfo";
import { createInvocation, isLikelyMessagingFlagFailure, resolveSac2cPath } from "$sac2c/invoke";
import { collectSacFiles, createDocumentFromFile, isFileDocument, normalizePathForCompare, uriToFsPath } from "$util/documentUtils";

import { createModuleBuilder, localModulesStamp, type ModuleBuildFailure } from "./moduleBuilds";
import { sourceFlagsForCheck } from "./sourceFlags";

/** How far sac2c compiles for diagnostics. */
export type DiagnosticsDepth = "typecheck" | "full";

export function readDiagnosticsDepth(configuration: unknown): DiagnosticsDepth {
  const sac = (configuration as { sac?: { diagnostics?: { depth?: unknown } } } | null)?.sac;
  return sac?.diagnostics?.depth === "full" ? "full" : "typecheck";
}

interface DiagnosticsDeps {
  connection: Connection;
  documents: TextDocuments<TextDocument>;
  getSettings: () => SacSettings;
  getDepth: () => DiagnosticsDepth;
  getWorkspaceRoot: () => string;
  getWorkspaceRoots: () => string[];
  runSafely: (work: Promise<void>, context: string) => void;
}

export interface DiagnosticsWorkflow {
  /** Checks a document now. `force` checks even when this exact text was already checked. */
  validateDocument: (document: TextDocument, force?: boolean) => Promise<void>;
  validateAllWorkspaceSacFiles: () => Promise<void>;
  scheduleOnTypeValidation: (document: TextDocument) => void;
  cancelScheduled: (uri: string) => void;
  handleDocumentClose: (uri: string) => void;
  /** Forgets which texts were checked, e.g. after the settings changed. */
  forgetCheckedTexts: () => void;
}

interface RunResult {
  stdout: string;
  stderr: string;
  /** Killed by a newer check of the same document. */
  killed: boolean;
  /** The signal sac2c died of by itself (a compiler crash), or null. */
  crashSignal: NodeJS.Signals | null;
}

interface Invocation {
  command: string;
  args: string[];
  cwd: string;
}

/** sac2c's report for an unknown flag, e.g. `Invalid command line entry: ... -cti-no-color`. */
function rejectsMessagingFlags(stderr: string): boolean {
  return isLikelyMessagingFlagFailure(stderr) || (/invalid command line entry/i.test(stderr) && stderr.includes("-cti-"));
}

/**
 * sac2c reports type errors as `file:line:col: abort: message`. The shared parser does not know the
 * `abort` level, keeps it in the message, and then drops the message as the noisy trailing
 * "Abort: ..." line, so the most common errors never showed up. Located aborts are errors.
 */
function fatalAsError(output: string): string {
  return output.replace(/^(\s*\S.*?:\d+(?::\d+(?:-\d+)?)?):\s*abort\s*:/gim, "$1: error:");
}

/** Removes scratch directories left behind by servers that were killed instead of shut down. */
function removeStaleScratchDirs(tmp: string): void {
  try {
    for (const name of fs.readdirSync(tmp)) {
      const pid = Number(/^sac-jetbrains-(\d+)$/.exec(name)?.[1]);
      if (!pid || pid === process.pid) continue;
      try {
        process.kill(pid, 0);
      } catch (error) {
        if ((error as NodeJS.ErrnoException).code === "ESRCH") {
          fs.rmSync(path.join(tmp, name), { recursive: true, force: true });
        }
      }
    }
  } catch {
    // best effort
  }
}

function escapeRegExp(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

/** A warning on `use Name` when Name.sac changed but could not be rebuilt, so sac2c checks against its old library. */
function moduleFailureDiagnostic(document: TextDocument, failure: ModuleBuildFailure): Diagnostic {
  const { module, reason } = failure;
  return {
    severity: DiagnosticSeverity.Warning,
    range: { start: document.positionAt(module.offset), end: document.positionAt(module.offset + module.name.length) },
    message: `${path.basename(module.sourcePath)} changed since module ${module.name} was last built, and rebuilding it failed, so sac2c checks this file against the old build. ${reason}`,
    source: "sac2c",
  };
}

export function createDiagnosticsWorkflow(deps: DiagnosticsDeps): DiagnosticsWorkflow {
  const timers = new Map<string, ReturnType<typeof setTimeout>>();
  const running = new Map<string, { child: ChildProcess | null; generation: number }>();
  const checkedTexts = new Map<string, string>();
  const messagingSupport = new Map<string, boolean>();
  let generation = 0;
  const tmp = fs.realpathSync(os.tmpdir());
  const scratchRoot = path.join(tmp, `sac-jetbrains-${process.pid}`);
  removeStaleScratchDirs(tmp);
  const moduleBuilder = createModuleBuilder({
    sac2c: () => {
      const settings = deps.getSettings();
      return settings.executionBackend === "local" ? resolveSac2cPath(settings, deps.getWorkspaceRoot()).executable ?? null : null;
    },
    extraArgs: () => deps.getSettings().compilerExtraArgs,
    log: (message) => deps.connection.console.log(message),
  });
  process.on("exit", () => fs.rmSync(scratchRoot, { recursive: true, force: true }));

  const publish = (uri: string, diagnostics: Diagnostic[]): void => {
    try {
      void deps.connection.sendDiagnostics({ uri, diagnostics });
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      deps.connection.console.error(`[sac-server] publish diagnostics failed (${uri}): ${message}`);
    }
  };

  const scratchDirFor = (uri: string): string => {
    const dir = path.join(scratchRoot, createHash("sha1").update(uri).digest("hex").slice(0, 16));
    fs.mkdirSync(dir, { recursive: true });
    return dir;
  };

  const run = (invocation: Invocation, uri: string, myGeneration: number): Promise<RunResult> =>
    new Promise((resolve, reject) => {
      const child = spawn(invocation.command, invocation.args, { cwd: invocation.cwd, env: process.env, shell: false });
      const entry = running.get(uri);
      if (entry?.generation === myGeneration) {
        entry.child = child;
      }
      let stdout = "";
      let stderr = "";
      child.stdout.on("data", (chunk: Buffer | string) => (stdout += String(chunk)));
      child.stderr.on("data", (chunk: Buffer | string) => (stderr += String(chunk)));
      child.on("error", reject);
      // A crash (sac2c aborts with SIGABRT) is a result to show, not a superseded check.
      child.on("close", (_code, signal) => resolve({ stdout, stderr, killed: child.killed, crashSignal: child.killed ? null : signal }));
    });

  /** The flags that select how far sac2c compiles. */
  const depthArgs = (scratchDir: string | null, sourcePath: string): string[] => {
    if (deps.getDepth() === "typecheck") {
      return ["-btc", "-noPAB"];
    }
    // Full compile: keep a.out, a.out.c, ... out of the source directory.
    return scratchDir ? ["-o", path.join(scratchDir, path.basename(sourcePath, path.extname(sourcePath)))] : [];
  };

  const buildInvocation = (
    settings: SacSettings,
    text: string,
    sourcePath: string,
    realPath: string,
    scratchDir: string | null,
    messaging: boolean,
  ): Invocation | null => {
    const sourceFlags = sourceFlagsForCheck(text, deps.getDepth() === "full");
    if (settings.executionBackend === "local") {
      const resolution = resolveSac2cPath(settings, deps.getWorkspaceRoot());
      if (!resolution.executable) {
        void deps.connection.window.showWarningMessage(`SaC diagnostics unavailable: ${resolution.reason}`);
        return null;
      }
      const args = [
        ...(messaging && settings.messagingEnabled ? settings.messagingArgs : []),
        ...settings.compilerExtraArgs,
        ...sourceFlags,
        ...depthArgs(scratchDir, sourcePath),
        sourcePath,
      ];
      // Run from the real file's directory so modules next to it are found.
      return { command: resolution.executable, args, cwd: path.dirname(realPath) };
    }

    // wsl / docker: the shared invocation, which compiles the file on disk; the source path is last.
    const invocation = createInvocation(settings, deps.getWorkspaceRoot(), realPath, messaging, (message) => {
      void deps.connection.window.showWarningMessage(message);
    }, false);
    if (!invocation) {
      return null;
    }
    const args = [...invocation.args];
    args.splice(args.length - 1, 0, ...sourceFlags, ...depthArgs(null, realPath));
    return { ...invocation, args };
  };

  const gatherDiagnostics = (document: TextDocument, text: string, stdout: string, stderr: string): Diagnostic[] => {
    const settings = deps.getSettings();
    const requestedFilePath = normalizePathForCompare(uriToFsPath(document.uri));
    const parsed = parseCompilerOutput(fatalAsError(stdout), fatalAsError(stderr)).map((entry) => ({ ...entry, file: normalizePathForCompare(entry.file) }));
    const groups = groupDiagnostics(parsed);
    const lines = text.split(/\r?\n/);

    const rendered = presentDiagnostics(parsed, groups, requestedFilePath, {
      presentation: settings.diagnosticsPresentation,
      includeRelatedInformation: settings.diagnosticsIncludeRelatedInformation,
      includeStackInMessage: settings.diagnosticsIncludeStackInMessage,
      maxStackFrames: settings.diagnosticsMaxStackFrames,
    });

    const appliesToDocument = (file: string): boolean =>
      file === requestedFilePath || (path.basename(file).length > 0 && path.basename(file) === path.basename(requestedFilePath));

    return rendered
      .filter((entry) => appliesToDocument(entry.anchor.file))
      .map((entry) => {
        const diagnostic = buildDiagnosticWithRange(entry.anchor, lines[entry.anchor.line] || "");
        diagnostic.message = entry.message;
        if (settings.diagnosticsIncludeRelatedInformation && entry.related.length > 0) {
          diagnostic.relatedInformation = buildRelatedInformation(entry.related);
        }
        return diagnostic;
      });
  };

  const validateDocument = async (document: TextDocument, force = false): Promise<void> => {
    if (!isFileDocument(document)) {
      return;
    }
    const uri = document.uri;
    const realPath = uriToFsPath(uri);
    if (!fs.existsSync(realPath)) {
      publish(uri, []);
      return;
    }

    const settings = deps.getSettings();
    const text = document.getText();
    // Used modules' sources are part of what is checked: a check runs again after one of them changed.
    const modulesStamp = settings.executionBackend === "local" ? localModulesStamp(text, path.dirname(realPath)) : "";
    const key = createHash("sha1").update(text).update("\0").update(JSON.stringify([settings, deps.getDepth(), modulesStamp])).digest("hex");
    if (!force && checkedTexts.get(uri) === key) {
      return;
    }

    // Supersede the check still running for this document.
    const previous = running.get(uri);
    previous?.child?.kill();
    const myGeneration = ++generation;
    running.set(uri, { child: null, generation: myGeneration });
    const isCurrent = (): boolean => running.get(uri)?.generation === myGeneration;

    // Unsaved text goes to a scratch copy (same file name, so messages still name the file).
    let sourcePath = realPath;
    let scratchDir: string | null = null;
    if (settings.executionBackend === "local") {
      scratchDir = scratchDirFor(uri);
      let onDisk: string | null = null;
      try {
        onDisk = fs.readFileSync(realPath, "utf8");
      } catch {
        onDisk = null;
      }
      if (onDisk !== text) {
        sourcePath = path.join(scratchDir, path.basename(realPath));
        fs.writeFileSync(sourcePath, text);
      }
    }

    try {
      let moduleFailures: ModuleBuildFailure[] = [];
      if (settings.executionBackend === "local") {
        const checkArgs = [...settings.compilerExtraArgs, ...sourceFlagsForCheck(text, deps.getDepth() === "full")];
        moduleFailures = await moduleBuilder.rebuildOutdated(text, path.dirname(realPath), checkArgs);
        if (!isCurrent()) {
          return;
        }
      }

      const executableKey = `${settings.executionBackend}:${settings.compilerPath}`;
      let useMessaging = settings.messagingEnabled && settings.messagingArgs.length > 0 && messagingSupport.get(executableKey) !== false;
      let invocation = buildInvocation(settings, text, sourcePath, realPath, scratchDir, useMessaging);
      if (!invocation) {
        publish(uri, []);
        return;
      }

      let result: RunResult;
      try {
        result = await run(invocation, uri, myGeneration);
        if (!result.killed && useMessaging && rejectsMessagingFlags(result.stderr)) {
          messagingSupport.set(executableKey, false);
          useMessaging = false;
          invocation = buildInvocation(settings, text, sourcePath, realPath, scratchDir, false);
          if (!invocation || !isCurrent()) {
            return;
          }
          result = await run(invocation, uri, myGeneration);
        }
      } catch (error) {
        if (isCurrent()) {
          void deps.connection.window.showErrorMessage(`Failed to execute sac2c: ${(error as Error).message}`);
          publish(uri, []);
        }
        return;
      }

      if (result.killed || !isCurrent()) {
        return;
      }

      let { stdout, stderr } = result;
      if (sourcePath !== realPath) {
        // sac2c may print the path with extra leading slashes ("//private/var/...").
        const scratchPath = new RegExp(`/*${escapeRegExp(sourcePath)}`, "g");
        stdout = stdout.replace(scratchPath, realPath);
        stderr = stderr.replace(scratchPath, realPath);
      }

      checkedTexts.set(uri, key);
      const diagnostics = [...moduleFailures.map((failure) => moduleFailureDiagnostic(document, failure)), ...gatherDiagnostics(document, text, stdout, stderr)];
      if (result.crashSignal && diagnostics.length === 0) {
        diagnostics.push({
          severity: DiagnosticSeverity.Error,
          range: { start: { line: 0, character: 0 }, end: { line: 0, character: 0 } },
          message: `sac2c crashed (${result.crashSignal}) while checking this file, so it could not be checked.`,
          source: "sac2c",
        });
      }
      publish(uri, diagnostics);
    } finally {
      if (isCurrent()) {
        running.delete(uri);
      }
    }
  };

  const validateAllWorkspaceSacFiles = async (): Promise<void> => {
    const settings = deps.getSettings();
    if (!settings.workspaceScanEnabled) {
      return;
    }
    const excludedDirNames = new Set<string>(settings.workspaceScanExcludeDirectories);
    const openByPath = new Map<string, TextDocument>();
    for (const document of deps.documents.all()) {
      if (isFileDocument(document)) {
        openByPath.set(normalizePathForCompare(uriToFsPath(document.uri)), document);
      }
    }

    const seen = new Set<string>();
    for (const root of deps.getWorkspaceRoots()) {
      for (const fsPath of collectSacFiles(root, excludedDirNames)) {
        const normalized = normalizePathForCompare(fsPath);
        if (seen.has(normalized)) {
          continue;
        }
        seen.add(normalized);
        const document = openByPath.get(normalized) ?? createDocumentFromFile(fsPath);
        if (!document) {
          continue;
        }
        try {
          await validateDocument(document);
        } catch (error) {
          const message = error instanceof Error ? error.message : String(error);
          deps.connection.console.error(`[sac-server] validate failed (${fsPath}): ${message}`);
        }
      }
    }
  };

  const cancelScheduled = (uri: string): void => {
    clearTimeout(timers.get(uri));
    timers.delete(uri);
  };

  const scheduleOnTypeValidation = (document: TextDocument): void => {
    cancelScheduled(document.uri);
    timers.set(
      document.uri,
      setTimeout(() => {
        timers.delete(document.uri);
        const current = deps.documents.get(document.uri) ?? document;
        deps.runSafely(validateDocument(current), `onType document validate (${document.uri})`);
      }, deps.getSettings().diagnosticsDebounceMs),
    );
  };

  const handleDocumentClose = (uri: string): void => {
    cancelScheduled(uri);
    running.get(uri)?.child?.kill();
    running.delete(uri);
    checkedTexts.delete(uri);
    publish(uri, []);
  };

  return {
    validateDocument,
    validateAllWorkspaceSacFiles,
    scheduleOnTypeValidation,
    cancelScheduled,
    handleDocumentClose,
    forgetCheckedTexts: () => checkedTexts.clear(),
  };
}
