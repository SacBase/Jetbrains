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
        arrayOf(AttributesDescriptor("Primitive function", SacHighlighting.PRIMITIVE_FUNCTION))

    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY

    override fun getHighlighter(): SyntaxHighlighter = PlainSyntaxHighlighter()

    override fun getDemoText(): String =
        "int inc(int x)\n{\n    return <prf>_add_SxS_</prf>(x, 1);\n}\n"

    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey> =
        mapOf("prf" to SacHighlighting.PRIMITIVE_FUNCTION)
}
