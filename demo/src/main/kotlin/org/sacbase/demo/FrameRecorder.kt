package org.sacbase.demo

import java.awt.Window
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.SwingUtilities

/**
 * Paints the IDE frame (and the popups it owns) into images, without any screen recording
 * permission. Identical consecutive frames are merged; each written frame's duration goes to
 * durations.txt so the GIF can be assembled afterwards.
 */
class FrameRecorder(private val frame: JFrame, private val out: Path, private val scale: Double) {
    private val writer = Executors.newSingleThreadExecutor()
    private var last: IntArray? = null
    private var lastTime = 0L
    private var index = 0
    private val durations = mutableListOf<Long>()

    /** Call on the EDT. */
    fun capture() {
        val root = frame.rootPane
        if (!root.isShowing) return
        val w = (root.width * scale).toInt()
        val h = (root.height * scale).toInt()
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.scale(scale, scale)
        root.paint(g)
        val rootOnScreen = root.locationOnScreen
        for (window in Window.getWindows()) {
            if (window === frame || !window.isShowing || !ownedBy(window)) continue
            val at = window.locationOnScreen
            val child = g.create(at.x - rootOnScreen.x, at.y - rootOnScreen.y, window.width, window.height)
            window.paint(child)
            child.dispose()
        }
        g.dispose()

        val pixels = (image.raster.dataBuffer as DataBufferInt).data
        val now = System.currentTimeMillis()
        if (last != null && pixels.contentEquals(last)) return
        if (last != null) durations += now - lastTime
        last = pixels
        lastTime = now
        val file = out.resolve("frame_%05d.png".format(index++))
        writer.execute { ImageIO.write(image, "png", file.toFile()) }
    }

    private fun ownedBy(window: Window): Boolean {
        var owner: Window? = window.owner
        while (owner != null) {
            if (owner === frame) return true
            owner = owner.owner
        }
        return SwingUtilities.getWindowAncestor(window) === frame
    }

    fun finish(holdLastMs: Long) {
        if (last != null) durations += System.currentTimeMillis() - lastTime + holdLastMs
        writer.shutdown()
        writer.awaitTermination(1, TimeUnit.MINUTES)
        Files.writeString(out.resolve("durations.txt"), durations.joinToString("\n"))
    }
}
