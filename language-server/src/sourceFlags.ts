/**
 * Per-file sac2c flags written in the source. Same rules as the plugin's Run / Build
 * (`compiler/SourceFlags.kt`), so diagnostics compile a file the way Build does:
 *
 * ```
 * // sac2c: -check tc -noprelude
 * int main()
 * ```
 *
 * Every `// sac2c: …` line in the comment block directly above `main` (or above `module Foo;` /
 * `class Foo;`) counts, and so does a line that holds nothing but flags (`// -check sp`). The sac2c
 * test suite's `// SAC_TEST|SAC2C_FLAGS += …` lines count anywhere in the file; make variables such
 * as `$(X)` are skipped.
 *
 * Flags matter for more than the file itself: `-check` selects the library variant sac2c loads
 * for used modules (`libFooMod-checks` instead of `libFooMod`), so a check without them can load a
 * different (older) build of a module than the one Build just made.
 */

const MAIN_DEFINITION = /^\s*(?:inline\s+)?[A-Za-z_][\w[\].,:]*\s+main\s*\(/;
const MODULE_DECLARATION = /^\s*(?:module|class)\s+[A-Za-z_]\w*\s*;/;
const FLAGS_COMMENT = /^\s*\/\/\s*sac2c\s*:(.*)$/;
const BARE_FLAGS_COMMENT = /^\s*\/\/\s*(-[A-Za-z].*)$/;
const SAC_TEST_FLAGS = /^\s*\/\/\s*SAC_TEST\|\s*SAC2C_FLAGS\s*\+?=(.*)$/;

/** Splits like a shell: whitespace separates, quotes group. */
function split(value: string): string[] {
  const words: string[] = [];
  for (const match of value.trim().matchAll(/"((?:[^"\\]|\\.)*)"|'([^']*)'|(\S+)/g)) {
    words.push(match[1] ?? match[2] ?? match[3]);
  }
  return words.filter((word) => !word.includes("$(") && word.trim().length > 0);
}

export function parseSourceFlags(text: string): string[] {
  const lines = text.split(/\r?\n/);
  const flags: string[] = [];
  for (const line of lines) {
    const test = SAC_TEST_FLAGS.exec(line);
    if (test) flags.push(...split(test[1]));
  }

  let declaration = lines.findIndex((line) => MAIN_DEFINITION.test(line));
  if (declaration < 0) declaration = lines.findIndex((line) => MODULE_DECLARATION.test(line));
  if (declaration < 0) return flags;

  let start = declaration;
  while (start > 0 && lines[start - 1].trimStart().startsWith("//")) start -= 1;
  for (const line of lines.slice(start, declaration)) {
    const match = FLAGS_COMMENT.exec(line) ?? BARE_FLAGS_COMMENT.exec(line);
    if (match) flags.push(...split(match[1]));
  }
  return flags;
}

/**
 * The source flags that may go into a check: without `-o` (the check picks its own output) and,
 * when the check stops early, without the `-b` break flags that would override that.
 */
export function sourceFlagsForCheck(text: string, keepBreakFlags: boolean): string[] {
  const flags = parseSourceFlags(text);
  const kept: string[] = [];
  for (let i = 0; i < flags.length; i++) {
    const flag = flags[i];
    if (flag === "-o" || (flag === "-b" && !keepBreakFlags)) {
      i += 1; // and its value
      continue;
    }
    if (/^-b\S/.test(flag) && !keepBreakFlags) continue;
    kept.push(flag);
  }
  return kept;
}
