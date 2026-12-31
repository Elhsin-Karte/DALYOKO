package com.example.dalyoko.ui.markdown

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.ByteArrayInputStream
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

private const val KATEX_BASE_URL = "https://katex.local/"
private const val RENDER_TIMEOUT_MS = 3_000L
private const val FONT_POLL_INTERVAL_MS = 50L
private const val MAX_FONT_POLLS = 60
private val KATEX_FONT_PATH_REGEX = Regex("/fonts/[A-Za-z0-9._-]+\\.(woff2|woff|ttf)")

private object MathRendererAssetCache {
    @Volatile private var html: String? = null
    private const val MAX_ASSET_BYTES = 4 * 1024 * 1024
    private val assetBytesMap = LinkedHashMap<String, ByteArray>(64, 0.75f, true)
    private var assetBytesTotal = 0

    fun loadHtml(context: Context): String {
        html?.let { return it }
        return synchronized(this) {
            html ?: context.applicationContext.assets.open("katex/renderer.html").bufferedReader().use { it.readText() }
                .also { html = it }
        }
    }

    /** Bounded shared byte cache so N formula WebViews do not repeatedly open & inflate assets/fonts from the APK zip. */
    fun assetBytes(context: Context, assetPath: String): ByteArray {
        synchronized(assetBytesMap) {
            assetBytesMap[assetPath]?.let { return it }
        }
        val bytes = context.applicationContext.assets.open(assetPath).use { it.readBytes() }
        synchronized(assetBytesMap) {
            val size = bytes.size
            if (size <= MAX_ASSET_BYTES) {
                assetBytesMap.put(assetPath, bytes)?.let { assetBytesTotal -= it.size }
                assetBytesTotal += size
                val it = assetBytesMap.entries.iterator()
                while (it.hasNext() && assetBytesTotal > MAX_ASSET_BYTES) {
                    val eldest = it.next()
                    if (eldest.key == assetPath && assetBytesMap.size == 1) break
                    assetBytesTotal -= eldest.value.size
                    it.remove()
                }
            }
        }
        return bytes
    }

    fun cachedAssetBytesForTest(): Int = synchronized(assetBytesMap) { assetBytesTotal }
}

internal data class MathRenderRequest(
    val latex: String,
    val displayMode: Boolean,
    val color: Int,
    val fontSizeCss: Float,
)

internal data class MathContentSize(
    val widthDp: Int,
    val heightDp: Int,
    val baselineDp: Int,
)

internal class LocalMathWebView(context: Context) : WebView(context) {
    var pageReady = false
    var requestedRender: MathRenderRequest? = null
    var pendingRender: (() -> Unit)? = null
    var cssPixelsPerDp: Float? = null
    var onFailure: () -> Unit = {}

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        if (width > 0 && pageReady && cssPixelsPerDp == null) {
            post {
                requestedRender = null
                pendingRender?.invoke()
            }
        }
    }

    override fun destroy() {
        requestedRender = null
        pendingRender = null
        cssPixelsPerDp = null
        onFailure = {}
        super.destroy()
    }
}

@Composable
internal fun rememberMathWebView(): LocalMathWebView? {
    val context = LocalContext.current
    val engine = remember(context) { runCatching { createLocalMathWebView(context) }.getOrNull() }
    DisposableEffect(engine) {
        onDispose { engine?.destroy() }
    }
    return engine
}

