package org.sacbase.jetbrains.highlighting

import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey

/**
 * Colors the plugin adds on top of the TextMate grammar. They come from the language server's
 * semantic tokens and can be changed in Settings | Editor | Color Scheme | SaC.
 */
object SacHighlighting {
    /** Calls of sac2c primitive functions (`_add_SxS_`); inherits the scheme's "Predefined symbol" color. */
    @JvmField
    val PRIMITIVE_FUNCTION: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("SAC_PRIMITIVE_FUNCTION", DefaultLanguageHighlighterColors.PREDEFINED_SYMBOL)
}
