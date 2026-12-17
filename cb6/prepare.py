"""Prepare only the CI test checkout. Refuse incompatible frontend versions."""
from pathlib import Path
import shutil
root=Path('app/src/main')
java=root/'java/com/ggtech/pgps4'
def change(s, a, b):
    if s.count(a)!=1: raise RuntimeError('Unsupported PGPS4 source near '+a[:50])
    return s.replace(a,b)
def section(s,a,b,new):
    start=s.index(a)
    return s[:start]+new+s[s.index(b,start):]
p=Path('app/build.gradle.kts')
s=change(p.read_text(),'applicationId = "com.ggtech.pgps4"','applicationId = "com.ggtech.pgps4.cb6l"')
s=change(s,'    packaging {','''    packaging {
        jniLibs.keepDebugSymbols += "**/libbachata_host_loader.so"
        jniLibs.keepDebugSymbols += "**/libwinlator.so"''')
# Use the runner's own debug signing identity for this isolated package.
s=section(s,'    signingConfigs {','    namespace =','')
p.write_text(s)
p=root/'AndroidManifest.xml'
s=change(p.read_text(),'android:label="PGPS4"','android:label="PGPS4 CB6L"')
s=section(s,'            <service\n            android:name=".BionicRuntimeService"', '    </application>', '')
p.write_text(s.replace('android:allowBackup="true"','android:allowBackup="false"'))
p=java/'GameBootManager.kt'
s=section(p.read_text(),'        if (BionicRuntimeClient.isAvailable(ctx)) {','    private fun drawBitmapToSurface','''        resetFpsTracker()
        resetSessionLogFile()
        fexOutputNote = "PGPS4 CB6 • glibc + Vortek"
        return runCatching {
            Cb6Runtime.launch(ctx, ps4Game, onLog = { line ->
                if (line.startsWith("CB6_WAIT ")) lastWaitMs = android.os.SystemClock.elapsedRealtime()
                if (line.startsWith("CB6_RESUMED")) lastWaitMs = -10000L
                appendBridgeLog(line)
            }, onFrame = { drawBitmapToSurface(it) }, onExit = { runtimeExitCode = it })
            ActiveGameSessionInfo(title = title, titleId = safeId, ebootPath = ebootPath,
                sessionDir = sessionDir.absolutePath, bootSummary = "CB6 source build",
                fexBridgeNote = fexOutputNote)
        }
    }

''')
s=section(s,'        BachataControlServer.stop()','        fexOutputNote = "Vortek + ARM64 FEX: Stopped"','        Cb6Runtime.stop()\n')
s=change(s,'if (wantGpu && isGpuOrDriverLogLine(clean))','if (wantGpu && (clean.startsWith("CB6_") || isGpuOrDriverLogLine(clean)))')
# Map the optional state-based control path to the same pad keys as the touch overlay.
for button,old,new in [('Cross (X)','J','N'),('Circle (O)','K','B'),('Square','I','V'),('Triangle','L','C')]:
    s=change(s, f'"{button}" -> "KEY_{old}"', f'"{button}" -> "KEY_{new}"')
s=s.replace('last_session.log','cb6l_session.log').replace('sessions/$safeId','cb6l-sessions/$safeId')
s=s[:s.index('private class CaptainProbe(')].rstrip()+'\n'
p.write_text(s)
p=java/'MainActivity.kt'
p.write_text(p.read_text().replace('last_session.log','cb6l_session.log'))
for old in ('BionicRuntimeService.kt','BionicRuntimeClient.kt'):
    (java/old).unlink()
p=java/'RuntimeEngine.kt'
# Remove obsolete runtime import and launch paths in this package.
s=section(p.read_text(),'    fun installRuntimeFromStream(','    fun sendKey(','''    fun installRuntimeFromStream(context: Context, input: InputStream,
        onProgress: (String) -> Unit): Result<Unit> =
        Result.failure(IllegalStateException("CB6 uses the bundled source build"))

    fun getInbuiltChecklist(context: Context): List<String> = listOf(
        "CB6 • ARM64 glibc + Vortek",
        if (GameConfigManager.getActiveTurnipFile(context) == null)
            "Import Turnip in Graphics" else "Turnip available")

''')
s=section(s,'    fun sendKey(','    fun ensureStoragePermission(','''    fun sendKey(keycode: XKeycode, pressed: Boolean) {
        Cb6Runtime.sendKey(keycode, pressed)
    }

''')
p.write_text(s)
p=java/'BachataControlServer.kt'
s=change(p.read_text(),'HELLO version=2 contract=$contractToken','HELLO version=1')
p.write_text(s)
p=java/'GameConfigManager.kt'
s=change(p.read_text(),'.getString("cb_test_v1", "B") ?: "B"','.getString("cb_test_v1", "D") ?: "D"')
s=change(s,'            log.put("enable", anyLog)','''            log.put("enable", anyLog)
            log.put("filter", "*:Warning")''')
