package org.sacbase.jetbrains.highlighting

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.PlainSyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import org.sacbase.jetbrains.SacIcons
import javax.swing.Icon

/** Settings | Editor | Color Scheme | SaC: the colors in [SacHighlighting]. */
class SacColorSettingsPage : ColorSettingsPage {
    override fun getDisplayName(): String = "SaC"

    override fun getIcon(): Icon = SacIcons.FILE

    override fun getAttributeDescriptors(): Array<AttributesDescriptor> =
        arrayOf(
            AttributesDescriptor("Primitive function", SacHighlighting.PRIMITIVE_FUNCTION),
            AttributesDescriptor("Class / user type", SacHighlighting.USER_TYPE),
        )

    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY

    override fun getHighlighter(): SyntaxHighlighter = PlainSyntaxHighlighter()

    override fun getDemoText(): String =
        "class <type>Mooi</type>;\n\ntypedef int[3] <type>triple</type>;\n\n" +
            "int, <type>Mooi</type> inc(<type>Mooi</type> m, int x)\n{\n    return (<prf>_add_SxS_</prf>(x, 1), m);\n}\n"

    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey> =
        mapOf("prf" to SacHighlighting.PRIMITIVE_FUNCTION, "type" to SacHighlighting.USER_TYPE)
}
