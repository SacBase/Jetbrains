/**
 * textDocument/formatting and textDocument/rangeFormatting.
 *
 * Uses the editor-agnostic SaC formatter from the VS Code extension. Option precedence mirrors the
 * VS Code extension: built-in defaults < client settings (`sac.format.*`) < nearest `.sac-format`.
 */
import * as fs from "fs";
import * as path from "path";
import type { TextDocument } from "vscode-languageserver-textdocument";
import type { Range, TextEdit } from "vscode-languageserver/node";

import { SAC_FORMAT_FILENAME } from "$constants/language";
import { TRAILING_SINGLE_NEWLINE_PATTERN } from "$constants/regex";
import { formatSacSource } from "$extension/fallback/formatter/sacFormatter";
import type { SacFormattingOptions } from "$extension/fallback/formatter/types";
import { uriToFsPath } from "$util/documentUtils";
import { preserveTrailingNewlines, splitNormalizedLines } from "$util/newlines";

export interface FormatSettings extends SacFormattingOptions {
  enabled: boolean;
}

export const DEFAULT_FORMAT_SETTINGS: FormatSettings = {
  enabled: true,
  indentSize: 4,
  normalizeGuards: true,
  expandInlineWithLoops: true,
  expandInlineComprehensions: true,
  splitInlineGuards: true,
};

/**
 * Reads `sac.format.*` from the client configuration object.
 */
export function readFormatSettings(configuration: unknown): FormatSettings {
  const root = configuration as Record<string, unknown> | undefined;
  const sac = (root?.sac as Record<string, unknown> | undefined) || {};
  const format = (sac.format as Record<string, unknown> | undefined) || {};
  const bool = (value: unknown, fallback: boolean): boolean => (typeof value === "boolean" ? value : fallback);
  const indent = Number(format.indentSize);

  return {
    enabled: bool(format.enable, DEFAULT_FORMAT_SETTINGS.enabled),
    indentSize: Number.isFinite(indent) && indent >= 2 ? Math.floor(indent) : DEFAULT_FORMAT_SETTINGS.indentSize,
    normalizeGuards: bool(format.normalizeGuards, DEFAULT_FORMAT_SETTINGS.normalizeGuards),
    expandInlineWithLoops: bool(format.expandInlineWithLoops, DEFAULT_FORMAT_SETTINGS.expandInlineWithLoops),
    expandInlineComprehensions: bool(format.expandInlineComprehensions, DEFAULT_FORMAT_SETTINGS.expandInlineComprehensions),
    splitInlineGuards: bool(format.splitInlineGuards, bool(format.assertions, DEFAULT_FORMAT_SETTINGS.splitInlineGuards)),
  };
}

function parseBoolean(value: string): boolean | undefined {
  const normalized = value.trim().toLowerCase();
  if (["true", "yes", "on", "1"].includes(normalized)) {
    return true;
  }
  if (["false", "no", "off", "0"].includes(normalized)) {
    return false;
  }
  return undefined;
}

/**
 * Parses a `.sac-format` file (same keys as the VS Code extension, case-insensitive).
 */
function parseSacFormatFile(content: string): Partial<FormatSettings> {
  const overrides: Partial<FormatSettings> = {};
  const booleanKeys: Record<string, keyof SacFormattingOptions> = {
    normalizeguards: "normalizeGuards",
    expandinlinewithloops: "expandInlineWithLoops",
    expandinlinecomprehensions: "expandInlineComprehensions",
    splitinlineguards: "splitInlineGuards",
  };

  for (const rawLine of splitNormalizedLines(content)) {
    const line = rawLine.trim();
    if (line.length === 0 || line.startsWith("#") || line.startsWith("//")) {
      continue;
    }

    const separatorIndex = line.indexOf(":");
    if (separatorIndex <= 0) {
      continue;
    }

    const key = line.slice(0, separatorIndex).trim().toLowerCase();
    const value = line.slice(separatorIndex + 1).trim();

    if (key === "indentsize" || key === "tabwidth") {
      const parsed = Math.floor(Number(value));
      if (Number.isFinite(parsed) && parsed >= 2) {
        overrides.indentSize = parsed;
      }
      continue;
    }

    const booleanKey = booleanKeys[key];
    const parsed = booleanKey ? parseBoolean(value) : undefined;
    if (booleanKey && typeof parsed === "boolean") {
      (overrides as Record<string, boolean>)[booleanKey] = parsed;
    }
  }

  return overrides;
}

/**
 * Walks up from the document folder to the nearest `.sac-format`, stopping at a workspace root.
 */
function findNearestSacFormat(documentPath: string, workspaceRoots: string[]): string | null {
  const roots = new Set(workspaceRoots.map((root) => path.resolve(root)));
  let current = path.dirname(documentPath);

  while (true) {
    const candidate = path.join(current, SAC_FORMAT_FILENAME);
    if (fs.existsSync(candidate)) {
      return candidate;
    }

    const parent = path.dirname(current);
    if (roots.has(path.resolve(current)) || parent === current) {
      return null;
    }
    current = parent;
  }
}

function resolveOptions(document: TextDocument, settings: FormatSettings, workspaceRoots: string[]): FormatSettings {
  const formatFile = findNearestSacFormat(uriToFsPath(document.uri), workspaceRoots);
  if (!formatFile) {
    return settings;
  }

  try {
    return { ...settings, ...parseSacFormatFile(fs.readFileSync(formatFile, "utf8")) };
  } catch {
    return settings;
  }
}

/**
 * Formats the whole document.
 */
export function provideDocumentFormatting(document: TextDocument, settings: FormatSettings, workspaceRoots: string[]): TextEdit[] {
  const options = resolveOptions(document, settings, workspaceRoots);
  if (!options.enabled) {
    return [];
  }

  const original = document.getText();
  const formatted = preserveTrailingNewlines(formatSacSource(original, options), original);
  if (formatted === original) {
    return [];
  }

  return [{ range: { start: { line: 0, character: 0 }, end: document.positionAt(original.length) }, newText: formatted }];
}

/**
 * Formats a selection. Like the VS Code extension, the selection is formatted as a standalone snippet.
 */
export function provideRangeFormatting(
  document: TextDocument,
  range: Range,
  settings: FormatSettings,
  workspaceRoots: string[],
): TextEdit[] {
  const options = resolveOptions(document, settings, workspaceRoots);
  if (!options.enabled) {
    return [];
  }

  const selected = document.getText(range);
  const formatted = preserveTrailingNewlines(formatSacSource(selected, options), selected).replace(TRAILING_SINGLE_NEWLINE_PATTERN, "");
  if (formatted === selected) {
    return [];
  }

  return [{ range, newText: formatted }];
}