p.write_text(s)
p=java/'SettingsTabsUi.kt'
s=section(p.read_text(),'                var testMode by remember','                val thermalDesc =','''                Text("CB6L • Captain Blood", fontWeight = FontWeight.Bold)
                var linkResult by remember { mutableStateOf("") }
                OutlinedButton(onClick = {
                    val error = Cb6Linker.check()
                    linkResult = if (error.isEmpty()) "JNI OK • Vortek + X11" else "CB6L JNI / $error"
                    if (error.isNotEmpty()) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("CB6L JNI", linkResult))
                    }
                }) { Text("Check JNI") }
                if (linkResult.isNotEmpty()) {
                    Text(linkResult, style = MaterialTheme.typography.bodySmall)
                    if (linkResult.startsWith("CB6L JNI")) Text("Error copied")
                }
                Text("Runs a separate ARM64 core to test GPU markers. Import Turnip below, then open the extracted game.", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = {
                    val report = context.getSharedPreferences("cb_diagnostics", Context.MODE_PRIVATE)
                        .getString("report", null)
                    if (report != null) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("CB6", report))
                    }
                    android.widget.Toast.makeText(context, if (report == null) "No CB6 session" else "CB6L report copied", android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("Copy CB6L report") }
''')
s=s.replace("Engine: Direct Android Bionic (shadPS4 + FEXCore)", "CB6 • shadPS4 ARM64 + FEXCore + Vortek")
s=section(s,'                var vkLoaderMode by remember','                // All packed & imported drivers','''                Text("CB6 uses your selected Turnip driver via Vortek.")
''')
p.write_text(s)
shutil.copyfile(Path(__file__).parent/'Cb6Linker.java',java/'Cb6Linker.java')
shutil.copyfile(Path(__file__).parent/'Cb6Runtime.kt',java/'Cb6Runtime.kt')
p=root/'java/com/winlator/xenvironment/components/VortekRendererComponent.kt'
s=section(p.read_text(), '        var libsLoaded = false', '    @Volatile', '    }\n\n')
s=section(s, '        if (!libsLoaded) {', '        stop()', '''        val error = com.ggtech.pgps4.Cb6Linker.check()
        check(error.isEmpty()) { error }
''')
s=section(s,'    private fun extractRawFd(', '    private fun handleClient(', '')
s=change(s,'        try {\n            val rawFd = extractRawFd(clientFd)','''        var borrowed: android.os.ParcelFileDescriptor? = null
        try {
            val duplicate = android.os.ParcelFileDescriptor.dup(clientFd)
            borrowed = duplicate
            val rawFd = duplicate.fd''')
s=change(s,'                    rawCode == REQUEST_CODE_BACHATA_HANDSHAKE -> {','''                    rawCode == REQUEST_CODE_BACHATA_HANDSHAKE -> {
                        if (payloadLen != 80) {
                            onLog("CB6_STAGE Vortek handshake length mismatch")
                            break
                        }''')
s=change(s,'''        } catch (_: Exception) {
        } finally {
            if (contextPtr != 0L)''','''        } catch (e: LinkageError) {
            onLog("CB6_LINK " + com.ggtech.pgps4.Cb6Linker.describe("Vortek client", e))
        } catch (e: Exception) {
            if (running) onLog("CB6_STAGE Vortek client closed " + e.javaClass.simpleName)
        } finally {
            if (contextPtr != 0L)''')
s=change(s,'''                            input.readFully(reqBytes)
''','''                            input.readFully(reqBytes)
                            val req = ByteBuffer.wrap(reqBytes).order(ByteOrder.LITTLE_ENDIAN)
                            if (req.int != BACHATA_VORTEK_MAGIC || req.short.toInt() != 1 ||
                                req.getShort(8).toInt() != 8 || req.getShort(10).toInt() != 1) {
                                onLog("CB6_STAGE Unsupported Vortek handshake")
                                break
                            }
''')
s=change(s,'            try { Os.close(clientFd)', '            try { borrowed?.close() } catch (_: Exception) {}\n            try { Os.close(clientFd)')
p.write_text(s)
assert 'libsLoaded' not in s and 'loadLibrary("winlator")' not in s
print('Prepared com.ggtech.pgps4.cb6l')
