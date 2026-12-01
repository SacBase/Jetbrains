/**
 * textDocument/foldingRange: folds brace blocks (function bodies, structs, if/for/while bodies,
 * `use ... { ... }` lists), whole with-loops (generators plus their `: genarray(...)` operation),
 * multi-line block comments, runs of `//` line comments, and `// region` / `// endregion` markers.
 *
 * Works on the masked source (comments and strings blanked out), so braces inside comments or
 * strings never open a fold.
 */
import type { TextDocument } from "vscode-languageserver-textdocument";
import type { FoldingRange } from "vscode-languageserver/node";

import { maskNonCodeText } from "$util/sourceFile";

interface Comment {
  start: number;
  end: number; // exclusive
  block: boolean;
}

/** Finds comments with a small scanner that skips over string and character literals. */
function findComments(text: string): Comment[] {
  const comments: Comment[] = [];
  let index = 0;
  while (index < text.length) {
    const char = text[index];
    const next = text[index + 1];
    if (char === "/" && next === "/") {
      const newline = text.indexOf("\n", index);
      const end = newline < 0 ? text.length : newline;
      comments.push({ start: index, end, block: false });
      index = end;
    } else if (char === "/" && next === "*") {
      const close = text.indexOf("*/", index + 2);
      const end = close < 0 ? text.length : close + 2;
      comments.push({ start: index, end, block: true });
      index = end;
    } else if (char === '"' || char === "'") {
      index += 1;
      while (index < text.length && text[index] !== char && text[index] !== "\n") {
        index += text[index] === "\\" ? 2 : 1;
      }
      index += 1;
    } else {
      index += 1;
    }
  }
  return comments;
}

/** Index of the bracket closing the one at `open` in the masked source, or -1. */
function matchingBracket(masked: string, open: number): number {
  const opener = masked[open];
  const closer = opener === "{" ? "}" : opener === "(" ? ")" : "]";
  let depth = 0;
  for (let index = open; index < masked.length; index += 1) {
    const char = masked[index];
    if (char === opener) {
      depth += 1;
    } else if (char === closer) {
      depth -= 1;
      if (depth === 0) {
        return index;
      }
    }
  }
  return -1;
}

function skipSpace(masked: string, index: number): number {
  while (index < masked.length && /\s/.test(masked[index])) {
    index += 1;
  }
  return index;
}

/**
 * For a with-loop whose generator block opens at `open` and closes at `close`, returns the end
 * (exclusive) of its operation part (`: genarray(shp, 0)`, `: (fold(+, 0), modarray(a))`) and a
 * short label for the placeholder, or null when the text after the block is not an operation.
 */
function withLoopOperation(masked: string, close: number): { end: number; label: string } | null {
  let index = skipSpace(masked, close + 1);
  if (masked[index] !== ":") {
    return null;
  }
  index = skipSpace(masked, index + 1);
  if (masked[index] === "(") {
    const end = matchingBracket(masked, index);
    return end < 0 ? null : { end: end + 1, label: "(…)" };
  }
  const name = /^[A-Za-z_]\w*/.exec(masked.slice(index, index + 64));
  if (!name) {
    return null;
  }
  const paren = skipSpace(masked, index + name[0].length);
  if (masked[paren] !== "(") {
    return null;
  }
  const end = matchingBracket(masked, paren);
  return end < 0 ? null : { end: end + 1, label: `${name[0]}(…)` };
}

export function provideFoldingRanges(document: TextDocument): FoldingRange[] {
  const text = document.getText();
  const masked = maskNonCodeText(text);
  const ranges: FoldingRange[] = [];
  const seen = new Set<string>();

  const add = (start: number, end: number, collapsedText: string, kind?: string): void => {
    const from = document.positionAt(start);
    const to = document.positionAt(end);
    if (to.line <= from.line) {
      return;
    }
    const key = `${from.line}:${from.character}`;
    if (seen.has(key)) {
      return;
    }
    seen.add(key);
    ranges.push({
      startLine: from.line,
      startCharacter: from.character,
      endLine: to.line,
      endCharacter: to.character,
      collapsedText,
      ...(kind ? { kind } : {}),
    });
  };

  // Brace blocks; a block right after `with` folds together with its operation.
  const stack: number[] = [];
  for (let index = 0; index < masked.length; index += 1) {
    const char = masked[index];
    if (char === "{") {
      stack.push(index);
    } else if (char === "}" && stack.length > 0) {
      const open = stack.pop() as number;
      const before = masked.slice(Math.max(0, open - 32), open);
      const isWith = /(?:^|[^\w])with\s*$/.test(before);
      const operation = isWith ? withLoopOperation(masked, index) : null;
      if (operation) {
        add(open, operation.end, `{ … } : ${operation.label}`);
      } else {
        add(open, index + 1, "{…}");
      }
    }
  }

  // Comments: multi-line block comments, runs of line comments, and region markers.
  const comments = findComments(text);
  const regions: { start: number; label: string }[] = [];
  let run: Comment[] = [];
  const flushRun = (): void => {
    if (run.length > 1) {
      const firstLine = text.slice(run[0].start, run[0].end).trim();
      add(run[0].start, run[run.length - 1].end, `${firstLine.slice(0, 60)} …`, "comment");
    }
    run = [];
  };

  for (const comment of comments) {
    const body = text.slice(comment.start, comment.end);
    if (!comment.block) {
      const region = /^\/\/\s*(?:#?region\b|<editor-fold\b)(.*)$/.exec(body);
      if (region) {
        flushRun();
        regions.push({ start: comment.start, label: region[1].replace(/desc="([^"]*)".*/, "$1").trim() });
        continue;
      }
      if (/^\/\/\s*(?:#?endregion\b|<\/editor-fold>)/.test(body)) {
        flushRun();
        const open = regions.pop();
        if (open) {
          add(open.start, comment.end, open.label || "region", "region");
        }
        continue;
      }
      // Only comments that sit alone on their line join a run.
      const lineStart = text.lastIndexOf("\n", comment.start - 1) + 1;
      const ownLine = text.slice(lineStart, comment.start).trim() === "";
      const previous = run[run.length - 1];
      const adjacent = previous && document.positionAt(comment.start).line === document.positionAt(previous.start).line + 1;
      if (!ownLine) {
        flushRun();
        continue;
      }
      if (!adjacent) {
        flushRun();
      }
      run.push(comment);
      continue;
    }

    flushRun();
    const firstLine = body.split("\n")[0].trim();
    const label = firstLine.startsWith("/**") ? "/** … */" : "/* … */";
    add(comment.start, comment.end, label, "comment");
  }
  flushRun();

  return ranges.sort((a, b) => a.startLine - b.startLine || (a.startCharacter ?? 0) - (b.startCharacter ?? 0));
}
