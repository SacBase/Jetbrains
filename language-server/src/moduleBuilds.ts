/**
 * Keeps the libraries of modules next to a checked file up to date.
 *
 * sac2c does not read a used module's source: `use Mooi: all;` loads the compiled library
 * (`host/…/libMooiMod.*` and `tree/…/libMooiTree.*`) from the working directory. After Mooi.sac
 * gains a function, a check of a file that calls it reports "The 'f' function is not defined
 * anywhere" until Mooi is built again, while hover and go to definition, which read the source,
 * already find it.
 *
 * So before a check, every module the file uses whose source lies in the file's directory and whose
 * library there is older than that source is rebuilt in place, the way Build builds it (same
 * directory, settings flags and the module's own source flags), modules it uses first. Only modules
 * that were built there before are rebuilt; a failed build is not retried until the source changes.
 *
 * sac2c keeps one library per variant: `-check` with `p` (or `a`) makes it load and build
 * `libMooiMod-checks` instead of `libMooiMod`. The variant the check loads is the one compared
 * and rebuilt, so the module gets the check's `-check` flags instead of its own.
 */
import { spawn } from "child_process";
import * as fs from "fs";
import * as path from "path";

import { maskNonCodeText } from "$util/sourceFile";

import { sourceFlagsForCheck } from "./sourceFlags";

const USE_PATTERN = /^[ \t]*(?:use|import)\s+([A-Za-z_]\w*)/gm;
const DECLARATION_PATTERN = /^[ \t]*(?:module|class)\s+([A-Za-z_]\w*)\s*;/m;

/** A module the checked file uses, with its source next to the file. */
export interface LocalModule {
  name: string;
  sourcePath: string;
  /** Offset of the name in the checked text's `use` / `import`. */
  offset: number;
}

export interface ModuleBuildFailure {
  module: LocalModule;
  /** The first error sac2c reported, or its exit status. */
  reason: string;
}

/** Modules named in `use` / `import` statements of [text]. */
function usedModules(text: string): { name: string; offset: number }[] {
  const masked = maskNonCodeText(text);
  const seen = new Set<string>();
  const used: { name: string; offset: number }[] = [];
  for (const match of masked.matchAll(USE_PATTERN)) {
    if (seen.has(match[1])) continue;
    seen.add(match[1]);
    used.push({ name: match[1], offset: (match.index ?? 0) + match[0].lastIndexOf(match[1]) });
  }
  return used;
}

function readText(filePath: string): string | null {
  try {
    return fs.readFileSync(filePath, "utf8");
  } catch {
    return null;
  }
}

/** The modules [text] uses whose source (`Name.sac` declaring `module Name;` or `class Name;`) is in [dir]. */
export function localModules(text: string, dir: string): LocalModule[] {
  const found: LocalModule[] = [];
  for (const { name, offset } of usedModules(text)) {
    const sourcePath = path.join(dir, `${name}.sac`);
    const source = readText(sourcePath);
    if (source !== null && DECLARATION_PATTERN.exec(maskNonCodeText(source))?.[1] === name) {
      found.push({ name, sourcePath, offset });
    }
  }
  return found;
}

function mtime(filePath: string): number {
  try {
    return fs.statSync(filePath).mtimeMs;
  } catch {
    return 0;
  }
}

/** The `-check <flags>` pairs in [args]. */
function checkOptions(args: string[]): string[] {
  const options: string[] = [];
  for (let i = 0; i < args.length; i++) {
    if (args[i] === "-check" && i + 1 < args.length) {
      options.push("-check", args[i + 1]);
      i += 1;
    }
  }
  return options;
}

/**
 * The library file names a check with [args] loads for module [name]: `libNameMod-checks.*` with
 * type pattern checks, else `libNameMod.*` (and the same for `Tree`). Other targets (`-target`)
 * name variants this does not know, so any variant counts then.
 */
function libraryPattern(name: string, args: string[]): RegExp {
  if (args.includes("-target")) {
    return new RegExp(`^lib${name}(?:Mod|Tree)\\b`);
  }
  const checks = checkOptions(args).some((value, index) => index % 2 === 1 && /[ap]/.test(value));
  return new RegExp(`^lib${name}(?:Mod|Tree)${checks ? "-checks" : ""}\\.`);
}

