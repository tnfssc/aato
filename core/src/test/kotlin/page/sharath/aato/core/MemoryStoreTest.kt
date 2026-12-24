package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream

class MemoryStoreTest {
    @Test
    fun createsLayoutInlinesValuesAndBlocksTraversal() {
        val dir = Files.createTempDirectory("aato-mem-test")
        try {
            val store = MemoryStore(dir)
            store.writeText("/memory/values.md", "# Values\n- Always split dinner equally\n")
            store.writeText("/memory/notes/tokyo.md", "# Tokyo Trip\nHotel: $612.00\n")

            val ctx = store.buildStartupContext()
            assertTrue(ctx.contains("Always split dinner equally"))
            assertTrue(ctx.contains("/memory/notes/tokyo.md: Tokyo Trip"))

            try {
                store.resolveSafe("/memory/../../etc/passwd")
                fail("Should have blocked path traversal")
            } catch (_: SecurityException) {
                // expected
            }

            val zipOut = ByteArrayOutputStream()
            val count = store.exportZip(zipOut)
            assertEquals(2, count)
            val entries = mutableListOf<String>()
            ZipInputStream(zipOut.toByteArray().inputStream()).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    entries.add(e.name)
                }
            }
            assertTrue(entries.contains("memory/values.md"))
            assertTrue(entries.contains("memory/notes/tokyo.md"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
