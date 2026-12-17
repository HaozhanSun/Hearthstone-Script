package club.xiaojiawei.hsscript.status

import java.awt.image.BufferedImage
import java.nio.file.Files
import java.util.Random
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecoveryPngWriterTest {
    @Test
    fun `recovery encoding preserves every pixel`() {
        val dir = Files.createTempDirectory("recovery-png-test").toFile()
        try {
            val random = Random(966)
            for (type in listOf(BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_INT_ARGB, BufferedImage.TYPE_3BYTE_BGR)) {
                val image = BufferedImage(103, 79, type)
                for (y in 0 until image.height) for (x in 0 until image.width) image.setRGB(x, y, random.nextInt())
                val output = dir.resolve("test-$type.png")
                assertTrue(RecoveryPngWriter.write(image, output))
                val decoded = ImageIO.read(output)
                for (y in 0 until image.height) for (x in 0 until image.width) {
                    assertEquals(image.getRGB(x, y), decoded.getRGB(x, y))
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `unwritable destination fails without reporting success`() {
        val dir = Files.createTempDirectory("recovery-png-denial").toFile()
        try {
            val image = BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB)
            val result = runCatching { RecoveryPngWriter.write(image, dir.resolve("missing/out.png")) }.getOrDefault(false)
            assertFalse(result)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `report recovery encoding benchmark`() {
        val dir = Files.createTempDirectory("recovery-png-benchmark").toFile()
        try {
            val names = listOf(
                "v565-result-loop-20261004-223540-274.png",
                "v568-rank-result-screen-20261005-160420-871.png",
                "v570-defeat-result-20261005-181755-903.png",
            )
            for (name in names) {
                val image = requireNotNull(javaClass.getResourceAsStream("/club/xiaojiawei/hsscript/status/surrender/$name"))
                    .use { ImageIO.read(it) }
                val rgb = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
                rgb.createGraphics().let { graphics -> graphics.drawImage(image, 0, 0, null); graphics.dispose() }
                val before = dir.resolve("before.png")
                val after = dir.resolve("after.png")
                fun measure(output: java.io.File, write: () -> Boolean): Long {
                    Files.deleteIfExists(output.toPath())
                    val start = System.nanoTime()
                    check(write())
                    return (System.nanoTime() - start) / 1_000_000
                }
                repeat(2) { check(ImageIO.write(rgb, "png", before)); check(RecoveryPngWriter.write(rgb, after)) }
                val baseline = mutableListOf<Long>()
                val candidate = mutableListOf<Long>()
                repeat(5) {
                    baseline += measure(before) { ImageIO.write(rgb, "png", before) }
                    candidate += measure(after) { RecoveryPngWriter.write(rgb, after) }
                }
                println("RECOVERY_PNG_BENCHMARK fixture=$name beforeP50Ms=${baseline.sorted()[2]} " +
                    "afterP50Ms=${candidate.sorted()[2]} beforeBytes=${before.length()} afterBytes=${after.length()}")
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
