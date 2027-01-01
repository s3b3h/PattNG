package com.v2ray.ang.ui.mobile.speedtest

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import libv2ray.CoreCallbackHandler
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class SpeedTestActivity : Activity() {
    private class Row(val n: Int, val name: String, var ping: Long = -1, var jitter: Long = -1,
                      var down: Double = -1.0, var up: Double = -1.0, var used: Long = 0, var note: String = "")

    @Volatile private var stopped = true
    @Volatile private var call: Call? = null
    private val rows = mutableListOf<Row>()
    private lateinit var out: TextView
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setPadding(32, 32, 32, 32) }
        fun <T : View> add(v: T): T { root.addView(v); return v }
        add(TextView(this)).text = "أرقام السيرفرات (مثال: 15 أو 1-10 أو 2,5,9). اتركها فارغة للكل"
        val range = add(EditText(this)).apply { setText("1-10") }
        fun spinner(vararg items: String) = add(Spinner(this)).apply {
            adapter = ArrayAdapter(this@SpeedTestActivity, android.R.layout.simple_spinner_dropdown_item, items.toList())
        }
        val mode = spinner("تحميل ورفع", "تحميل فقط", "رفع فقط")
        val level = spinner("اقتصادي: 5 و 2 ميجا", "متوسط: 10 و 5 ميجا", "دقيق: 25 و 10 ميجا")
        level.setSelection(1)
        fun button(label: String, action: () -> Unit) = add(Button(this)).apply { text = label; setOnClickListener { action() } }
        button("ابدأ") {
            if (!stopped) return@button
            val guids = list()
            val picked = parse(range.text.toString(), guids.size)
            val caps = listOf(5 to 2, 10 to 5, 25 to 10)[level.selectedItemPosition]
            val down = mode.selectedItemPosition != 2
            val up = mode.selectedItemPosition != 1
            val max = picked.size * ((if (down) caps.first else 0) + (if (up) caps.second else 0))
            if (picked.isEmpty()) status.text = "لا توجد سيرفرات بهذه الأرقام"
            else AlertDialog.Builder(this).setMessage("عدد السيرفرات: ${picked.size}\nأقصى استهلاك تقريبًا: $max ميجابايت")
                .setPositiveButton("متابعة") { _, _ ->
                    run(picked.map { it to guids[it - 1] }, down, up, caps.first * MB, caps.second * MB)
                }.setNegativeButton("إلغاء", null).show()
        }
        button("إيقاف") { stop() }
        button("ترتيب: التحميل") { show(rows.sortedByDescending { it.down }) }
        button("ترتيب: الرفع") { show(rows.sortedByDescending { it.up }) }
        button("ترتيب: Ping") { show(rows.sortedBy { if (it.ping < 0) Long.MAX_VALUE else it.ping }) }
        button("نسخ النتائج") {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("speed", out.text))
        }
        status = add(TextView(this))
        out = add(TextView(this)).apply { textDirection = View.TEXT_DIRECTION_LTR; setTextIsSelectable(true) }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun list(): List<String> {
        val sub = MmkvManager.decodeSettingsString(AppConfig.CACHE_SUBSCRIPTION_ID).orEmpty()
        return if (sub.isEmpty()) MmkvManager.decodeAllServerList() else MmkvManager.decodeServerList(sub)
    }

    private fun parse(text: String, size: Int): List<Int> {
        if (text.isBlank()) return (1..size).toList()
        return text.split(',', '،').flatMap { part ->
            val ends = part.split('-').mapNotNull { it.trim().toIntOrNull() }
            if (ends.isEmpty()) emptyList() else (maxOf(ends.first(), 1)..minOf(ends.last(), size)).toList()
        }.distinct().sorted()
    }

    private fun run(items: List<Pair<Int, String>>, down: Boolean, up: Boolean, downCap: Long, upCap: Long) {
        stopped = false
        rows.clear()
        show(rows)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread {
            for ((index, item) in items.withIndex()) {
                if (stopped) break
                val profile = MmkvManager.decodeServerConfig(item.second) ?: continue
                val row = Row(item.first, profile.remarks)
                runOnUiThread { status.text = "يختبر ${index + 1} من ${items.size}: ${row.name}" }
                try {
                    if (profile.configType == EConfigType.CUSTOM || profile.configType == EConfigType.AETHER) row.note = "نوع غير مدعوم"
                    else test(item.second, row, down, up, downCap, upCap)
                } catch (e: Exception) {
                    row.note = if (stopped) "أوقف" else "فشل: ${e.message}"
                }
                runOnUiThread { rows.add(row); show(rows) }
            }
            stopped = true
            runOnUiThread {
                status.text = "انتهى. الاستهلاك الكلي: ${mb(rows.sumOf { it.used })}"
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }.start()
    }

    /** Starts a private core whose only route is the chosen server, then measures through its local SOCKS port. */
    private fun test(guid: String, row: Row, down: Boolean, up: Boolean, downCap: Long, upCap: Long) {
        val result = CoreConfigManager.getV2rayConfig4Speedtest(this, guid)
        if (!result.status || result.aetherCore != null) { row.note = "إعداد غير مدعوم"; return }
        val port = ServerSocket(0).use { it.localPort }
        val json = JsonParser.parseString(result.content).asJsonObject
        json.add("inbounds", JsonParser.parseString(
            """[{"listen":"127.0.0.1","port":$port,"protocol":"socks","settings":{"udp":false}}]"""))
        CoreNativeManager.initCoreEnv(this)
        val core = CoreNativeManager.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(l: Long, s: String?): Long = 0
        })
        try {
            core.startLoop(json.toString(), 0)
            Thread.sleep(300)
            val client = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
                .connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).build()
            download(client, 0, row)
            val pings = List(5) { val t = System.nanoTime(); download(client, 0, row); (System.nanoTime() - t) / 1_000_000 }
            row.ping = pings.sorted()[2]
            row.jitter = pings.zipWithNext { a, b -> abs(a - b) }.average().toLong()
            if (down) row.down = adaptive(downCap) { download(client, it, row) }
            if (up) row.up = adaptive(upCap) { upload(client, it, row) }
            client.connectionPool.evictAll()
        } finally {
            core.stopLoop()
        }
    }

    /** Grows the transfer until it lasts 2 seconds or the cap is spent; returns Mbps of the last one. */
    private fun adaptive(cap: Long, transfer: (Long) -> Double): Double {
        var size = 256 * 1024L
        var total = 0L
        while (true) {
            val seconds = transfer(size)
            total += size
            val next = minOf(size * 4, cap - total)
            if (stopped || seconds >= 2 || next <= size) return size * 8 / seconds / 1_000_000
            size = next
        }
    }

    private fun execute(client: OkHttpClient, request: Request): Response {
        if (stopped) error("stopped")
        val c = client.newCall(request)
        call = c
        val response = c.execute()
        if (!response.isSuccessful) { response.close(); error("HTTP ${response.code}") }
        return response
    }

    private fun download(client: OkHttpClient, bytes: Long, row: Row): Double =
        execute(client, Request.Builder().url("https://speed.cloudflare.com/__down?bytes=$bytes").build()).use { response ->
            val start = System.nanoTime()
            val stream = response.body.byteStream()
            val buffer = ByteArray(16384)
            var got = 0L
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                got += n
                row.used += n
            }
            if (got < bytes) error("incomplete")
            (System.nanoTime() - start) / 1e9
        }

    private fun upload(client: OkHttpClient, bytes: Long, row: Row): Double {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = bytes
            override fun writeTo(sink: BufferedSink) {
                val buffer = ByteArray(16384)
                var left = bytes
                while (left > 0) {
                    val n = minOf(left, buffer.size.toLong()).toInt()
                    sink.write(buffer, 0, n)
                    left -= n
                    row.used += n
                }
            }
        }
        val start = System.nanoTime()
        execute(client, Request.Builder().url("https://speed.cloudflare.com/__up").post(body).build()).close()
        return (System.nanoTime() - start) / 1e9
    }

    private fun show(list: List<Row>) {
        fun speed(v: Double) = if (v < 0) "-" else String.format(Locale.US, "%.1f Mbps", v)
        out.text = list.joinToString("\n\n") {
            "#${it.n} ${it.name}\nPing ${it.ping} ms | Jitter ${it.jitter} ms\nDown ${speed(it.down)} | Up ${speed(it.up)}\nData ${mb(it.used)} ${it.note}"
        }
    }

    private fun mb(bytes: Long) = String.format(Locale.US, "%.1f MB", bytes / MB.toDouble())

    private fun stop() { stopped = true; Thread { call?.cancel() }.start() }

    override fun onDestroy() { stop(); super.onDestroy() }

    private companion object { const val MB = 1024L * 1024L }
}
