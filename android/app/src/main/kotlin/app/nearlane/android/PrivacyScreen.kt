package app.nearlane.android

import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/** The privacy page from site/, packed into the app. Nothing is loaded from the internet. */
@Composable
fun PrivacyScreen(onClose: () -> Unit) = Column(Modifier.fillMaxSize().safeDrawingPadding()) {
    Pill("Back", onClose, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
    val background = palette.window.toArgb()
    AndroidView({ context ->
        WebView(context).apply {
            setBackgroundColor(background)
            settings.blockNetworkLoads = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            }
            loadUrl("file:///android_asset/privacy.html")
        }
    }, Modifier.weight(1f))
}
