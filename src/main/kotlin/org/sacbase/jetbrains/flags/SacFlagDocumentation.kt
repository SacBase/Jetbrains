package org.sacbase.jetbrains.flags

import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.model.Pointer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.LookupElementDocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiFile

/** The sac2c help text of a flag or value in the completion list (Quick Documentation). */
class SacFlagDocumentationProvider : LookupElementDocumentationTargetProvider {
    override fun documentationTarget(psiFile: PsiFile, element: LookupElement, offset: Int): DocumentationTarget? {
        val doc = element.`object` as? SacFlagDoc ?: return null
        if (doc.body.isBlank() && doc.section == null) return null
        return SacFlagDocumentationTarget(doc)
    }
}

class SacFlagDocumentationTarget(private val doc: SacFlagDoc) : DocumentationTarget {
    override fun createPointer(): Pointer<out DocumentationTarget> = Pointer.hardPointer(this)

    override fun computePresentation(): TargetPresentation = TargetPresentation.builder(doc.title).presentation()

    override fun computeDocumentation(): DocumentationResult = DocumentationResult.documentation(html(doc))

    companion object {
        fun html(doc: SacFlagDoc): String = buildString {
            append(DocumentationMarkup.DEFINITION_START).append(StringUtil.escapeXmlEntities(doc.title)).append(DocumentationMarkup.DEFINITION_END)
            if (doc.body.isNotBlank()) {
                append(DocumentationMarkup.CONTENT_START).append("<pre>").append(StringUtil.escapeXmlEntities(doc.body)).append("</pre>")
                    .append(DocumentationMarkup.CONTENT_END)
            }
            doc.section?.let {
                append(DocumentationMarkup.SECTIONS_START)
                append(DocumentationMarkup.SECTION_HEADER_START).append("sac2c -h:").append(DocumentationMarkup.SECTION_SEPARATOR)
                append(StringUtil.escapeXmlEntities(it)).append(DocumentationMarkup.SECTION_END)
                append(DocumentationMarkup.SECTIONS_END)
            }
        }
    }
}
