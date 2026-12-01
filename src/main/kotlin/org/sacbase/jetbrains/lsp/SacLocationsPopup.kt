package org.sacbase.jetbrains.lsp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.ui.awt.RelativePoint
import java.awt.event.MouseEvent
import java.net.URI
import java.nio.file.Path

/**
 * Handles the language server's `sac.showLocations` code lens command: arguments are a title and
 * a list of `{uri, line, character, label}`. One location opens directly; several are listed.
 */
object SacLocationsPopup {
    const val COMMAND = "sac.showLocations"

    data class Location(val uri: String, val line: Int, val character: Int, val label: String)

    fun parse(arguments: List<Any?>?): Pair<String, List<Location>> {
        val title = (arguments?.getOrNull(0) as? JsonElement)?.takeIf { it.isJsonPrimitive }?.asString
            ?: arguments?.getOrNull(0) as? String ?: "Locations"
        val list = arguments?.getOrNull(1) as? JsonArray ?: JsonArray()
        val locations = list.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            Location(
                item.get("uri")?.asString ?: return@mapNotNull null,
                item.get("line")?.asInt ?: 0,
                item.get("character")?.asInt ?: 0,
                item.get("label")?.asString.orEmpty(),
            )
        }
        return title to locations
    }

    fun show(project: Project, arguments: List<Any?>?, event: MouseEvent?) {
        val (title, locations) = parse(arguments)
        when (locations.size) {
            0 -> JBPopupFactory.getInstance().createMessage("$title: none found").let { popup ->
                if (event != null) popup.show(RelativePoint(event)) else popup.showInFocusCenter()
            }
            1 -> navigate(project, locations.single())
            else -> JBPopupFactory.getInstance()
                .createPopupChooserBuilder(locations)
                .setTitle(title)
                .setRenderer(com.intellij.ui.SimpleListCellRenderer.create("") { it.label })
                .setItemChosenCallback { navigate(project, it) }
                .createPopup()
                .let { popup -> if (event != null) popup.show(RelativePoint(event)) else popup.showInFocusCenter() }
        }
    }

    private fun navigate(project: Project, location: Location) {
        val file = runCatching { VfsUtil.findFile(Path.of(URI(location.uri)), true) }.getOrNull() ?: return
        OpenFileDescriptor(project, file, location.line, location.character).navigate(true)
    }
}
