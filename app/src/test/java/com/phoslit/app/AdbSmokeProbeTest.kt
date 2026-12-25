package com.phoslit.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Opportunistic ADB smoke probe. CI has no device attached, so this test can
 * never fail on absence — it reports "ADB: skipped (no device)". When a device
 * IS attached it verifies the built debug APK is installable metadata-wise:
 * package presence and ABI, and fails only if an installed package is broken.
 */
class AdbSmokeProbeTest {

    private fun adbPath(): String? {
        val exe = if (isWindows()) "adb.exe" else "adb"
        val fromEnv = listOfNotNull(
            System.getenv("ANDROID_HOME"),
            System.getenv("ANDROID_SDK_ROOT")
        ).asSequence()
            .map { File(it, "platform-tools/$exe") }
            .firstOrNull { it.exists() }
        if (fromEnv != null) return fromEnv.absolutePath
        // Fall back to a PATH lookup ("where adb" / "which adb").
        val probe = ProcessBuilder(if (isWindows()) listOf("where", "adb") else listOf("which", "adb"))
            .redirectErrorStream(true)
        return runCatching {
            val p = probe.start()
            val out = p.inputStream.bufferedReader().readText().trim().lineSequence().first()
            val ok = p.waitFor(5, TimeUnit.SECONDS) && out.isNotEmpty() && File(out).exists()
            if (ok) out else null
        }.getOrNull()
    }

    private fun isWindows(): Boolean {
        val os = System.getProperty("os.name") ?: ""
        return os.lowercase().contains("win")
    }

    private fun run(exe: String, vararg args: String): Pair<Int, String> {
        val pb = ProcessBuilder(listOf(exe) + args.toList()).redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText().trim()
        val done = p.waitFor(15, TimeUnit.SECONDS)
        if (!done) p.destroyForcibly()
        return (if (done) p.exitValue() else -1) to out
    }

    @Test
    fun adbProbeRunsWhenDeviceAttached() {
        val exe = adbPath()
        if (exe == null) {
            println("ADB: skipped (adb not found)")
            return
        }
        val (code, devices) = run(exe, "devices")
        val attached = devices.lines()
            .drop(1)
            .count { it.endsWith("\tdevice") }
        if (code != 0 || attached == 0) {
            println("ADB: skipped (no device)")
            return
        }
        val (_, abi) = run(exe, "shell", "getprop", "ro.product.cpu.abi")
        println("ADB: $attached device(s) attached, abi=${abi.trim()}")

        // Device present: install the freshly built debug APK, launch the app
        // and fail on any FATAL/shader-compile crash in the logcat window.
        val apk = listOf(
            File("../app/build/outputs/apk/debug/app-debug.apk"),
            File("app/build/outputs/apk/debug/app-debug.apk")
        ).firstOrNull { it.exists() }
        if (apk == null) {
            println("ADB: device attached but debug APK not built yet (install skipped)")
            return
        }
        val (installCode, installOut) = run(exe, "install", "-r", "-t", apk.absolutePath)
        println("ADB: install exit=$installCode ${installOut.lineSequence().firstOrNull()}")
        run(exe, "shell", "am", "force-stop", "com.phoslit.app")
        run(exe, "logcat", "-c")
        run(exe, "shell", "am", "start", "-n", "com.phoslit.app/.MainActivity")
        Thread.sleep(6000L) // let the GL context compile shaders and hit idle
        val (logCode, logcat) = run(exe, "logcat", "-d", "-s", "AndroidRuntime:E", "phosLitGL:E")
        val fatal = logcat.contains("FATAL EXCEPTION")
        val shaderError = logcat.contains(Regex("(?i)shader (compile|link) (error|failed)"))
        run(exe, "shell", "am", "force-stop", "com.phoslit.app")
        assertTrue("device launch produced a FATAL EXCEPTION:\n$logcat", !fatal)
        assertTrue("device launch produced a shader compile/link error:\n$logcat",
            !shaderError && logCode == 0)
        println("ADB: launch clean — no FATAL, no shader errors")
    }
}
