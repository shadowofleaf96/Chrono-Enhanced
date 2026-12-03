package com.chrono.mohammedia.ui.chrono

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.chrono.mohammedia.R
import com.chrono.mohammedia.databinding.ActivityChronoWebBinding
import com.chrono.mohammedia.ui.portal.PortalSelectorActivity
import com.chrono.mohammedia.ui.scanner.ScannerActivity
import com.google.android.material.snackbar.Snackbar
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.Executors

class ChronoWebActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChronoWebBinding

    // JS assets injected into every page
    private var cachedXlsxFullJs: String? = null
    private var cachedXlsxPopulateJs: String? = null
    private var cachedContentJs: String? = null
    private var cachedInterceptJs: String? = null
    private var cachedMobileResponsiveCss: String? = null
    private var cachedSalaryTemplateBase64: String? = null
    private var pageCssInjected: Boolean = false
    private var pageInterceptInjected: Boolean = false
    private var pageContentInjected: Boolean = false
    private val downloadExecutor = Executors.newSingleThreadExecutor()

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private var pendingLaunchScanner: Boolean = false

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            pendingPermissionRequest?.grant(pendingPermissionRequest?.resources)
            if (pendingLaunchScanner) {
                pendingLaunchScanner = false
                val intent = Intent(this, ScannerActivity::class.java)
                scannerLauncher.launch(intent)
            }
        } else {
            pendingPermissionRequest?.deny()
            pendingLaunchScanner = false
            Toast.makeText(this, "Permission caméra requise pour le scanner", Toast.LENGTH_SHORT).show()
        }
        pendingPermissionRequest = null
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (filePathCallback != null) {
            val results = if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val data = result.data
                val dataString = data?.dataString
                val clipData = data?.clipData
                when {
                    clipData != null -> Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
                    dataString != null -> arrayOf(Uri.parse(dataString))
                    data?.data != null -> arrayOf(data.data!!)
                    else -> null
                }
            } else {
                null
            }
            filePathCallback?.onReceiveValue(results)
            filePathCallback = null
        }
    }

    private val scannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val code = result.data?.getStringExtra(ScannerActivity.EXTRA_SCANNED_CODE)
            if (!code.isNullOrBlank()) {
                injectScannedBarcode(code)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebView.setWebContentsDebuggingEnabled(true)
        binding = ActivityChronoWebBinding.inflate(layoutInflater)
        setContentView(binding.root)

        loadAssetScripts()
        setupToolbar()
        setupWebView()
        setupListeners()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastUrl = prefs.getString(KEY_LAST_URL, DEFAULT_CHRONO_URL) ?: DEFAULT_CHRONO_URL
        val startUrl = if (lastUrl.contains("/login", ignoreCase = true) ||
            lastUrl.contains("/Login", ignoreCase = true)) DEFAULT_CHRONO_URL else lastUrl
        binding.webviewChrono.loadUrl(startUrl)
    }

    // ── Asset loading ────────────────────────────────────────────────────────

    private fun loadAssetScripts() {
        cachedXlsxFullJs = loadAsset("xlsx.full.min.js")
        cachedXlsxPopulateJs = loadAsset("xlsx-populate.min.js")
        cachedContentJs = loadAsset("chrono_content.js")
        cachedInterceptJs = loadAsset("chrono_intercept.js")
        cachedMobileResponsiveCss = loadAsset("chrono_mobile.css")
        cachedSalaryTemplateBase64 = try {
            assets.open("calcul-salaire-chrono-template.xlsx").use {
                Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Salary template asset not found: ${e.message}")
            null
        }
    }

    private fun loadAsset(name: String): String? = try {
        assets.open(name).bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        Log.e(TAG, "Failed loading asset $name: ${e.message}")
        null
    }

    // ── Toolbar ──────────────────────────────────────────────────────────────

    private fun setupToolbar() {
        binding.toolbarChrono.setNavigationOnClickListener {
            openPortalSelector()
        }
        binding.toolbarChrono.inflateMenu(R.menu.menu_chrono_top_app_bar)
        binding.toolbarChrono.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_search_chrono -> { toggleInPageSearch(); true }
                R.id.action_scan_chrono   -> { launchBarcodeScanner(); true }
                R.id.action_refresh_chrono -> {
                    binding.webviewChrono.reload()
                    Toast.makeText(this, "Actualisation…", Toast.LENGTH_SHORT).show()
                    true
                }
                else -> false
            }
        }
    }

    // ── Listeners ────────────────────────────────────────────────────────────

    private fun setupListeners() {
        binding.fabScanBarcode.setOnClickListener { launchBarcodeScanner() }

        binding.btnRetry.setOnClickListener {
            binding.layoutError.visibility = View.GONE
            binding.webviewChrono.visibility = View.VISIBLE
            binding.webviewChrono.reload()
        }

        // In-page search
        binding.editSearchQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString() ?: ""
                if (query.isNotBlank()) {
                    binding.webviewChrono.findAllAsync(query)
                } else {
                    binding.webviewChrono.clearMatches()
                    binding.textSearchCount.text = ""
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.editSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                binding.webviewChrono.findNext(true); true
            } else false
        }

        binding.btnSearchNext.setOnClickListener { binding.webviewChrono.findNext(true) }
        binding.btnSearchPrev.setOnClickListener { binding.webviewChrono.findNext(false) }
        binding.btnCloseSearch.setOnClickListener { hideInPageSearch() }

        binding.webviewChrono.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
            binding.textSearchCount.text = if (numberOfMatches > 0)
                "${activeMatchOrdinal + 1}/$numberOfMatches" else "0/0"
        }
    }

    // ── WebView setup ────────────────────────────────────────────────────────

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val wv = binding.webviewChrono
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            setSupportMultipleWindows(true)
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = userAgentString.replace("wv", "") // remove WebView marker
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
            flush()
        }

        wv.addJavascriptInterface(ChronoJsBridge(), "AndroidApp")

        wv.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val mainView = view ?: binding.webviewChrono
                val tempWebView = WebView(mainView.context)
                tempWebView.settings.javaScriptEnabled = true
                tempWebView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val url = request?.url?.toString() ?: return false
                        if (url.startsWith("blob:") || url.startsWith("data:")) {
                            handleDownload(url, mainView.settings.userAgentString, "", "")
                        } else if (url.startsWith("https://cross.chronodiali.ma") ||
                            url.startsWith("https://projectxeuapi.shipsy.io") ||
                            url.startsWith("/")
                        ) {
                            mainView.loadUrl(url)
                        } else if (isLikelyDownloadUrl(url)) {
                            handleDownload(url, mainView.settings.userAgentString, "", "")
                        } else {
                            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
                        }
                        v?.post { try { v.destroy() } catch (_: Exception) {} }
                        return true
                    }
                }
                tempWebView.setDownloadListener { dlUrl, ua, cd, mime, _ ->
                    handleDownload(dlUrl, ua, cd, mime)
                    tempWebView.post { try { tempWebView.destroy() } catch (_: Exception) {} }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport
                transport?.webView = tempWebView
                resultMsg?.sendToTarget()
                return true
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                if (!title.isNullOrBlank() &&
                    !title.contains("http", ignoreCase = true) &&
                    !title.contains("cross.chronodiali", ignoreCase = true) &&
                    !title.contains("about:blank", ignoreCase = true)
                ) {
                    val cleanTitle = when {
                        title.contains("Consignment", ignoreCase = true) -> "Consignments"
                        title.contains("Reconciliation", ignoreCase = true) -> "Rider Recon"
                        title.contains("Trip Manager", ignoreCase = true) -> "Trip Manager"
                        title.contains("Inscan", ignoreCase = true) -> "Inscan / Outscan"
                        else -> title
                    }
                    binding.toolbarChrono.title = cleanTitle
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                val isCameraRequested = request.resources.any { it == PermissionRequest.RESOURCE_VIDEO_CAPTURE }
                if (isCameraRequested) {
                    if (ContextCompat.checkSelfPermission(this@ChronoWebActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(request.resources)
                    } else {
                        pendingPermissionRequest = request
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                } else {
                    request.grant(request.resources)
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback

                val intent = try {
                    params?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                } catch (e: Exception) {
                    Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                }

                val chooserIntent = Intent.createChooser(intent, "Sélectionner un fichier Excel")
                return try {
                    fileChooserLauncher.launch(chooserIntent)
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to launch file chooser: ${e.message}")
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                    false
                }
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                pageCssInjected = false
                pageInterceptInjected = false
                pageContentInjected = false
                binding.progressLoading.visibility = View.VISIBLE
                binding.layoutError.visibility = View.GONE
                binding.webviewChrono.visibility = View.VISIBLE
                saveLastUrl(url)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                super.onPageCommitVisible(view, url)
                // Inject mobile CSS, token interceptor & ops scripts ONCE on commit before trackers stall onPageFinished
                injectMobileResponsiveCSS(view, promoteOrderOnly = false)
                injectScripts(view, url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                binding.progressLoading.visibility = View.GONE
                CookieManager.getInstance().flush()
                injectMobileResponsiveCSS(view, promoteOrderOnly = pageCssInjected)
                injectScripts(view, url)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!isReload && view != null && url?.contains("/ops", ignoreCase = true) == true) {
                    if (!pageCssInjected) injectMobileResponsiveCSS(view, promoteOrderOnly = false)
                    if (!pageContentInjected) {
                        injectScripts(view, url)
                    } else {
                        view.evaluateJavascript("window.dispatchEvent(new Event('chronoroutechange'));", null)
                    }
                }
            }

            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: WebResourceError
            ) {
                val desc = error.description?.toString() ?: ""
                val isAborted = desc.contains("ERR_ABORTED", ignoreCase = true) ||
                    error.errorCode == WebViewClient.ERROR_UNSUPPORTED_SCHEME
                if (request.isForMainFrame && !isAborted) {
                    binding.progressLoading.visibility = View.GONE
                    binding.webviewChrono.visibility = View.GONE
                    binding.layoutError.visibility = View.VISIBLE
                    Log.e(TAG, "WebView error (${error.errorCode}): $desc on ${request.url}")
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (url.startsWith("blob:") || url.startsWith("data:")) {
                    handleDownload(url, view.settings.userAgentString, "", "")
                    return true
                }
                return if (url.startsWith("https://cross.chronodiali.ma") ||
                    url.startsWith("https://projectxeuapi.shipsy.io")) {
                    false // let WebView handle Chrono URLs
                } else if (isLikelyDownloadUrl(url)) {
                    handleDownload(url, view.settings.userAgentString, "", "")
                    true
                } else {
                    // Open external URLs in system browser
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
                    true
                }
            }
        }

        // Handle all downloads (blob:, data:, and authenticated HTTP/HTTPS reports)
        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleDownload(url, userAgent, contentDisposition, mimeType)
        }
    }

    private fun isLikelyDownloadUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".xlsx") ||
            lower.contains(".xls") ||
            lower.contains(".csv") ||
            lower.contains(".pdf") ||
            lower.contains(".zip") ||
            lower.contains("response-content-disposition") ||
            lower.contains("amazonaws.com/") ||
            lower.contains("/download")
    }

    private fun resolveDownloadFileName(url: String, contentDisposition: String?, mimeType: String?): String {
        if (!contentDisposition.isNullOrBlank()) {
            val rfcMatch = Regex("filename\\*=(?:UTF-8''|utf-8'')([^;\\s]+)").find(contentDisposition)
            if (rfcMatch != null) {
                try {
                    val decoded = URLDecoder.decode(rfcMatch.groupValues[1], "UTF-8").trim('"', '\'')
                    if (decoded.isNotBlank()) return sanitizeFileName(decoded)
                } catch (_: Exception) {}
            }
            val stdMatch = Regex("filename=\"?([^\";\\r\\n]+)\"?").find(contentDisposition)
            if (stdMatch != null) {
                val raw = stdMatch.groupValues[1].trim('"', '\'')
                if (raw.isNotBlank()) return sanitizeFileName(raw)
            }
        }
        val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
        return sanitizeFileName(if (guessed.isNullOrBlank() || guessed == "downloadfile.bin") {
            "Chrono_Export_${System.currentTimeMillis()}.xlsx"
        } else {
            guessed
        })
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty {
            "Chrono_Export_${System.currentTimeMillis()}.xlsx"
        }

    private fun handleDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        val resolvedName = resolveDownloadFileName(url, contentDisposition, mimeType)
        val safeMime = mimeType?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: guessMimeFromName(resolvedName)

        when {
            url.startsWith("blob:") -> {
                val escUrl = url.replace("\\", "\\\\").replace("'", "\\'")
                val escName = resolvedName.replace("\\", "\\\\").replace("'", "\\'")
                val escMime = safeMime.replace("\\", "\\\\").replace("'", "\\'")
                val js = """
                    (function() {
                        fetch('$escUrl')
                            .then(function(resp) {
                                return resp.blob().then(function(b) { return { blob: b, type: b.type || resp.headers.get('content-type') || '$escMime' }; });
                            })
                            .then(function(item) {
                                var reader = new FileReader();
                                reader.onloadend = function() {
                                    if (window.AndroidApp && window.AndroidApp.saveBase64File) {
                                        window.AndroidApp.saveBase64File('$escName', item.type, reader.result);
                                    }
                                };
                                reader.readAsDataURL(item.blob);
                            })
                            .catch(function(err) {
                                if (window.AndroidApp && window.AndroidApp.showToast) {
                                    window.AndroidApp.showToast('Échec téléchargement: ' + (err && err.message ? err.message : 'blob expiré'));
                                }
                            });
                    })();
                """.trimIndent()
                binding.webviewChrono.evaluateJavascript(js, null)
            }
            url.startsWith("data:") -> {
                downloadExecutor.execute {
                    try {
                        saveDataUriBytes(url, resolvedName, safeMime)
                    } catch (e: Exception) {
                        runOnUiThread {
                            Toast.makeText(this, "Échec téléchargement: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            else -> {
                Toast.makeText(this, "Téléchargement en cours : $resolvedName", Toast.LENGTH_SHORT).show()
                val cookieHeader = try { CookieManager.getInstance().getCookie(url) } catch (_: Exception) { null }
                val originUrl = binding.webviewChrono.url
                downloadExecutor.execute {
                    downloadHttpFile(url, resolvedName, safeMime, cookieHeader, userAgent, originUrl)
                }
            }
        }
    }

    private fun guessMimeFromName(name: String): String = when {
        name.endsWith(".xlsx", ignoreCase = true) -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        name.endsWith(".xls", ignoreCase = true) -> "application/vnd.ms-excel"
        name.endsWith(".csv", ignoreCase = true) -> "text/csv"
        name.endsWith(".pdf", ignoreCase = true) -> "application/pdf"
        name.endsWith(".zip", ignoreCase = true) -> "application/zip"
        else -> "application/octet-stream"
    }

    private fun downloadHttpFile(
        urlStr: String,
        initialName: String,
        initialMime: String,
        cookieHeader: String?,
        userAgent: String?,
        referer: String?
    ) {
        try {
            var currentUrl = urlStr
            var conn: HttpURLConnection? = null
            val initialHost = try { URL(urlStr).host } catch (_: Exception) { "" }

            for (redirect in 0..5) {
                val urlObj = URL(currentUrl)
                conn = (urlObj.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20000
                    readTimeout = 60000
                    requestMethod = "GET"
                    if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                    val sameDomain = urlObj.host.endsWith("chronodiali.ma") || urlObj.host.endsWith("shipsy.io") || urlObj.host == initialHost
                    if (sameDomain && !cookieHeader.isNullOrBlank()) {
                        setRequestProperty("Cookie", cookieHeader)
                    }
                    if (!referer.isNullOrBlank() && sameDomain) {
                        setRequestProperty("Referer", referer)
                    }
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) break
                    currentUrl = URL(urlObj, loc).toString()
                    continue
                }
                break
            }

            if (conn == null) throw IllegalStateException("Connexion impossible")
            val status = conn.responseCode
            if (status !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("HTTP $status")
            }

            val serverCd = conn.getHeaderField("Content-Disposition")
            val serverType = conn.contentType?.substringBefore(';')?.trim()
            val finalName = if (!serverCd.isNullOrBlank()) {
                resolveDownloadFileName(currentUrl, serverCd, serverType ?: initialMime)
            } else initialName
            val finalMime = serverType?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                ?: guessMimeFromName(finalName)

            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            saveBytesToDownloads(finalName, finalMime, bytes)
        } catch (e: Exception) {
            Log.e(TAG, "HTTP download failed: ${e.message}", e)
            runOnUiThread {
                Toast.makeText(this, "Échec du téléchargement : ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun saveDataUriBytes(dataUri: String, fileName: String, fallbackMime: String) {
        val commaIdx = dataUri.indexOf(',')
        if (commaIdx == -1) throw IllegalArgumentException("Données invalides")
        val header = dataUri.substring(5, commaIdx)
        val mime = header.substringBefore(';').ifBlank { fallbackMime }
        val payload = dataUri.substring(commaIdx + 1)
        val bytes = Base64.decode(payload, Base64.DEFAULT)
        saveBytesToDownloads(fileName, mime, bytes)
    }

    private fun saveBytesToDownloads(fileName: String, mimeType: String, bytes: ByteArray) {
        val safeName = sanitizeFileName(fileName)
        val effectiveMime = if (mimeType.isBlank()) guessMimeFromName(safeName) else mimeType
        var savedUri: Uri? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, effectiveMime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Impossible de créer le fichier dans Téléchargements")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: throw IllegalStateException("Flux d'écriture indisponible")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            savedUri = uri
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            var target = File(downloadsDir, safeName)
            if (target.exists()) {
                val base = safeName.substringBeforeLast('.', safeName)
                val ext = safeName.substringAfterLast('.', "")
                val stamped = if (ext.isNotEmpty() && ext != base) "${base}_${System.currentTimeMillis()}.$ext" else "${base}_${System.currentTimeMillis()}"
                target = File(downloadsDir, stamped)
            }
            FileOutputStream(target).use { it.write(bytes) }
            MediaScannerConnection.scanFile(this, arrayOf(target.absolutePath), arrayOf(effectiveMime), null)
            savedUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", target)
        }

        val finalUri = savedUri
        runOnUiThread {
            if (finalUri != null) {
                showDownloadCompletedNotification(safeName, effectiveMime, finalUri)
                Snackbar.make(binding.root, "Téléchargé : $safeName", Snackbar.LENGTH_LONG)
                    .setAction("Ouvrir") { openDownloadedFile(finalUri, effectiveMime) }
                    .show()
            } else {
                Toast.makeText(this, "Téléchargé : $safeName", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openDownloadedFile(uri: Uri, mimeType: String) {
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(viewIntent, "Ouvrir avec"))
        } catch (e: Exception) {
            Toast.makeText(this, "Aucune application trouvée pour ouvrir ce fichier", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showDownloadCompletedNotification(fileName: String, mimeType: String, uri: Uri) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "chrono_downloads"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "Téléchargements Chrono", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val openIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                this,
                fileName.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, channelId)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(fileName)
                .setContentText("Téléchargement terminé — Appuyer pour ouvrir")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(fileName.hashCode(), notif)
        } catch (_: Exception) {}
    }

    // ── CSS injection: make Chrono site mobile-responsive ────────────────────

    private fun injectMobileResponsiveCSS(view: WebView, promoteOrderOnly: Boolean = false) {
        if (cachedMobileResponsiveCss == null) return
        if (promoteOrderOnly) {
            // Lightweight order guard after React/JSS mounts — avoids re-parsing 80KB+ CSS
            val guardJs = """
                (function() {
                    try {
                        var head = document.head || document.documentElement;
                        if (!head) return;
                        var style = document.getElementById('chrono-mobile-responsive');
                        if (!style && window.AndroidApp && typeof window.AndroidApp.getMobileCss === 'function') {
                            var css = window.AndroidApp.getMobileCss();
                            if (css) {
                                style = document.createElement('style');
                                style.id = 'chrono-mobile-responsive';
                                style.type = 'text/css';
                                style.textContent = css;
                                head.appendChild(style);
                            }
                        } else if (style && style.parentNode === head && style !== head.lastElementChild) {
                            head.appendChild(style);
                        }
                    } catch (_) {}
                })();
            """.trimIndent()
            view.evaluateJavascript(guardJs, null)
            return
        }

        val js = """
            (function() {
                try {
                    var head = document.head || document.documentElement;
                    if (!head) return;
                    var meta = document.querySelector('meta[name="viewport"]');
                    if (!meta) {
                        meta = document.createElement('meta');
                        meta.name = 'viewport';
                        head.appendChild(meta);
                    }
                    meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no, viewport-fit=cover';

                    var style = document.getElementById('chrono-mobile-responsive');
                    if (style) {
                        if (style.parentNode === head && style !== head.lastElementChild) {
                            head.appendChild(style);
                        }
                        return;
                    }
                    var css = window.AndroidApp && typeof window.AndroidApp.getMobileCss === 'function'
                        ? window.AndroidApp.getMobileCss()
                        : null;
                    if (!css) return;
                    style = document.createElement('style');
                    style.id = 'chrono-mobile-responsive';
                    style.type = 'text/css';
                    style.textContent = css;
                    head.appendChild(style);
                } catch(e) {
                    console.error('[ChronoWeb] CSS injection error:', e);
                }
            })();
        """.trimIndent()
        pageCssInjected = true
        view.evaluateJavascript(js, null)
    }

    // ── JS injection: intercept + content scripts ────────────────────────────

    private fun injectScripts(view: WebView, url: String) {
        if (!pageInterceptInjected) {
            cachedInterceptJs?.let { js ->
                pageInterceptInjected = true
                view.evaluateJavascript("""(function(){$js})();""", null)
            }
        }
        // Inject content script ONCE per document on ops pages; heavy XLSX libs load lazily on demand
        if (!pageContentInjected && url.contains("/ops", ignoreCase = true)) {
            cachedContentJs?.let {
                pageContentInjected = true
                view.evaluateJavascript("""(function(){$it})();""", null)
            }
        }
    }

    private fun injectExcelLibrariesNow() {
        val wv = binding.webviewChrono
        cachedXlsxFullJs?.let { script ->
            wv.evaluateJavascript("if (typeof window.XLSX === 'undefined') { $script }", null)
        }
        cachedXlsxPopulateJs?.let { script ->
            wv.evaluateJavascript("if (typeof window.XlsxPopulate === 'undefined') { $script }", null)
        }
        wv.evaluateJavascript("window.dispatchEvent(new Event('chronoexcellibsready'));", null)
    }

    // ── Scanner integration ───────────────────────────────────────────────────

    private fun launchBarcodeScanner() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            val intent = Intent(this, ScannerActivity::class.java)
            scannerLauncher.launch(intent)
        } else {
            pendingLaunchScanner = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun injectScannedBarcode(code: String) {
        val escaped = code.replace("'", "\\'")
        val js = """
            (function() {
                function findInput(doc) {
                    if (!doc) return null;
                    var active = doc.activeElement;
                    if (active && (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA') && active.type !== 'hidden') {
                        return active;
                    }
                    var modal = doc.querySelector('.ant-modal-content');
                    if (modal) {
                        var modalInp = modal.querySelector('input[placeholder*="CN" i], input[placeholder*="consign" i], input[placeholder*="Scan" i], input[placeholder*="AWB" i], input[placeholder*="Bag" i], input[placeholder*="Run" i], input[placeholder*="Manifest" i], input[placeholder*="Waybill" i]');
                        if (!modalInp) {
                            var modalInputs = Array.prototype.slice.call(modal.querySelectorAll('input:not([type="hidden"]):not([type="checkbox"]):not([type="radio"]):not([type="file"])'));
                            var getLbl = function(inp) {
                                var b = inp.closest('[class*="addCNModal-"], .ant-form-item, div');
                                var l = b ? b.querySelector('label') : null;
                                return ((l ? l.textContent : '') + ' ' + (inp.placeholder || '')).toLowerCase();
                            };
                            modalInp = modalInputs.find(function(i){ return /(cn|consign|awb|scan|bag|run|manifest|waybill|code)/.test(getLbl(i)); }) ||
                                       modalInputs.find(function(i){ return !/(note|remark|comment)/.test(getLbl(i)); }) ||
                                       modalInputs[0];
                        }
                        if (modalInp) return modalInp;
                    }
                    return doc.querySelector('input[placeholder*="CN" i], input[placeholder*="consign" i], input[placeholder*="Scan" i], input[placeholder*="AWB" i], input[placeholder*="colis" i], input[type="search"]');
                }

                var targetDoc = document;
                var iframe = document.querySelector('#chrono-inscan-iframe');
                if (iframe && iframe.contentDocument) {
                    var iframeInp = findInput(iframe.contentDocument);
                    if (iframeInp) {
                        targetDoc = iframe.contentDocument;
                    }
                }

                var inp = findInput(targetDoc);
                if (inp) {
                    inp.focus();
                    var targetWin = targetDoc.defaultView || window;
                    var proto = (targetWin.HTMLInputElement && targetWin.HTMLInputElement.prototype) || window.HTMLInputElement.prototype;
                    var nativeSetter = Object.getOwnPropertyDescriptor(proto, 'value') ? Object.getOwnPropertyDescriptor(proto, 'value').set : null;
                    if (nativeSetter) {
                        nativeSetter.call(inp, '$escaped');
                    } else {
                        inp.value = '$escaped';
                    }
                    inp.dispatchEvent(new Event('input', { bubbles: true }));
                    inp.dispatchEvent(new Event('change', { bubbles: true }));

                    ['keydown', 'keypress', 'keyup'].forEach(function(evtType) {
                        inp.dispatchEvent(new KeyboardEvent(evtType, {
                            key: 'Enter',
                            code: 'Enter',
                            keyCode: 13,
                            which: 13,
                            bubbles: true,
                            cancelable: true
                        }));
                    });
                }

                if (window.AndroidApp && typeof window.AndroidApp.showToast === 'function') {
                    window.AndroidApp.showToast('Code scanné: $escaped');
                }
            })();
        """.trimIndent()
        binding.webviewChrono.evaluateJavascript(js, null)
    }

    // ── In-page search ───────────────────────────────────────────────────────

    private fun toggleInPageSearch() {
        if (binding.layoutSearchBar.visibility == View.VISIBLE) {
            hideInPageSearch()
        } else {
            binding.layoutSearchBar.visibility = View.VISIBLE
            binding.editSearchQuery.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(binding.editSearchQuery, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideInPageSearch() {
        binding.layoutSearchBar.visibility = View.GONE
        binding.editSearchQuery.text?.clear()
        binding.webviewChrono.clearMatches()
        binding.textSearchCount.text = ""
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.editSearchQuery.windowToken, 0)
    }

    // ── Portal navigation ─────────────────────────────────────────────────────

    private fun openPortalSelector() {
        val intent = PortalSelectorActivity.createIntent(this, forceSelector = true)
        intent.flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        startActivity(intent)
    }

    // ── Persistence ───────────────────────────────────────────────────────────

    private fun saveLastUrl(url: String) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_URL, url).apply()
    }

    // ── Lifecycle & Back navigation ──────────────────────────────────────────

    override fun onPause() {
        super.onPause()
        try { CookieManager.getInstance().flush() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        downloadExecutor.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            binding.layoutSearchBar.visibility == View.VISIBLE -> hideInPageSearch()
            binding.webviewChrono.canGoBack() -> binding.webviewChrono.goBack()
            else -> super.onBackPressed()
        }
    }

    // ── JS Bridge ─────────────────────────────────────────────────────────────

    inner class ChronoJsBridge {
        @JavascriptInterface
        fun launchScanner() = runOnUiThread { launchBarcodeScanner() }

        @JavascriptInterface
        fun showToast(message: String) = runOnUiThread {
            Toast.makeText(this@ChronoWebActivity, message, Toast.LENGTH_SHORT).show()
        }

        @JavascriptInterface
        fun log(message: String) = Log.d(TAG, "[ChronoWeb-JS]: $message")

        @JavascriptInterface
        fun updateTitle(title: String) = runOnUiThread {
            if (!title.isNullOrBlank() && !title.contains("http") && !title.contains("cross.") && !title.equals("Shipsy", ignoreCase = true)) {
                binding.toolbarChrono.title = title
            }
        }

        @JavascriptInterface
        fun getMobileCss(): String? = cachedMobileResponsiveCss

        @JavascriptInterface
        fun requestExcelLibs() = runOnUiThread {
            injectExcelLibrariesNow()
        }

        @JavascriptInterface
        fun getSalaryTemplateBase64(): String? = cachedSalaryTemplateBase64

        @JavascriptInterface
        fun saveBase64File(fileName: String, mimeType: String, base64OrDataUrl: String) {
            downloadExecutor.execute {
                try {
                    val raw = if (base64OrDataUrl.contains(",")) {
                        base64OrDataUrl.substringAfter(",")
                    } else base64OrDataUrl
                    val bytes = Base64.decode(raw, Base64.DEFAULT)
                    val safeName = sanitizeFileName(fileName)
                    val safeMime = mimeType.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                        ?: guessMimeFromName(safeName)
                    saveBytesToDownloads(safeName, safeMime, bytes)
                } catch (e: Exception) {
                    Log.e(TAG, "saveBase64File failed: ${e.message}", e)
                    runOnUiThread {
                        Toast.makeText(this@ChronoWebActivity, "Erreur export : ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    companion object {
        const val TAG = "ChronoWebActivity"
        const val PREFS_NAME = "chrono_web_prefs"
        const val KEY_LAST_URL = "key_last_chrono_url"
        const val DEFAULT_CHRONO_URL = "https://cross.chronodiali.ma/ops"
    }
}
