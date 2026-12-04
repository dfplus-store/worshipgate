package com.worshipgate.remote

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Worship Gate Remote - finds Worship Gate on the same Wi-Fi and opens its phone control panel.
 * Discovery 1: UDP broadcast "WGATE?" to port 41234 (the PC answers while "Allow phones" is on).
 * Discovery 2: quick sweep of the local /24 network on ports 3000-3002 (GET /api/ping).
 */
class MainActivity : Activity() {

    data class Server(val url: String, val name: String, val remoteOn: Boolean)

    private val ui = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, Server>()
    private lateinit var picker: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var scanBtn: Button
    private lateinit var root: FrameLayout
    private var web: WebView? = null
    @Volatile private var scanning = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val fileReq = 4242

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0A1428")) }
        setContentView(root)
        buildPicker()
        val last = getSharedPreferences("df", MODE_PRIVATE).getString("last", null)
        if (last != null) {
            status.text = "Connecting to your last computer…"
            Thread {
                val s = ping(last.removeSuffix("/").substringAfter("//").substringBefore(":"), last.removeSuffix("/").substringAfterLast(":").toIntOrNull() ?: 3000, 900)
                ui.post { if (s != null && s.remoteOn) open(s.url) else scan() }
            }.start()
        } else scan()
    }

    // ---------- picker screen ----------
    private fun buildPicker() {
        picker = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(40), dp(20), dp(20)) }
        picker.addView(TextView(this).apply { text = "Worship Gate Remote"; textSize = 28f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.DEFAULT_BOLD })
        picker.addView(TextView(this).apply { text = "Control your slides from this phone"; textSize = 14f; setTextColor(Color.parseColor("#8FB4FF")); setPadding(0, 0, 0, dp(16)) })
        status = TextView(this).apply { textSize = 15f; setTextColor(Color.parseColor("#EAF1FF")); setPadding(0, dp(8), 0, dp(8)) }
        picker.addView(status)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        picker.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        scanBtn = styledButton("Search again") { scan() }
        picker.addView(scanBtn)
        val manual = EditText(this).apply {
            hint = "Or type the address, e.g. 192.168.1.23:3000"; setHintTextColor(Color.parseColor("#6B84B5")); setTextColor(Color.WHITE)
            inputType = InputType.TYPE_TEXT_VARIATION_URI; setSingleLine(); textSize = 15f
        }
        picker.addView(manual)
        picker.addView(styledButton("Connect") {
            val t = manual.text.toString().trim().removePrefix("http://").removeSuffix("/")
            if (t.isNotEmpty()) open("http://" + (if (t.contains(":")) t else "$t:3000") + "/")
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(picker, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun styledButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#1E6AE0")); isAllCaps = false; textSize = 16f
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply { topMargin = dp(8) }
    }

    private fun render() {
        list.removeAllViews()
        for (s in found.values) {
            list.addView(styledButton((if (s.name.isNotEmpty()) s.name else "Worship Gate") + "\n" + s.url.removePrefix("http://").removeSuffix("/") + if (s.remoteOn) "" else "  (phones are switched OFF)") {
                if (s.remoteOn) open(s.url) else Toast.makeText(this, "On the computer, tick \"Allow phones\" in Worship Gate.", Toast.LENGTH_LONG).show()
            }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(70)).apply { topMargin = dp(8) } })
        }
    }

    private fun add(s: Server) { ui.post { found[s.url] = s; render() } }

    // ---------- discovery ----------
    private fun scan() {
        if (scanning) return
        scanning = true; found.clear(); render()
        status.text = "Searching your Wi-Fi for Worship Gate…"; scanBtn.isEnabled = false
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = try { wifi?.createMulticastLock("worshipgate")?.apply { setReferenceCounted(false); acquire() } } catch (e: Exception) { null }
        val pool = Executors.newFixedThreadPool(48)
        pool.execute { try { udpDiscover() } catch (e: Exception) {} }
        for (prefix in localPrefixes()) for (i in 1..254) for (port in 3000..3002) {
            pool.execute { ping(prefix + i, port, 350)?.let { add(it) } }
        }
        pool.shutdown()
        Thread {
            try { pool.awaitTermination(25, TimeUnit.SECONDS) } catch (e: Exception) {}
            try { lock?.release() } catch (e: Exception) {}
            scanning = false
            ui.post {
                scanBtn.isEnabled = true
                status.text = when {
                    found.size == 1 && found.values.first().remoteOn -> "Found your computer."
                    found.isNotEmpty() -> "Choose your computer:"
                    else -> "Nothing found. Check that the phone and the PC are on the same Wi-Fi, that Worship Gate is running and \"Allow phones\" is ticked. You can also type the address below."
                }
                if (found.size == 1 && found.values.first().remoteOn) open(found.values.first().url)
            }
        }.start()
    }

    private fun udpDiscover() {
        val sock = DatagramSocket().apply { broadcast = true; soTimeout = 600 }
        val msg = "WGATE?".toByteArray()
        val targets = ArrayList<InetAddress>()
        try { for (ni in NetworkInterface.getNetworkInterfaces()) if (ni.isUp && !ni.isLoopback) for (ia in ni.interfaceAddresses) ia.broadcast?.let { targets.add(it) } } catch (e: Exception) {}
        targets.add(InetAddress.getByName("255.255.255.255"))
        repeat(3) {
            for (t in targets) try { sock.send(DatagramPacket(msg, msg.size, t, 41234)) } catch (e: Exception) {}
            val end = System.currentTimeMillis() + 900
            while (System.currentTimeMillis() < end) {
                try {
                    val p = DatagramPacket(ByteArray(512), 512); sock.receive(p)
                    val j = JSONObject(String(p.data, 0, p.length))
                    if (j.optString("app") == "WorshipGate") add(Server("http://${p.address.hostAddress}:${j.getInt("port")}/", j.optString("name"), true))
                } catch (e: SocketTimeoutException) { break } catch (e: Exception) {}
            }
        }
        sock.close()
    }

    private fun localPrefixes(): List<String> {
        val out = LinkedHashSet<String>()
        try { for (ni in NetworkInterface.getNetworkInterfaces()) if (ni.isUp && !ni.isLoopback) for (ia in ni.interfaceAddresses) {
            val a = ia.address; if (a is Inet4Address) out.add(a.hostAddress!!.substringBeforeLast(".") + ".")
        } } catch (e: Exception) {}
        return out.toList()
    }

    private fun ping(host: String, port: Int, timeout: Int): Server? = try {
        val c = URL("http://$host:$port/api/ping").openConnection() as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout + 300
        val j = JSONObject(c.inputStream.bufferedReader().readText()); c.disconnect()
        if (j.optString("app") == "WorshipGate") Server("http://$host:$port/", j.optString("name"), j.optBoolean("remote")) else null
    } catch (e: Exception) { null }

    // ---------- control panel (WebView) ----------
    private fun open(url: String) {
        getSharedPreferences("df", MODE_PRIVATE).edit().putString("last", url).apply()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val w = WebView(this).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            setBackgroundColor(Color.parseColor("#0A1428"))
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    val u = r.url; val cur = Uri.parse(v.url ?: "")
                    if (u.scheme == "http" && u.host == cur.host && u.port == cur.port) return false
                    try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) {} // website, phone number, email
                    return true
                }
                override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                    if (r.isForMainFrame) v.loadData("<body style='background:#0a1428;color:#eaf1ff;font:18px sans-serif;padding:30px'><h3>Can't reach the computer</h3><p>Check that Worship Gate is running and you are on the same Wi-Fi.</p><p>Press Back to search again.</p>", "text/html", "utf-8")
                }
            }
            // lets the page pick files on this phone (backgrounds, Bible .json, hymn .txt, backups). They are sent to the computer and saved there.
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView?, cb: ValueCallback<Array<Uri>>?, params: FileChooserParams?): Boolean {
                    fileCallback?.onReceiveValue(null); fileCallback = cb
                    return try { startActivityForResult(params!!.createIntent(), fileReq); true }
                    catch (e: Exception) { fileCallback = null; false }
                }
            }
            // lets the page download backup files to this phone
            setDownloadListener { dlUrl, ua, cd, mime, _ ->
                try {
                    val req = DownloadManager.Request(Uri.parse(dlUrl))
                    CookieManager.getInstance().getCookie(dlUrl)?.let { req.addRequestHeader("Cookie", it) }
                    req.addRequestHeader("User-Agent", ua)
                    req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, URLUtil.guessFileName(dlUrl, cd, mime))
                    (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                    Toast.makeText(this@MainActivity, "Downloading to your Downloads folder…", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) { Toast.makeText(this@MainActivity, "Could not download the file", Toast.LENGTH_LONG).show() }
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        web = w; root.addView(w, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)); picker.visibility = View.GONE
        w.loadUrl(url)
    }

    private fun closeWeb() {
        web?.let { root.removeView(it); it.destroy() }; web = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        picker.visibility = View.VISIBLE; if (found.isEmpty() && !scanning) scan()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == fileReq) { fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data)); fileCallback = null }
        else super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onBackPressed() { if (web != null) closeWeb() else super.onBackPressed() }
    override fun onPause() { super.onPause(); CookieManager.getInstance().flush() }
}
