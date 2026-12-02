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

    /**
     * Classes and typedefs of the file and of the modules it uses (`Mooi` after `class Mooi;`).
     * Purple in the bundled Light and Dark schemes (colorSchemes/), else the scheme's "Class name".
     */
    @JvmField
    val USER_TYPE: TextAttributesKey =
        TextAttributesKey.createTextAttributesKey("SAC_USER_TYPE", DefaultLanguageHighlighterColors.CLASS_NAME)
}
