package com.anees.alldownloader

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.draw.clipToBounds
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anees.alldownloader.data.Settings
import com.anees.alldownloader.ui.AppViewModel
import com.anees.alldownloader.ui.components.Cell
import com.anees.alldownloader.ui.components.Gap
import com.anees.alldownloader.ui.components.HGap
import com.anees.alldownloader.ui.components.ProgressBar
import com.anees.alldownloader.ui.components.Section
import com.anees.alldownloader.ui.components.Separator
import com.anees.alldownloader.ui.components.pressable
import com.anees.alldownloader.ui.theme.AppTheme
import com.anees.alldownloader.ui.theme.TextStyles

/** In-app browser that spots media requests on the page so they can be sent to Grab. */
class BrowserActivity : ComponentActivity() {

    private var web: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val start = intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() } ?: HOME
        setContent {
            val s by Settings.state.collectAsStateWithLifecycle()
            AppTheme(s.theme, s.dynamicColor, s.accent) { Screen(start) }
        }
    }

    override fun onDestroy() { web?.destroy(); web = null; super.onDestroy() }

    private fun grab(url: String) {
        startActivity(
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_URL, url)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    private fun normalize(t: String): String {
        val u = t.trim()
        return when {
            u.contains("://") -> u
            AppViewModel.isUrlLike(u) -> "https://$u"
            else -> "https://www.google.com/search?q=" + Uri.encode(u)
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    private fun Screen(start: String) {
        val c = AppTheme.c
        val focus = LocalFocusManager.current
        var pageUrl by remember { mutableStateOf(start) }
        var pageTitle by remember { mutableStateOf("") }
        var field by remember { mutableStateOf(start) }
        var focused by remember { mutableStateOf(false) }
        var progress by remember { mutableIntStateOf(0) }
        var canBack by remember { mutableStateOf(false) }
        var canForward by remember { mutableStateOf(false) }
        var sheet by remember { mutableStateOf(false) }
        val media = remember { mutableStateListOf<String>() }
        LaunchedEffect(pageUrl) { if (!focused) field = pageUrl }
        BackHandler(canBack) { web?.goBack() }

        Box(Modifier.fillMaxSize().background(c.groupedBg)) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    NavIcon(Icons.Rounded.Close, "Close", true) { finish() }
                    NavIcon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", canBack) { web?.goBack() }
                    NavIcon(Icons.AutoMirrored.Rounded.ArrowForward, "Forward", canForward) { web?.goForward() }
                    HGap(2.dp)
                    Box(
                        Modifier.weight(1f).clip(CircleShape).background(c.fill).padding(horizontal = 14.dp, vertical = 9.dp),
                    ) {
                        BasicTextField(
                            field, { field = it }, singleLine = true,
                            textStyle = TextStyles.subhead.copy(color = c.label),
                            cursorBrush = SolidColor(c.accent),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = {
                                web?.loadUrl(normalize(field)); focus.clearFocus()
                            }),
                            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
                        )
                    }
                    HGap(2.dp)
                    NavIcon(if (progress in 1..99) Icons.Rounded.Close else Icons.Rounded.Refresh,
                        if (progress in 1..99) "Stop" else "Reload", true) {
                        if (progress in 1..99) web?.stopLoading() else web?.reload()
                    }
                }
                if (progress in 1..99) ProgressBar(progress / 100f, Modifier.fillMaxWidth().padding(horizontal = 12.dp))
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = true
                            // Pages sometimes serve a stripped-down site to embedded WebViews ("wv").
                            settings.userAgentString = settings.userAgentString.replace("; wv", "")
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                    val u = request.url.toString()
                                    if (request.isForMainFrame) view.post { media.clear() }
                                    else if (MEDIA_RE.containsMatchIn(u)) view.post {
                                        if (u !in media) { media.add(u); if (media.size > 30) media.removeAt(0) }
                                    }
                                    return null
                                }
                                override fun onPageStarted(view: WebView, u: String, favicon: Bitmap?) {
                                    pageUrl = u; canBack = view.canGoBack(); canForward = view.canGoForward()
                                }
                                override fun onPageFinished(view: WebView, u: String) {
                                    pageUrl = u; canBack = view.canGoBack(); canForward = view.canGoForward()
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView, p: Int) { progress = p }
                                override fun onReceivedTitle(view: WebView, title: String?) { pageTitle = title.orEmpty() }
                            }
                            loadUrl(normalize(start))
                            web = this
                        }
                    },
                    // WebView can paint past its bounds on some GPUs and hide the toolbar.
                    modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                )
            }

            // Floating Grab pill with the count of media spotted on this page.
            Row(
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 20.dp)
                    .clip(CircleShape).background(c.accent).pressable { focus.clearFocus(); sheet = true }
                    .padding(start = 18.dp, end = if (media.isEmpty()) 18.dp else 8.dp, top = 11.dp, bottom = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Download, null, tint = Color.White, modifier = Modifier.size(18.dp))
                HGap(8.dp)
                Text("Grab", style = TextStyles.headline, color = Color.White)
                if (media.isNotEmpty()) {
                    HGap(8.dp)
                    Box(Modifier.size(24.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f)), contentAlignment = Alignment.Center) {
                        Text(media.size.toString(), style = TextStyles.footnote.copy(fontWeight = FontWeight.SemiBold), color = Color.White)
                    }
                }
            }
        }

        if (sheet) ModalBottomSheet(
            onDismissRequest = { sheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = c.groupedBg,
            shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
                Text("Grab", style = TextStyles.title2, color = c.label, modifier = Modifier.padding(horizontal = 24.dp))
                Gap(14.dp)
                Section {
                    Cell("This page", subtitle = pageTitle.ifBlank { pageUrl }, onClick = { sheet = false; grab(pageUrl) })
                }
                Gap(18.dp)
                if (media.isEmpty()) {
                    Text("No media files spotted yet. Play the video on the page, then check again.",
                        style = TextStyles.footnote, color = c.secondary, modifier = Modifier.padding(horizontal = 32.dp))
                } else Section("Spotted on this page") {
                    media.reversed().forEachIndexed { i, u ->
                        if (i > 0) Separator()
                        val host = runCatching { Uri.parse(u).host }.getOrNull().orEmpty()
                        val name = Uri.parse(u).lastPathSegment?.takeIf { it.isNotBlank() } ?: host
                        val type = MEDIA_RE.find(u)?.groupValues?.get(1)?.uppercase().orEmpty()
                        Cell(name, subtitle = listOf(host, type).filter { it.isNotEmpty() }.joinToString(" · "),
                            onClick = { sheet = false; grab(u) })
                    }
                }
            }
        }
    }

    @Composable
    private fun NavIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, enabled: Boolean, onClick: () -> Unit) {
        val c = AppTheme.c
        Box(Modifier.size(36.dp).clip(CircleShape).pressable(enabled = enabled, scale = 0.88f, onClick = onClick), contentAlignment = Alignment.Center) {
            Icon(icon, desc, tint = if (enabled) c.accent else c.tertiary, modifier = Modifier.size(22.dp))
        }
    }

    companion object {
        const val EXTRA_URL = "url"
        private const val HOME = "https://www.google.com"
        private val MEDIA_RE = Regex("""\.(mp4|webm|m4a|mp3|m3u8|mpd)(?:\?|$)""", RegexOption.IGNORE_CASE)
    }
}
