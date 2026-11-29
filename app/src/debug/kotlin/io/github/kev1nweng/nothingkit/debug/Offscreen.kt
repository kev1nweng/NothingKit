package io.github.kev1nweng.nothingkit.debug

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader

/** A GPU render target of exactly [w]×[h], rendered synchronously, read back as a bitmap. */
internal class Offscreen(val w: Int, val h: Int) {
    private val reader = ImageReader.newInstance(
        w, h, PixelFormat.RGBA_8888, 4,
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
    )
    private val node = RenderNode("offscreen").apply { setPosition(0, 0, w, h) }
    private val renderer = HardwareRenderer().apply {
        setSurface(reader.surface)
        setContentRoot(node)
    }

    /** Images still drawn by recent frames; closed two frames later. */
    private val held = ArrayDeque<Image>()

    /** Wall time of the last render's successful draw: sync, GPU work and present. */
    var lastDrawNanos = 0L
        private set

    fun render(draw: (Canvas) -> Unit): Bitmap {
        val c = node.beginRecording()
        draw(c)
        node.endRecording()
        // HWUI drops frames submitted back to back (its swap-chain-stuffed heuristic; no GPU work
        // is done): wait a little and draw again. Only the successful draw is timed.
        var image: Image? = null
        for (attempt in 0 until 20) {
            val t0 = System.nanoTime()
            val status = renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            lastDrawNanos = System.nanoTime() - t0
            image = reader.acquireNextImage()
            if (image != null) break
            check(status and HardwareRenderer.SYNC_FRAME_DROPPED != 0) { "no image from ${w}x$h render, sync status $status" }
            Thread.sleep(20)
        }
        checkNotNull(image) { "${w}x$h render kept dropping frames" }
        held.addLast(image)
        while (held.size > 2) held.removeFirst().close()
        return Bitmap.wrapHardwareBuffer(image.hardwareBuffer!!, ColorSpace.get(ColorSpace.Named.SRGB))!!
    }

    fun destroy() {
        held.forEach { it.close() }
        held.clear()
        renderer.destroy()
        reader.close()
    }
}