/** Newest modification time of the matching library files under `host/` and `tree/`, or 0 when there are none. */
function newestLibrary(dir: string, pattern: RegExp): number {
  let newest = 0;
  const walk = (current: string, depth: number): void => {
    let entries: fs.Dirent[];
    try {
      entries = fs.readdirSync(current, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      const full = path.join(current, entry.name);
      if (entry.isDirectory() && depth < 4) {
        walk(full, depth + 1);
      } else if (entry.isFile() && pattern.test(entry.name)) {
        newest = Math.max(newest, mtime(full));
      }
    }
  };
  walk(path.join(dir, "host"), 0);
  walk(path.join(dir, "tree"), 0);
  return newest;
}

/** A stamp of the used local modules' sources: a check must run again when one of them changes. */
export function localModulesStamp(text: string, dir: string): string {
  return localModules(text, dir)
    .map((module) => `${module.name}@${mtime(module.sourcePath)}`)
    .join(",");
}

/** The first `error:` / `abort:` message in sac2c output, on one line. */
function firstError(output: string): string | null {
  const lines = output.split(/\r?\n/);
  const index = lines.findIndex((line) => /(?:^|:\s*)(?:error|abort)\s*:/i.test(line));
  if (index < 0) return null;
  // Messages are the indented lines after the location line, after the code excerpt.
  const message = lines
    .slice(index + 1)
    .find((line) => /^\s+\S/.test(line) && /[A-Za-z]/.test(line) && !/^\s+\d+\.(?:\s|$)/.test(line));
  const inline = lines[index].replace(/^.*?(?:error|abort)\s*:\s*/i, "").trim();
  return inline || message?.trim() || lines[index].trim();
}

export interface ModuleBuilder {
  /**
   * Rebuilds the outdated modules [text] uses (sources in [dir]) and the outdated modules those use,
   * in the variant a check with [checkArgs] (settings and source flags) loads. Returns the modules
   * that could not be rebuilt.
   */
  rebuildOutdated: (text: string, dir: string, checkArgs: string[]) => Promise<ModuleBuildFailure[]>;
}

export function createModuleBuilder(options: {
  /** The local sac2c, or null when diagnostics do not run sac2c locally. */
  sac2c: () => string | null;
  extraArgs: () => string[];
  log: (message: string) => void;
}): ModuleBuilder {
  const building = new Map<string, Promise<string | null>>();
  /** Build attempts (`path|mtime|flags`) that failed, and why. */
  const failed = new Map<string, string>();

  const compile = (executable: string, module: LocalModule, args: string[]): Promise<string | null> =>
    new Promise((resolve) => {
      options.log(`[sac-server] rebuilding outdated module ${module.name}: ${executable} ${args.join(" ")}`);
      const child = spawn(executable, args, { cwd: path.dirname(module.sourcePath), env: process.env, shell: false });
      let output = "";
      child.stdout.on("data", (chunk: Buffer | string) => (output += String(chunk)));
      child.stderr.on("data", (chunk: Buffer | string) => (output += String(chunk)));
      child.on("error", (error) => resolve(error.message));
      child.on("close", (code) => resolve(code === 0 ? null : (firstError(output) ?? `sac2c exited with status ${code}`)));
    });

  /** Builds [module] if it is outdated; null when it is up to date afterwards, else why not. */
  const ensureBuilt = async (module: LocalModule, checkArgs: string[], visiting: Set<string>): Promise<string | null> => {
    const executable = options.sac2c();
    const dir = path.dirname(module.sourcePath);
    const source = readText(module.sourcePath);
    if (!executable || source === null || visiting.has(module.sourcePath)) return null;

    // Its own local modules first: the module's build loads their libraries.
    const nested = new Set(visiting).add(module.sourcePath);
    for (const dependency of localModules(source, dir)) {
      const reason = await ensureBuilt(dependency, checkArgs, nested);
      if (reason) return `${dependency.name}.sac: ${reason}`;
    }

    const sourceTime = mtime(module.sourcePath);
    const anyVariant = newestLibrary(dir, libraryPattern(module.name, ["-target"]));
    if (anyVariant === 0 || newestLibrary(dir, libraryPattern(module.name, checkArgs)) >= sourceTime) {
      return null; // never built here, or up to date
    }

    const ownFlags = sourceFlagsForCheck(source, false);
    const withoutChecks = ownFlags.filter((_, index) => !(ownFlags[index] === "-check" || ownFlags[index - 1] === "-check"));
    const args = [...options.extraArgs(), ...withoutChecks, ...checkOptions(checkArgs), path.basename(module.sourcePath)];
    const attempt = `${module.sourcePath}|${sourceTime}|${JSON.stringify(args)}`;
    const previous = failed.get(attempt);
    if (previous) return previous;

    // Checks of several files can need the same build at once; they share it.
    let pending = building.get(attempt);
    if (!pending) {
      pending = compile(executable, module, args).finally(() => building.delete(attempt));
      building.set(attempt, pending);
    }
    const reason = await pending;
    if (reason) {
      failed.set(attempt, reason);
    } else {
      failed.delete(attempt);
    }
    return reason;
  };

  return {
    rebuildOutdated: async (text, dir, checkArgs) => {
      const failures: ModuleBuildFailure[] = [];
      for (const module of localModules(text, dir)) {
        const reason = await ensureBuilt(module, checkArgs, new Set());
        if (reason) failures.push({ module, reason });
      }
      return failures;
    },
  };
}
