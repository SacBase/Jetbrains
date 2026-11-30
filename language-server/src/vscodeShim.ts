/**
 * Minimal stand-in for the `vscode` module.
 *
 * Some shared modules in the VS Code extension (for example the outline symbol extractor) only use
 * a handful of plain value classes from `vscode`. Aliasing `vscode` to this file lets the language
 * server reuse those modules unchanged outside VS Code. Anything that needs the real editor API
 * (workspace, window, commands) is deliberately not provided and will fail loudly if reached.
 */

export class Position {
  constructor(
    public readonly line: number,
    public readonly character: number,
  ) {}

  compareTo(other: Position): number {
    return this.line !== other.line ? this.line - other.line : this.character - other.character;
  }
}

type PositionLike = { line: number; character: number };

export class Range {
  public readonly start: Position;
  public readonly end: Position;

  /**
   * Accepts plain `{ line, character }` objects too, because callers pass the result of
   * `TextDocument.positionAt()` from vscode-languageserver-textdocument straight in.
   */
  constructor(start: PositionLike, end: PositionLike) {
    this.start = start instanceof Position ? start : new Position(start.line, start.character);
    this.end = end instanceof Position ? end : new Position(end.line, end.character);
  }
}

/**
 * Values match the LSP `SymbolKind` enum (VS Code's enum is offset by one), so symbols built
 * through this shim can be sent to the client as-is.
 */
export enum SymbolKind {
  File = 1,
  Module = 2,
  Namespace = 3,
  Package = 4,
  Class = 5,
  Method = 6,
  Property = 7,
  Field = 8,
  Constructor = 9,
  Enum = 10,
  Interface = 11,
  Function = 12,
  Variable = 13,
  Constant = 14,
  String = 15,
  Number = 16,
  Boolean = 17,
  Array = 18,
  Object = 19,
  Key = 20,
  Null = 21,
  EnumMember = 22,
  Struct = 23,
  Event = 24,
  Operator = 25,
  TypeParameter = 26,
}

export class DocumentSymbol {
  children: DocumentSymbol[] = [];

  constructor(
    public name: string,
    public detail: string,
    public kind: SymbolKind,
    public range: Range,
    public selectionRange: Range,
  ) {}
}

export class MarkdownString {
  constructor(public value = "") {}
}

export class Hover {
  constructor(
    public contents: MarkdownString,
    public range?: Range,
  ) {}
}

/**
 * Just enough of `vscode.workspace` / `vscode.extensions` for the hover fallback, which reads the
 * workspace root and the extension install path. The server fills these in on initialize.
 */
export const workspace: { workspaceFolders: { uri: { fsPath: string } }[] | undefined; rootPath: string | undefined } = {
  workspaceFolders: undefined,
  rootPath: undefined,
};

let extensionInstallPath = "";

export function setExtensionInstallPath(value: string): void {
  extensionInstallPath = value;
}

export const extensions = {
  getExtension: (_id: string): { extensionPath: string } | undefined => (extensionInstallPath ? { extensionPath: extensionInstallPath } : undefined),
};
