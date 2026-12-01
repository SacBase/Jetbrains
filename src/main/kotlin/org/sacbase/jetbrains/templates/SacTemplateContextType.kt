package org.sacbase.jetbrains.templates

import com.intellij.codeInsight.template.TemplateActionContext
import com.intellij.codeInsight.template.TemplateContextType
import org.sacbase.jetbrains.SacPlugin

/**
 * "SaC" context for Live Templates: any .sac file. The templates themselves are generated from the
 * VS Code extension's snippets at build time (`generateLiveTemplates` in build.gradle.kts).
 */
class SacTemplateContextType : TemplateContextType("SaC") {
    override fun isInContext(templateActionContext: TemplateActionContext): Boolean {
        val file = templateActionContext.file.virtualFile ?: templateActionContext.file.originalFile.virtualFile
        return file != null && SacPlugin.isSacFile(file)
    }
}
