package club.xiaojiawei.hsscript.status

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** Lossless PNG encoding for synchronous recovery evidence. */
internal object RecoveryPngWriter {
    fun write(image: BufferedImage, file: File): Boolean {
        val writers = ImageIO.getImageWritersByFormatName("png")
        if (!writers.hasNext()) return false
        val writer = writers.next()
        try {
            val stream = ImageIO.createImageOutputStream(file) ?: return false
            stream.use {
                writer.output = it
                val options = writer.defaultWriteParam
                if (options.canWriteCompressed()) {
                    options.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    options.compressionQuality = 0.75f
                }
                writer.write(null, IIOImage(image, null, null), options)
            }
            return true
        } finally {
            writer.dispose()
        }
    }
}
