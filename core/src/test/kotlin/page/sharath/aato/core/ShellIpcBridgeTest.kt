package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

class ShellIpcBridgeTest {

    private fun runSh(
        bridge: ShellIpcBridge,
        token: String,
        command: String,
        fractionalSleep: Boolean = true,
    ): Triple<Int, String, String> {
        val preamble = ShellIpcBridge.buildShellPreamble(
            useFileDrop = true,
            fractionalSleepSupported = fractionalSleep,
        )
        val pb = ProcessBuilder("/bin/sh", "-c", "$preamble\n$command").apply {
            environment()["AATO_IPC_DIR"] = bridge.ipcDir.absolutePath
            environment()["AATO_IPC_TOKEN"] = token
            environment()["TMPDIR"] = bridge.ipcDir.parentFile.absolutePath
        }
        bridge.acquireActiveWindow().use {
            val proc = pb.start()
            val out = proc.inputStream.readBytes().toString(StandardCharsets.UTF_8)
            val err = proc.errorStream.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue("Shell command timed out", proc.waitFor(10, TimeUnit.SECONDS))
            return Triple(proc.exitValue(), out, err)
        }
    }

    @Test
    fun fileDropPreambleHasZeroNcOrBase64Dependencies() {
        val preamble = ShellIpcBridge.buildShellPreamble(useFileDrop = true)
        assertFalse("File-drop preamble must not invoke nc", preamble.contains("toybox nc"))
        assertFalse("File-drop preamble must not invoke nc", preamble.contains(" nc "))
        assertFalse("File-drop preamble must not invoke base64", preamble.contains("base64"))
    }

    @Test
    fun fileDropHandlesCompoundCommandsExitCodesAndPipedJson() {
        val tmpRoot = Files.createTempDirectory("aato-ipc-test-").toFile()
        val ipcDir = File(tmpRoot, "ipc")
        val token = UUID.randomUUID().toString().replace("-", "")

        val bridge = ShellIpcBridge(ipcDir = ipcDir, ipcToken = token) { req ->
            when (req.tool) {
                "phone" -> when (req.args.firstOrNull()) {
                    "state" -> ShellIpcBridge.Response(0, """{"package":"com.huawei.browser","screen":"2800x1840"}""" + "\n")
                    "echo_arg" -> ShellIpcBridge.Response(0, req.args.drop(1).joinToString("|") + "\n")
                    else -> ShellIpcBridge.Response(1, "unknown phone subcommand\n")
                }
                "data" -> when (req.args.firstOrNull()) {
                    "items" -> ShellIpcBridge.Response(0, """[{"v":10},{"v":25.5},{"v":4.5}]""" + "\n")
                    else -> ShellIpcBridge.Response(1, "unknown data source\n")
                }
                "json" -> {
                    val res = PhoneCli.dispatchJson(req.args, req.stdin)
                    val text = if (res.exitCode == 0) res.stdout else res.stdout + res.stderr
                    ShellIpcBridge.Response(res.exitCode, text)
                }
                else -> ShellIpcBridge.Response(1, "unknown tool\n")
            }
        }

        try {
            // 1. Compound shell command (`phone state | grep ...`)
            val (c1, o1, e1) = runSh(bridge, token, "phone state | grep -o '2800x1840'")
            assertEquals("stderr=$e1", 0, c1)
            assertEquals("2800x1840", o1.trim())

            // 2. Non-zero exit code propagation
            val (c2, o2, _) = runSh(bridge, token, "phone badcmd || echo recovered")
            assertEquals(0, c2)
            assertTrue(o2.contains("recovered"))

            // 3. Quoted args with spaces and escaped quotes
            val (c3, o3, e3) = runSh(bridge, token, """phone echo_arg "hello world" 'a "b" c'""")
            assertEquals("stderr=$e3", 0, c3)
            assertEquals("""hello world|a "b" c""", o3.trim())

            // 4. Concurrent pipeline: `data items | json sum v` (two simultaneous IPC subshells + raw stdinFile)
            val (c4, o4, e4) = runSh(bridge, token, "data items | json sum v")
            assertEquals("stderr=$e4", 0, c4)
            assertEquals("40.00", o4.trim())

            // 5. Concurrent pipeline: `data items | json count`
            val (c5, o5, e5) = runSh(bridge, token, "data items | json count")
            assertEquals("stderr=$e5", 0, c5)
            assertEquals("3", o5.trim())
        } finally {
            bridge.close()
            tmpRoot.deleteRecursively()
        }
    }
}