@Composable
internal fun LatexFormula(
    latex: String,
    displayMode: Boolean,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    fontSize: TextUnit = 16.sp,
    engine: LocalMathWebView? = rememberMathWebView(),
    onSize: (MathContentSize) -> Unit = {},
) {
    val density = LocalDensity.current
    val maximumHeight = 360
    var rendered by remember(latex, displayMode, engine) { mutableStateOf(false) }
    var failed by remember(latex, displayMode, engine) { mutableStateOf(false) }
    var contentHeight by remember(latex, displayMode, engine, maximumHeight) {
        mutableIntStateOf(if (displayMode) maximumHeight else 28)
    }
    var contentWidth by remember(latex, displayMode, engine) { mutableIntStateOf(1) }
    val fontSizeDp = with(density) { fontSize.toDp().value }
    val accessibleModifier = if (rendered) {
        Modifier.semantics { contentDescription = "数学公式：$latex" }
    } else {
        Modifier
    }

    LaunchedEffect(engine, latex, displayMode, color, fontSize) {
        if (engine != null) {
            delay(RENDER_TIMEOUT_MS)
            if (!rendered) failed = true
        }
    }

    if (engine == null || failed) {
        Text(latex, modifier = modifier, color = color, fontSize = fontSize)
        return
    }

    if (displayMode) {
        BoxWithConstraints(modifier = modifier) {
            val viewportWidth = maxWidth
            Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                MathWebView(
                    engine = engine,
                    latex = latex,
                    displayMode = true,
                    color = color,
                    fontSizeDp = fontSizeDp,
                    onRendered = { height, width, baseline ->
                        contentHeight = height
                        contentWidth = width
                        onSize(MathContentSize(width, height, baseline))
                        rendered = true
                    },
                    onFailure = { failed = true },
                    modifier = Modifier.width(contentWidth.dp.coerceAtLeast(viewportWidth))
                        .height(contentHeight.dp.coerceIn(40.dp, 360.dp))
                        .then(accessibleModifier),
                )
            }
        }
    } else {
        MathWebView(
            engine = engine,
            latex = latex,
            displayMode = false,
            color = color,
            fontSizeDp = fontSizeDp,
            onRendered = { height, width, baseline ->
                contentHeight = height
                contentWidth = width
                onSize(MathContentSize(width, height, baseline))
                rendered = true
            },
            onFailure = { failed = true },
            modifier = modifier.then(accessibleModifier),
        )
    }
}

@Composable
private fun MathWebView(
    engine: LocalMathWebView,
    latex: String,
    displayMode: Boolean,
    color: Color,
    fontSizeDp: Float,
    onRendered: (heightDp: Int, widthDp: Int, baselineDp: Int) -> Unit,
    onFailure: () -> Unit,
    modifier: Modifier,
) {
    val density = LocalDensity.current
    AndroidView(
        factory = { engine },
        modifier = modifier,
        update = { webView ->
            webView.onFailure = onFailure
            webView.pendingRender = {
                val scale = webView.cssPixelsPerDp ?: 1f
                val request = MathRenderRequest(latex, displayMode, color.toArgb(), fontSizeDp / scale)
                if (webView.requestedRender != request) {
                    webView.requestedRender = request
                    val formula = JsonPrimitive(latex).toString()
                    val cssColor = JsonPrimitive(
                        String.format(Locale.US, "#%06X", request.color and 0xFFFFFF),
                    ).toString()
                    webView.evaluateJavascript(
                        "window.renderMath($formula, $displayMode, $cssColor, ${request.fontSizeCss})",
                    ) { result ->
                        if (webView.requestedRender != request) return@evaluateJavascript
                        if (result != "true") {
                            onFailure()
                        } else {
                            measureWhenFontsReady(webView, request) { measurements ->
                                if (webView.requestedRender != request) return@measureWhenFontsReady
                                val values = runCatching {
                                    Json.parseToJsonElement(measurements).jsonArray
                                }.getOrNull()
                                val ok = values?.getOrNull(0)?.jsonPrimitive?.boolean
                                if (ok != true) {
                                    onFailure()
                                } else {
                                    if (webView.cssPixelsPerDp == null) {
                                        val measuredScale = cssPixelsPerDp(
                                            viewWidthPx = webView.width,
                                            viewportWidthCss = values.getOrNull(3)?.jsonPrimitive?.float,
                                            density = density.density,
                                        )
                                        if (measuredScale != null) {
                                            webView.cssPixelsPerDp = measuredScale
                                            if (kotlin.math.abs(measuredScale - 1f) > 0.001f) {
                                                webView.requestedRender = null
                                                webView.pendingRender?.invoke()
                                                return@measureWhenFontsReady
                                            }
                                        }
                                    }
                                    val resultScale = webView.cssPixelsPerDp ?: 1f
                                    val height = ((values.getOrNull(1)?.jsonPrimitive?.int ?: 40) * resultScale)
                                        .roundToInt().coerceAtLeast(1)
                                    val width = ((values.getOrNull(2)?.jsonPrimitive?.int ?: 1) * resultScale)
                                        .roundToInt().coerceAtLeast(1)
                                    val baselineCss = values.getOrNull(4)?.jsonPrimitive?.float
                                        ?: (height / resultScale)
                                    val baseline = (baselineCss * resultScale).roundToInt().coerceIn(0, height)
                                    onRendered(height, width, baseline)
                                }
                            }
                        }
                    }
                }
            }
            if (webView.pageReady) webView.pendingRender?.invoke()
        },
    )
}

