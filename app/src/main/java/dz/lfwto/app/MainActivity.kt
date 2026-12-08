package dz.lfwto.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.webkit.*
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.bottomnavigation.BottomNavigationView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var refresh: SwipeRefreshLayout
    private lateinit var nav: BottomNavigationView
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private val picker = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        fileCb?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        fileCb = null
    }

    private val base = "https://www.lfwto.dz"
    private val urls by lazy {
        mapOf(
            R.id.nav_home to "$base/fr/",
            R.id.nav_matches to "$base/fr/calendar"
        )
    }

    // Page locale (dossier assets) actuellement affichee, vide si on est sur le site
    private var assetName = ""

    // Notifications : demande de permission (Android 13+) et compteur de non lues
    private var askedFromJs = false
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { topic("tous", true) }
        else if (askedFromJs) openNotifSettings()
        askedFromJs = false
    }
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Notif.KEY_UNREAD) runOnUiThread { updateBadge() }
    }

    private val inAppHosts = listOf("lfwto.dz", "youtube.com", "youtu.be", "youtube-nocookie.com",
        "google.com", "gstatic.com", "googlevideo.com")


    private val offlineHtml = """
        <html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>
        <body style='font-family:sans-serif;text-align:center;padding:48px 24px;color:#334'>
        <h2>Pas de connexion</h2><p>Vérifie ton internet puis tire l'écran vers le bas pour réessayer.</p>
        </body></html>
    """.trimIndent()

    private fun fbOk(): Boolean = try {
        com.google.firebase.FirebaseApp.getApps(this).isNotEmpty()
    } catch (_: Throwable) { false }

    // Abonnement a un sujet de notifications (sans effet si Firebase n'est pas configure)
    private fun topic(t: String, on: Boolean) {
        if (!fbOk() || !Regex("[A-Za-z0-9_.~%-]{1,40}").matches(t)) return
        try {
            val m = com.google.firebase.messaging.FirebaseMessaging.getInstance()
            if (on) m.subscribeToTopic(t) else m.unsubscribeFromTopic(t)
        } catch (_: Throwable) {}
    }

    private fun openNotifSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (_: Exception) {}
    }

    private fun updateBadge() {
        val n = Notif.unread(this)
        if (n > 0) nav.getOrCreateBadge(R.id.nav_more).number = n else nav.removeBadge(R.id.nav_more)
    }

    // Clic sur une notification : ouvre la bonne rubrique (dans l'onglet Plus)
    private fun handleIntent(i: Intent?): Boolean {
        val t = i?.getStringExtra("target") ?: return false
        val file = when (t) { "actus" -> "actus.html"; else -> "cloche.html" }
        nav.menu.findItem(R.id.nav_more).isChecked = true
        loadAsset(file)
        i?.removeExtra("target")
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        getSharedPreferences(Notif.PREFS, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(prefListener)
        updateBadge()
    }

    override fun onPause() {
        super.onPause()
        getSharedPreferences(Notif.PREFS, Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(prefListener)
    }

    private fun openExternal(u: Uri) {
        try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
    }

    private fun online(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val n = cm.activeNetwork ?: return false
        val c = cm.getNetworkCapabilities(n) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // Hors-ligne : on affiche en priorite ce qui est deja en cache
    private fun applyCache() {
        web.settings.cacheMode = if (online()) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_CACHE_ELSE_NETWORK
    }

    // Decide ou ouvrir un lien (nouvelle fenetre ou clic) : dans l'app ou dans le navigateur / appli Facebook
    private fun route(u: Uri) {
        val sc = u.scheme ?: ""
        val h = u.host ?: ""
        if (sc != "http" && sc != "https") { if (sc == "mailto" || sc == "tel") openExternal(u); return }
        if (inAppHosts.any { h == it || h.endsWith(".$it") }) { web.loadUrl(u.toString()); return }
        openExternal(u)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        web = findViewById(R.id.web)
        refresh = findViewById(R.id.refresh)
        nav = findViewById(R.id.nav)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(w: WebView?, cb: ValueCallback<Array<Uri>>?, p: WebChromeClient.FileChooserParams?): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = cb
                picker.launch("image/*")
                return true
            }
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                if (!isUserGesture || resultMsg == null) return false
                val tmp = WebView(this@MainActivity)
                tmp.webViewClient = object : WebViewClient() {
                    private var done = false
                    private fun go(u: Uri?) {
                        if (done || u == null) return
                        done = true
                        route(u)
                        web.post { tmp.destroy() }
                    }
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean { go(r.url); return true }
                    override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                        if (url != null && url != "about:blank") { v?.stopLoading(); go(Uri.parse(url)) }
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = tmp
                resultMsg.sendToTarget()
                return true
            }
            override fun onShowCustomView(view: View?, cb: WebChromeClient.CustomViewCallback?) {
                if (customView != null) { cb?.onCustomViewHidden(); return }
                customView = view; customCb = cb
                (window.decorView as FrameLayout).addView(
                    view, FrameLayout.LayoutParams(-1, -1)
                )
            }
            override fun onHideCustomView() {
                customView?.let { (window.decorView as FrameLayout).removeView(it) }
                customView = null
                customCb?.onCustomViewHidden()
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                if (!r.isForMainFrame) return false
                val u = r.url
                val sc = u.scheme ?: ""
                if (sc == "mailto" || sc == "tel") { openExternal(u); return true }
                if (sc != "http" && sc != "https") return true
                val h = u.host ?: ""
                if (h == "facebook.com" || h.endsWith(".facebook.com") || h == "fb.com" ||
                    h.endsWith(".fb.com") || h == "fb.watch") {
                    if (r.hasGesture()) openExternal(u)
                    return true
                }
                if (inAppHosts.any { h == it || h.endsWith(".$it") }) return false
                openExternal(u)
                return true
            }
            override fun onPageFinished(v: WebView?, url: String?) {
                refresh.isRefreshing = false
            }
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                if (r.isForMainFrame) {
                    refresh.isRefreshing = false
                    refresh.isEnabled = true
                    v.loadDataWithBaseURL(null, offlineHtml, "text/html", "utf-8", null)
                }
            }
        }

        web.addJavascriptInterface(Bridge(), "Native")

        nav.setOnItemSelectedListener { open(it.itemId); true }
        refresh.setOnRefreshListener { if (assetName.isNotEmpty()) loadAsset(assetName) else open(nav.selectedItemId) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val id = nav.selectedItemId
                val onAsset = assetName.isNotEmpty() && web.url?.startsWith(base) == true
                when {
                    customView != null -> web.webChromeClient?.onHideCustomView()
                    id == R.id.nav_more && onAsset ->
                        web.evaluateJavascript("(window.__back?window.__back():false)") { r ->
                            if (r != "true") {
                                if (id == R.id.nav_more && assetName != "plus.html") loadAsset("plus.html") else finish()
                            }
                        }
                    (id == R.id.nav_live || id == R.id.nav_more) && assetName.isNotEmpty() && web.url?.startsWith(base) == false -> loadAsset(assetName)
                    web.canGoBack() -> web.goBack()
                    else -> finish()
                }
            }
        })

        Notif.ensureChannel(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            topic("tous", true)
        }
        if (savedInstanceState == null && !handleIntent(intent)) open(R.id.nav_home)
    }

    private fun loadAsset(name: String) {
        applyCache()
        assetName = name
        // Sur la page Facebook, le tirer-pour-actualiser bloquait le defilement vers le haut
        refresh.isEnabled = name != "facebook.html"
        val cfg = try { assets.open("config.json").bufferedReader().use { it.readText() } } catch (_: Exception) { "{}" }
        val html = assets.open(name).bufferedReader().use { it.readText() }.replace("__CONFIG__", cfg)
        web.loadDataWithBaseURL("$base/", html, "text/html", "utf-8", null)
        refresh.isRefreshing = false
    }

    private fun open(id: Int) {
        val file = when (id) {
            R.id.nav_live -> "matchday.html"
            R.id.nav_week -> "matches_week.html"
            R.id.nav_more -> "plus.html"
            else -> null
        }
        if (file != null) {
            loadAsset(file)
        } else {
            applyCache()
            assetName = ""
            refresh.isEnabled = true
            web.loadUrl(urls[id] ?: "$base/fr/")
        }
    }

    private fun currentWeekStart(): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Africa/Algiers"), Locale.FRANCE)
        cal.firstDayOfWeek = Calendar.MONDAY
        cal.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    private fun deliverWeekMatches(json: String?, error: String? = null) {
        val safeJson = JSONObject.quote(json ?: "")
        val safeError = JSONObject.quote(error ?: "")
        web.post {
            web.evaluateJavascript("window.onWeekMatches && window.onWeekMatches($safeJson,$safeError)", null)
            refresh.isRefreshing = false
        }
    }

    private fun fetchWeekMatches(force: Boolean) {
        val prefs = getSharedPreferences("lfwto_week_matches", Context.MODE_PRIVATE)
        val cached = prefs.getString("json", null)
        val currentWeek = currentWeekStart()
        val usableCache = try {
            if (cached != null && JSONObject(cached).optString("weekStart") == currentWeek) cached else null
        } catch (_: Exception) { null }
        val lastFetch = prefs.getLong("last_fetch", 0L)
        val now = System.currentTimeMillis()
        if (!force && usableCache != null) deliverWeekMatches(usableCache)
        if (!force && usableCache != null && now - lastFetch < 30L * 60L * 1000L) return

        val config = try {
            assets.open("config.json").bufferedReader().use { JSONObject(it.readText()) }
        } catch (_: Exception) { JSONObject() }
        val endpoint = config.optString("weekMatchesUrl", "").trim()
        if (endpoint.isEmpty() || endpoint.contains("__GITHUB_")) {
            if (usableCache == null) deliverWeekMatches(null, "La source des rencontres n'est pas encore configurée.")
            return
        }

        Thread {
            try {
                val separator = if (endpoint.contains("?")) "&" else "?"
                val url = URL(endpoint + separator + "v=" + System.currentTimeMillis())
                val connection = url.openConnection() as HttpURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 20000
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", "LFWTO-Android/1.2")
                connection.setRequestProperty("Cache-Control", "no-cache")
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                connection.disconnect()
                val parsed = JSONObject(body)
                if (!parsed.has("matches") || parsed.optJSONArray("matches") == null) {
                    throw IllegalStateException("Format des rencontres invalide")
                }
                prefs.edit().putString("json", body).putLong("last_fetch", System.currentTimeMillis()).apply()
                deliverWeekMatches(body)
            } catch (e: Exception) {
                deliverWeekMatches(usableCache, if (usableCache == null) "Impossible de récupérer les rencontres de cette semaine. Réessaie plus tard." else "Connexion indisponible : dernières données conservées.")
            }
        }.start()
    }

    inner class Bridge {
        @JavascriptInterface
        fun getWeekMatches() { fetchWeekMatches(false) }

        @JavascriptInterface
        fun refreshWeekMatches() {
            runOnUiThread { refresh.isRefreshing = true }
            fetchWeekMatches(true)
        }
        @JavascriptInterface
        fun subscribe(t: String) { runOnUiThread { topic(t, true) } }

        @JavascriptInterface
        fun unsubscribe(t: String) { runOnUiThread { topic(t, false) } }

        @JavascriptInterface
        fun unread(): Int = Notif.unread(this@MainActivity)

        @JavascriptInterface
        fun clearUnread() { Notif.clearUnread(this@MainActivity) }

        @JavascriptInterface
        fun notifAllowed(): Boolean = NotificationManagerCompat.from(this@MainActivity).areNotificationsEnabled()

        @JavascriptInterface
        fun askNotif() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= 33) { askedFromJs = true; notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }
                else openNotifSettings()
            }
        }

        // Ouverture des PDF encore utilises dans les actualites et les notifications.
        @JavascriptInterface
        fun openPdf(url: String, name: String) {
            val u = Uri.parse(url)
            val h = u.host ?: ""
            val allowed = u.scheme == "https" && (h == "drive.google.com" || h == "docs.google.com" ||
                h.endsWith(".googleusercontent.com") || h == "lfwto.dz" || h.endsWith(".lfwto.dz"))
            if (!allowed) { if (u.scheme == "https") runOnUiThread { openExternal(u) }; return }
            Thread {
                try {
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = true
                    val dir = File(cacheDir, "pdf"); dir.mkdirs()
                    val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60).ifEmpty { "document" }
                    val f = File(dir, if (safe.endsWith(".pdf", true)) safe else "$safe.pdf")
                    c.inputStream.use { ins -> f.outputStream().use { ins.copyTo(it) } }
                    val head = f.inputStream().use { st -> val b = ByteArray(5); val n = st.read(b); String(b, 0, maxOf(n, 0)) }
                    if (!head.startsWith("%PDF")) throw Exception("pas un PDF")
                    val fu = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                    runOnUiThread {
                        val i = Intent(Intent.ACTION_VIEW).setDataAndType(fu, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        try { startActivity(i) } catch (_: Exception) { openExternal(u) }
                    }
                } catch (_: Exception) { runOnUiThread { openExternal(u) } }
            }.start()
        }

        @JavascriptInterface
        fun pull(on: Boolean) { runOnUiThread { refresh.isEnabled = on } }

        @JavascriptInterface
        fun go(page: String) {
            val f = when (page) {
                "plus" -> "plus.html"
                "facebook" -> "facebook.html"
                "actus" -> "actus.html"
                "cloche" -> "cloche.html"
                else -> return
            }
            runOnUiThread { loadAsset(f) }
        }

        @JavascriptInterface
        fun external(url: String) {
            val u = Uri.parse(url)
            val sc = u.scheme ?: ""
            if (sc == "https" || sc == "http" || sc == "tel" || sc == "mailto" || sc == "geo") {
                runOnUiThread { openExternal(u) }
            }
        }

        @JavascriptInterface
        fun share(text: String) {
            runOnUiThread {
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(i, "Partager"))
            }
        }

        @JavascriptInterface
        fun get(id: String, url: String) {
            Thread {
                var out = ""
                var ok = false
                try {
                    val u = Uri.parse(url)
                    val h = u.host ?: ""
                    val isDoc = h == "docs.google.com" && ((u.path ?: "").startsWith("/document/d/") || (u.path ?: "").startsWith("/spreadsheets/d/"))
                    if (u.scheme == "https" && (h == "www.youtube.com" || h == "www.googleapis.com" || isDoc)) {
                        val c = URL(url).openConnection() as HttpURLConnection
                        c.connectTimeout = 10000
                        c.readTimeout = 15000
                        if (isDoc) {
                            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
                            c.setRequestProperty("Accept-Language", "fr,ar;q=0.8,en;q=0.6")
                        }
                        out = c.inputStream.bufferedReader().use { it.readText() }
                        ok = true
                    }
                } catch (_: Exception) {}
                val safeId = id.filter { it.isLetterOrDigit() }
                val js = "window.__nat('" + safeId + "'," + ok + "," + JSONObject.quote(out) + ")"
                web.post { web.evaluateJavascript(js, null) }
            }.start()
        }
    }
}
