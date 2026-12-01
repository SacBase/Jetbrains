package org.sacbase.jetbrains.actions

import com.intellij.codeInsight.template.Template
import com.intellij.codeInsight.template.TemplateManager
import com.intellij.codeInsight.template.impl.ConstantNode
import com.intellij.ide.actions.CreateFileFromTemplateAction
import com.intellij.ide.actions.CreateFileFromTemplateDialog
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiFile
import org.sacbase.jetbrains.SacIcons
import org.sacbase.jetbrains.SacPlugin

/**
 * File | New | SaC File: asks for a name and a kind, creates `<name>.sac` and fills it in.
 * Module and class names (and the class type) are live-template fields, with the file name as
 * the default, so they can be changed right away.
 */
class NewSacFileAction : CreateFileFromTemplateAction(), DumbAware {

    init {
        templatePresentation.text = "SaC File"
        templatePresentation.description = "Create a SaC program, module or class"
        templatePresentation.icon = SacIcons.FILE
    }

    override fun buildDialog(project: Project, directory: PsiDirectory, builder: CreateFileFromTemplateDialog.Builder) {
        builder.setTitle("New SaC File")
            .addKind("Program (main)", SacIcons.FILE, KIND_MAIN)
            .addKind("Module", SacIcons.FILE, KIND_MODULE)
            .addKind("Class", SacIcons.FILE, KIND_CLASS)
    }

    override fun getActionName(directory: PsiDirectory?, newName: String, templateName: String?): String = "Create SaC file $newName"

    override fun createFile(name: String, templateName: String, dir: PsiDirectory): PsiFile? {
        val baseName = name.removeSuffix(".${SacPlugin.SAC_EXTENSION}")
        val file = WriteCommandAction.writeCommandAction(dir.project).withName("Create SaC File").compute<PsiFile, RuntimeException> {
            dir.createFile("$baseName.${SacPlugin.SAC_EXTENSION}")
        }
        val editor = FileEditorManager.getInstance(dir.project).openTextEditor(OpenFileDescriptor(dir.project, file.virtualFile), true)
        if (editor != null) {
            fill(dir.project, editor, templateName, baseName)
        }
        return file
    }

    companion object {
        const val KIND_MAIN = "main"
        const val KIND_MODULE = "module"
        const val KIND_CLASS = "class"

        /** The new file's content, with the module / class name and class type as template fields. */
        fun template(project: Project, kind: String, name: String): Template {
            val template = TemplateManager.getInstance(project).createTemplate("", "")
            template.isToReformat = false
            when (kind) {
                KIND_MODULE -> {
                    template.addTextSegment("module ")
                    template.addVariable("NAME", ConstantNode(name), ConstantNode(name), true)
                    template.addTextSegment(";\n\n")
                    template.addEndVariable()
                    template.addTextSegment("\n")
                }
                KIND_CLASS -> {
                    template.addTextSegment("class ")
                    template.addVariable("NAME", ConstantNode(name), ConstantNode(name), true)
                    template.addTextSegment(";\n\nclasstype ")
                    template.addVariable("TYPE", ConstantNode("int"), ConstantNode("int"), true)
                    template.addTextSegment(";\n\n")
                    template.addEndVariable()
                    template.addTextSegment("\n")
                }
                else -> {
                    template.addTextSegment("int main()\n{\n    ")
                    template.addEndVariable()
                    template.addTextSegment("return 0;\n}\n")
                }
            }
            return template
        }

        fun fill(project: Project, editor: Editor, kind: String, name: String) {
            editor.caretModel.moveToOffset(0)
            TemplateManager.getInstance(project).startTemplate(editor, template(project, kind, name))
        }
    }
}