internal fun cssPixelsPerDp(viewWidthPx: Int, viewportWidthCss: Float?, density: Float): Float? {
    if (viewWidthPx <= 0 || viewportWidthCss == null || viewportWidthCss <= 0f || density <= 0f) return null
    return (viewWidthPx / density / viewportWidthCss).takeIf { it.isFinite() && it > 0f }
}

private fun measureWhenFontsReady(
    webView: LocalMathWebView,
    request: MathRenderRequest,
    attempt: Int = 0,
    onResult: (String) -> Unit,
) {
    if (webView.requestedRender != request) return
    webView.evaluateJavascript("document.fonts.status") { status ->
        if (webView.requestedRender != request) return@evaluateJavascript
        when {
            status == "\"loaded\"" -> webView.evaluateJavascript("window.measureMath()", onResult)
            attempt >= MAX_FONT_POLLS -> onResult("null")
            else -> webView.postDelayed({
                measureWhenFontsReady(webView, request, attempt + 1, onResult)
            }, FONT_POLL_INTERVAL_MS)
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createLocalMathWebView(context: Context): LocalMathWebView {
    val webView = LocalMathWebView(context)
    webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
    webView.setBackgroundColor(AndroidColor.TRANSPARENT)
    webView.isVerticalScrollBarEnabled = false
    webView.isHorizontalScrollBarEnabled = false
    webView.overScrollMode = View.OVER_SCROLL_NEVER
    webView.settings.apply {
        javaScriptEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        domStorageEnabled = false
        blockNetworkImage = true
        // The fake HTTPS origin is served locally; CSP and the interceptor reject every other URL.
        blockNetworkLoads = false
        loadsImagesAutomatically = false
        mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        mediaPlaybackRequiresUserGesture = true
        setSupportMultipleWindows(false)
    }
    webView.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (request.isForMainFrame && request.url.scheme == "data") return null
            val url = request.url
            val asset = if (url.host == "katex.local") {
                when (url.path) {
                    "/katex.min.js" -> "katex/katex.min.js" to "application/javascript"
                    "/katex.min.css" -> "katex/katex.min.css" to "text/css"
                    else -> url.path
                        ?.takeIf { KATEX_FONT_PATH_REGEX.matches(it) }
                        ?.let { "katex$it" to fontMime(it) }
                }
            } else {
                null
            }
            if (asset == null) return blockedResponse()
            return runCatching {
                val bytes = MathRendererAssetCache.assetBytes(context, asset.first)
                WebResourceResponse(
                    asset.second,
                    null,
                    200,
                    "OK",
                    // Bundled local assets are immutable; allowing shared WebView HTTP cache avoids re-streaming fonts per formula.
                    mapOf("Cache-Control" to "public, max-age=31536000, immutable"),
                    ByteArrayInputStream(bytes),
                )
            }.getOrElse { blockedResponse() }
        }

        override fun onPageFinished(view: WebView, url: String) {
            (view as LocalMathWebView).pageReady = true
            view.pendingRender?.invoke()
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: android.webkit.WebResourceError,
        ) {
            if (request.isForMainFrame) (view as LocalMathWebView).onFailure()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            (view as LocalMathWebView).onFailure()
            return true
        }
    }
    val html = MathRendererAssetCache.loadHtml(context)
    webView.loadDataWithBaseURL(KATEX_BASE_URL, html, "text/html", "utf-8", null)
    return webView
}

private fun fontMime(path: String): String = when {
    path.endsWith(".woff2") -> "font/woff2"
    path.endsWith(".woff") -> "font/woff"
    else -> "font/ttf"
}

private fun blockedResponse() = WebResourceResponse(
    "text/plain",
    "utf-8",
    403,
    "Blocked",
    emptyMap(),
    ByteArrayInputStream(ByteArray(0)),
)
