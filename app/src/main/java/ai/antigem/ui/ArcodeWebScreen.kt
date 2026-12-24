package ai.antigem.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import ai.antigem.ui.arcode.ArcodeDesktopProxy
import ai.antigem.ui.arcode.ArcodeNativeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The ported Arcode Desktop UI.
 *
 * A local loopback proxy ([ArcodeDesktopProxy]) serves the bundled Electron renderer,
 * re-adds the preload shim to every page and relays `/api/*` plus WebSocket traffic to
 * the bridge. [ArcodeNativeBridge] answers the renderer's desktop IPC on `ArcodeNative`.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ArcodeWebScreen(
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var proxy by remember { mutableStateOf<ArcodeDesktopProxy?>(null) }
    var bridge by remember { mutableStateOf<ArcodeNativeBridge?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }

    val webViewRef = remember { arrayOfNulls<WebView>(1) }

    fun startProxy() {
        loading = true
        error = null
        scope.launch {
            try {
                val started = withContext(Dispatchers.IO) { ArcodeDesktopProxy(context) }
                proxy = started
                bridge = ArcodeNativeBridge(
                    context = context,
                    webViewProvider = { webViewRef[0] },
                    proxyBaseUrl = { started.baseUrl },
                    onOpenExternal = { url ->
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }
                    },
                )
                loading = false
                Log.d(TAG, "Arcode proxy ready at ${started.baseUrl}")
            } catch (e: Exception) {
                Log.e(TAG, "proxy start failed", e)
                error = e.message ?: "Could not start the Arcode desktop proxy."
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { startProxy() }

    DisposableEffect(Unit) {
        onDispose { proxy?.stop() }
    }

    BackHandler {
        val view = webViewRef[0]
        if (view != null && view.canGoBack()) view.goBack() else onClose()
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to AntiGem",
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(text = "Arcode Desktop", style = MaterialTheme.typography.titleMedium)
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                val target = proxy?.baseUrl
                val message = error

                when {
                    loading || (target == null && message == null) -> CircularProgressIndicator()

                    message != null -> Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(24.dp),
                    ) {
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                        )
                        Button(onClick = { startProxy() }) { Text("Try again") }
                    }

                    target != null -> AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                webViewRef[0] = this
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.databaseEnabled = true
                                settings.cacheMode = WebSettings.LOAD_DEFAULT
                                settings.mediaPlaybackRequiresUserGesture = false
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false

                                bridge?.let { addJavascriptInterface(it, "ArcodeNative") }

                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean {
                                        val url = request?.url?.toString() ?: return false
                                        if (url.startsWith(target)) return false
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                        }
                                        return true
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        // The renderer resolves the sidecar URL from DesktopEvents.
                                        bridge?.emitSidecar()
                                    }
                                }

                                loadUrl(target)
                            }
                        },
                        update = { view ->
                            if (view.url == null) view.loadUrl(target)
                        },
                    )
                }
            }
        }
    }
}

private const val TAG = "ArcodeWebScreen"

@Composable
fun ArcodeOverlayPills(
    licenseStatus: ai.antigem.license.LicenseManager.LicenseStatus,
    onOpenArcodeUi: () -> Unit,
    onOpenLicense: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(top = 56.dp, end = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                onClick = onOpenArcodeUi,
                shape = RoundedCornerShape(16.dp),
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)
            ) {
                Text(
                    text = "Arcode UI",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
            Surface(
                onClick = onOpenLicense,
                shape = RoundedCornerShape(16.dp),
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f)
            ) {
                val badge = when (licenseStatus) {
                    is ai.antigem.license.LicenseManager.LicenseStatus.Trial -> {
                        val h = (licenseStatus.remainingMs / 3_600_000L).coerceAtLeast(0L)
                        "Trial ${h}h"
                    }
                    is ai.antigem.license.LicenseManager.LicenseStatus.Activated -> "Pro"
                    is ai.antigem.license.LicenseManager.LicenseStatus.Expired -> "Locked"
                }
                Text(
                    text = badge,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
        }
    }
}
