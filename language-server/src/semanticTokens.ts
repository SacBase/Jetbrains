/**
 * Semantic tokens: calls of sac2c primitive functions (`function` + `defaultLibrary`, colored as
 * "Primitive function") and user types (`type`, colored as "Class / user type").
 */
import type { TextDocument } from "vscode-languageserver-textdocument";
import type { SemanticTokens, SemanticTokensLegend } from "vscode-languageserver/node";
import { SemanticTokenModifiers, SemanticTokensBuilder, SemanticTokenTypes } from "vscode-languageserver/node";

import { maskNonCodeText } from "$util/sourceFile";

import { primitiveCallSpans } from "./primitives";
import { type UserType, userTypeSpans } from "./userTypes";

export const TOKENS_LEGEND: SemanticTokensLegend = {
  tokenTypes: [SemanticTokenTypes.function, SemanticTokenTypes.type],
  tokenModifiers: [SemanticTokenModifiers.defaultLibrary],
};

const FUNCTION_TOKEN_TYPE = 0;
const TYPE_TOKEN_TYPE = 1;
const NO_MODIFIER_BITS = 0;
const DEFAULT_LIBRARY_MODIFIER_BITS = 1 << 0;

export function provideSemanticTokens(document: TextDocument, userTypes: UserType[]): SemanticTokens {
  const masked = maskNonCodeText(document.getText());
  const tokens = [
    ...primitiveCallSpans(masked).map((span) => ({ ...span, type: FUNCTION_TOKEN_TYPE, modifiers: DEFAULT_LIBRARY_MODIFIER_BITS })),
    ...userTypeSpans(masked, userTypes).map((span) => ({ ...span, type: TYPE_TOKEN_TYPE, modifiers: NO_MODIFIER_BITS })),
  ].sort((first, second) => first.offset - second.offset);

  const builder = new SemanticTokensBuilder();
  for (const token of tokens) {
    const start = document.positionAt(token.offset);
    builder.push(start.line, start.character, token.length, token.type, token.modifiers);
  }
  return builder.build();
}
