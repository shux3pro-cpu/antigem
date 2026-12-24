package ai.antigem.ui.arcode

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * Server side of the ported Arcode Desktop IPC.
 *
 * The renderer talks to the preload shim over a MessageChannel; the shim forwards every
 * `Request{id,tag,payload}` here and this class answers with the desktop main handlers:
 * storage namespaces, drafts, files, window/zoom state, theme and the license gate.
 *
 * `@JavascriptInterface` calls must return quickly, so long work is posted and the answer is
 * delivered asynchronously through [deliver].
 */
class ArcodeNativeBridge(
    context: Context,
    private val webViewProvider: () -> WebView?,
    private val proxyBaseUrl: () -> String,
    private val onOpenExternal: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val root = File(appContext.filesDir, "arcode").apply { mkdirs() }
    private val storageDir = File(root, "storage").apply { mkdirs() }
    private val blobDir = File(root, "blobs").apply { mkdirs() }
    private val draftDir = File(root, "drafts").apply { mkdirs() }
    private val settingsFile = File(root, "settings.json")
    private val themeFile = File(root, "theme.json")

    @Volatile
    private var streamingEventsId: Long? = null

    // ------------------------------------------------------------------ entry points

    /** State the renderer reads synchronously, before any RPC can happen. */
    @JavascriptInterface
    fun preload(): String {
        val settings = readSettings()
        val payload = JSONObject()
        payload.put("windowID", WINDOW_ID)
        payload.put("baseUrl", proxyBaseUrl())
        payload.put("bootstrap", JSONObject().apply {
            put("id", WINDOW_ID)
            put("firstLaunchPending", !settings.optBoolean(KEY_FIRST_LAUNCH_DONE, false))
            put("packaged", true)
        })
        // { "<namespace>": { items: [[key, value]...], revision: n } }
        payload.put("storageSnapshot", snapshotAll())
        payload.put("plugins", JSONArray())
        return payload.toString()
    }

    @JavascriptInterface
    fun invoke(requestId: String, tag: String, payloadJson: String) {
        val id = requestId.toLongOrNull() ?: return
        val payload = runCatching { JSONObject(payloadJson.ifBlank { "{}" }) }.getOrElse { JSONObject() }
        main.post {
            try {
                handle(id, tag, payload)
            } catch (e: Exception) {
                Log.w(TAG, "handler $tag failed", e)
                fail(id, e.message ?: "Desktop IPC handler failed")
            }
        }
    }

    @JavascriptInterface
    fun cancel(requestId: String) {
        val id = requestId.toLongOrNull() ?: return
        if (streamingEventsId == id) streamingEventsId = null
    }

    // ------------------------------------------------------------------ dispatch

    private fun handle(id: Long, tag: String, payload: JSONObject) {
        when (tag) {
            // ---- app lifecycle
            "AppAwaitInitialization", "AppReconnectService" ->
                succeed(id, JSONObject().put("url", proxyBaseUrl()))

            "AppReadyDeepLinks", "AppAcknowledgeDeepLinks", "WindowThemeReady",
            "WindowSetFocus", "WindowShow", "AppRelaunch", "WindowRequestAttention" ->
                succeed(id, JSONObject.NULL)

            "AppIsFirstLaunchOnboardingPending" ->
                succeed(id, !readSettings().optBoolean(KEY_FIRST_LAUNCH_DONE, false))

            "AppFinishFirstLaunchOnboarding" -> {
                val createDefault = payload.optBoolean("createDefaultProject", false)
                val dir = ensureDefaultProject(createDefault)
                succeed(id, dir)
            }

            "AppCheckAppExists" -> succeed(id, false)
            "AppResolveAppPath" -> succeed(id, JSONObject.NULL)

            // ---- storage namespaces
            "StorageItems" -> succeed(id, namespacePayload(payload.optString("name", DEFAULT_NAMESPACE)))

            "StorageUpdate" -> {
                val name = payload.optString("name", DEFAULT_NAMESPACE)
                applyStorage(name, payload.optJSONArray("insert"), payload.optJSONArray("remove"))
                val snapshot = namespacePayload(name)
                broadcast("StorageChanged", JSONObject().apply {
                    put("name", name)
                    put("insert", payload.optJSONArray("insert") ?: JSONArray())
                    put("remove", payload.optJSONArray("remove") ?: JSONArray())
                    put("revision", snapshot.optLong("revision", 0))
                })
                succeed(id, snapshot)
            }

            "StorageClear" -> {
                val name = payload.optString("name", DEFAULT_NAMESPACE)
                runCatching { namespaceFile(name).delete() }
                broadcast("StorageChanged", JSONObject().apply {
                    put("name", name)
                    put("insert", JSONArray())
                    put("remove", JSONArray())
                    put("revision", 0)
                })
                succeed(id, JSONObject.NULL)
            }

            // ---- drafts
            "DraftsGet" -> succeed(id, JSONObject().put("value", readDraft(payload.optString("key"))))
            "DraftsSet" -> {
                writeDraft(payload.optString("key"), payload.optString("value", ""))
                succeed(id, JSONObject.NULL)
            }
            "DraftsDelete" -> {
                runCatching { draftFile(payload.optString("key")).delete() }
                succeed(id, JSONObject.NULL)
            }
            "DraftsPutBlob" -> {
                val bytes = decodeBytes(payload.opt("data"))
                succeed(id, if (bytes == null) JSONObject.NULL else putBlob(bytes))
            }
            "DraftsGetBlob" -> {
                val blob = getBlob(payload.optString("id"))
                succeed(id, if (blob == null) JSONObject.NULL else Base64.getEncoder().encodeToString(blob))
            }

            // ---- files
            "FilesOpenDirectoryPicker", "FilesOpenFilePicker" -> succeed(id, JSONObject.NULL)
            "FilesReadPickedFile" -> succeed(id, JSONObject.NULL)
            "FilesReleasePickedFiles", "FilesStartFileDrag", "FilesRevealPath",
            "FilesOpenPath", "FilesSaveFile" -> succeed(id, JSONObject.NULL)

            "FilesOpenBrowser", "FilesOpenExternal" -> {
                val url = payload.optString("url", "")
                if (url.isNotEmpty()) main.post { runCatching { onOpenExternal(url) } }
                succeed(id, if (tag == "FilesOpenExternal") JSONObject.NULL else false)
            }

            "FilesReadClipboardImage" -> succeed(id, JSONObject.NULL)
            "FilesWriteClipboardText" -> {
                val text = payload.optString("text", "")
                runCatching {
                    val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("arcode", text))
                }
                succeed(id, JSONObject.NULL)
            }

            // ---- window / zoom
            "WindowGetFocused" -> succeed(id, true)
            "WindowGetFullscreen" -> succeed(id, false)
            "WindowGetZoomFactor" -> succeed(id, 1.0)
            "WindowGetZoomLevel" -> succeed(id, 0.0)
            "WindowGetPinchZoomEnabled" -> succeed(id, true)
            "WindowSetZoomFactor", "WindowSetZoomLevel", "WindowSetPinchZoomEnabled",
            "WindowSetTitlebar", "WindowSetTrafficLightsPosition", "WindowSetTaskbarBadge",
            "WindowSetTaskbarProgress", "WindowRequestMicrophone", "WindowSetVoiceCallActive",
            "WindowShowToast", "WindowDismissToast", "MenuRunAction",
            "AppSetBackgroundColor", "AppSetForceFocus", "AppRecordFatalRendererError",
            "AppSetNativeTranslations", "AppExportDebugLogs" -> succeed(id, JSONObject.NULL)

            "AppGetSpellcheckEnabled" -> succeed(id, true)
            "AppSetSpellcheckEnabled" -> succeed(id, JSONObject.NULL)

            // ---- arcode extensions
            "arcode:license-status" -> succeed(id, licenseStatus())
            "arcode:license-full-key" -> succeed(id, licenseStatus())
            "arcode:license-manage-open" -> {
                succeed(id, JSONObject.NULL)
            }
            "arcode:theme-get" -> succeed(id, readTheme() ?: JSONObject.NULL)
            "arcode:theme-set" -> {
                val theme = payload.optString("theme", "")
                val ok = THEME_ID.matches(theme)
                if (ok) writeTheme(theme)
                succeed(id, JSONObject().put("ok", ok))
            }
            "arcode:backdrop-luminance" -> succeed(id, 255)
            "arcode:update-status" -> succeed(id, JSONObject().put("ready", false))
            "arcode:update-install", "arcode:update-confirm" -> succeed(id, JSONObject.NULL)
            "arcode:app-version" -> succeed(id, APP_VERSION)
            "arcode:open-website", "arcode:open-private" -> {
                val url = payload.optString("url", "")
                if (url.isNotEmpty()) main.post { runCatching { onOpenExternal(url) } }
                succeed(id, JSONObject.NULL)
            }

            // ---- open event stream: DesktopEvents
            "DesktopEvents" -> {
                streamingEventsId = id
                emitSidecar()
            }

            else -> succeed(id, JSONObject.NULL)
        }
    }

    // ------------------------------------------------------------------ delivery

    private fun succeed(id: Long, value: Any?) {
        val msg = JSONObject()
        msg.put("requestId", id.toString())
        val exit = JSONObject().put("_tag", "Success")
        exit.put("value", value ?: JSONObject.NULL)
        msg.put("exit", exit)
        send(msg)
    }

    private fun fail(id: Long, error: String) {
        val msg = JSONObject().put("requestId", id.toString())
        msg.put("exit", JSONObject().apply {
            put("_tag", "Failure")
            put("cause", JSONArray().put(JSONObject().apply {
                put("_tag", "Fail")
                put("error", error)
            }))
        })
        send(msg)
    }

    private fun broadcast(tag: String, event: JSONObject) {
        val id = streamingEventsId ?: return
        val msg = JSONObject()
        msg.put("requestId", id.toString())
        msg.put("values", JSONArray().put(JSONObject().put("_tag", tag).apply {
            event.keys().forEach { key -> put(key, event.get(key)) }
        }))
        send(msg, isChunk = true)
    }

    fun emitSidecar() {
        broadcast("SidecarChanged", JSONObject().put("url", proxyBaseUrl()))
    }

    private fun send(message: JSONObject, isChunk: Boolean = false) {
        val envelope = JSONObject()
        envelope.put("requestId", message.optString("requestId"))
        if (isChunk) {
            envelope.put("kind", "chunk")
            envelope.put("values", message.optJSONArray("values") ?: JSONArray())
        } else {
            envelope.put("kind", "exit")
            envelope.put("exit", message.optJSONObject("exit") ?: JSONObject.NULL)
        }
        val script = "window.__arcodeDeliver && window.__arcodeDeliver(${JSONObject.quote(envelope.toString())});"
        webViewProvider()?.let { view ->
            main.post { runCatching { view.evaluateJavascript(script, null) } }
        }
    }

    // ------------------------------------------------------------------ storage

    private fun namespaceFile(name: String): File {
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { DEFAULT_NAMESPACE }
        return File(storageDir, "$safe.json")
    }

    private fun namespacePayload(name: String): JSONObject {
        val file = namespaceFile(name)
        val items = JSONArray()
        var revision = 0L
        if (file.isFile) {
            runCatching {
                val obj = JSONObject(file.readText())
                revision = obj.optLong("revision", 0)
                val stored = obj.optJSONArray("items") ?: JSONArray()
                for (i in 0 until stored.length()) items.put(stored.get(i))
            }
        }
        return JSONObject().put("items", items).put("revision", revision)
    }

    private fun snapshotAll(): JSONObject {
        val snapshot = JSONObject()
        storageDir.listFiles()?.forEach { file ->
            if (!file.name.endsWith(".json")) return@forEach
            val name = file.name.removeSuffix(".json")
            val obj = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return@forEach
            snapshot.put(name, JSONObject().apply {
                put("items", obj.optJSONArray("items") ?: JSONArray())
                put("revision", obj.optLong("revision", 0))
            })
        }
        return snapshot
    }

    private fun applyStorage(name: String, insert: JSONArray?, remove: JSONArray?) {
        val file = namespaceFile(name)
        val current = LinkedHashMap<String, String>()
        var revision = 0L
        if (file.isFile) {
            runCatching {
                val obj = JSONObject(file.readText())
                revision = obj.optLong("revision", 0)
                val stored = obj.optJSONArray("items") ?: JSONArray()
                for (i in 0 until stored.length()) {
                    val pair = stored.optJSONArray(i) ?: continue
                    current[pair.optString(0)] = pair.optString(1)
                }
            }
        }
        remove?.let { arr ->
            for (i in 0 until arr.length()) current.remove(entryKey(arr.opt(i)))
        }
        insert?.let { arr ->
            for (i in 0 until arr.length()) {
                val entry = arr.opt(i)
                val pair = entry as? JSONArray
                if (pair != null) current[pair.optString(0)] = pair.optString(1)
                else (entry as? JSONObject)?.let { current[it.optString("key")] = it.optString("value") }
            }
        }
        val items = JSONArray()
        current.forEach { (k, v) -> items.put(JSONArray().put(k).put(v)) }
        runCatching {
            file.writeText(JSONObject().apply {
                put("items", items)
                put("revision", revision + 1)
            }.toString())
        }
    }

    private fun entryKey(entry: Any?): String = when (entry) {
        is JSONArray -> entry.optString(0)
        is JSONObject -> entry.optString("key")
        else -> entry?.toString().orEmpty()
    }

    // ------------------------------------------------------------------ drafts / blobs

    private fun draftFile(key: String): File {
        val safe = key.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "draft" }
        return File(draftDir, "$safe.json")
    }

    private fun readDraft(key: String): Any {
        val file = draftFile(key)
        if (!file.isFile) return JSONObject.NULL
        return runCatching { file.readText() }.getOrDefault("")
    }

    private fun writeDraft(key: String, value: String) {
        runCatching { draftFile(key).writeText(value) }
    }

    private fun putBlob(bytes: ByteArray): String {
        val id = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        runCatching { File(blobDir, id).writeBytes(bytes) }
        return id
    }

    private fun getBlob(id: String): ByteArray? {
        if (id.isEmpty()) return null
        val file = File(blobDir, id)
        return if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
    }

    private fun decodeBytes(value: Any?): ByteArray? {
        val array = value as? JSONArray ?: return null
        val out = ByteArray(array.length())
        for (i in 0 until array.length()) out[i] = array.optInt(i).toByte()
        return out
    }

    // ------------------------------------------------------------------ settings / theme

    private fun readSettings(): JSONObject {
        if (!settingsFile.isFile) return JSONObject()
        return runCatching { JSONObject(settingsFile.readText()) }.getOrElse { JSONObject() }
    }

    private fun ensureDefaultProject(create: Boolean): String {
        val current = readSettings()
        val existing = current.optString(KEY_PROJECT_DIR, "")
        if (existing.isNotEmpty() && File(existing).isDirectory) return existing
        val base = File(appContext.filesDir, "projects").apply { mkdirs() }
        val dir = if (create) File(base, "default").apply { mkdirs() } else base
        runCatching {
            settingsFile.writeText(JSONObject(current.toString()).apply {
                put(KEY_PROJECT_DIR, dir.absolutePath)
                put(KEY_FIRST_LAUNCH_DONE, true)
            }.toString())
        }
        return dir.absolutePath
    }

    private fun readTheme(): String? {
        if (!themeFile.isFile) return null
        return runCatching { JSONObject(themeFile.readText()).optString("id").ifEmpty { null } }.getOrNull()
    }

    private fun writeTheme(id: String) {
        runCatching { themeFile.writeText(JSONObject().put("id", id).toString()) }
    }

    private fun licenseStatus(): JSONObject = JSONObject().apply {
        val prefs = appContext.getSharedPreferences("arcode_license", Context.MODE_PRIVATE)
        put("activated", prefs.getBoolean("activated", false))
        put("skipped", prefs.getBoolean("skipped", false))
        put("key", prefs.getString("license_key", ""))
        put("trial", !prefs.getBoolean("activated", false))
    }

    companion object {
        private const val TAG = "ArcodeNativeBridge"
        private const val WINDOW_ID = "main"
        private const val DEFAULT_NAMESPACE = "default.dat"
        private const val APP_VERSION = "2027.2.21.21-v2-beta"
        private const val KEY_FIRST_LAUNCH_DONE = "firstLaunchOnboardingComplete"
        private const val KEY_PROJECT_DIR = "projectDir"
        private val THEME_ID = Regex("^[a-z][a-z0-9-]{1,32}$", RegexOption.IGNORE_CASE)
    }
}
