package com.example.wifimonitor

import android.Manifest
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

data class WifiData(val ssid: String, val rssi: Int, val link: Int, val freq: Int, val gateway: String, val myIp: String)
data class Device(val ip: String, val name: String)

fun ipStr(v: Int) = "${v and 255}.${v shr 8 and 255}.${v shr 16 and 255}.${v shr 24 and 255}"

@Suppress("DEPRECATION")
fun readWifi(ctx: Context): WifiData {
    val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    val i = wm.connectionInfo
    val d = wm.dhcpInfo
    return WifiData(i.ssid.trim('"'), i.rssi, i.linkSpeed, i.frequency, ipStr(d.gateway), ipStr(d.ipAddress))
}

suspend fun tcpPing(host: String, port: Int): Long? = withContext(Dispatchers.IO) {
    try {
        val t = System.nanoTime()
        Socket().use { it.connect(InetSocketAddress(host, port), 1500) }
        (System.nanoTime() - t) / 1_000_000
    } catch (e: Exception) { null }
}

suspend fun gatewayPing(host: String): Long? = withContext(Dispatchers.IO) {
    try {
        val t = System.nanoTime()
        if (InetAddress.getByName(host).isReachable(1500)) (System.nanoTime() - t) / 1_000_000 else null
    } catch (e: Exception) { null }
}

suspend fun downloadTest(onProgress: (Double) -> Unit): Double = withContext(Dispatchers.IO) {
    val c = URL("https://speed.cloudflare.com/__down?bytes=25000000").openConnection() as HttpURLConnection
    c.connectTimeout = 5000
    c.readTimeout = 8000
    val buf = ByteArray(65536)
    var total = 0L
    val start = System.nanoTime()
    c.inputStream.use { s ->
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            total += n
            val sec = (System.nanoTime() - start) / 1e9
            if (sec > 0.3) onProgress(total * 8 / sec / 1e6)
            if (sec > 10) break
        }
    }
    val sec = (System.nanoTime() - start) / 1e9
    total * 8 / sec / 1e6
}

suspend fun checkDevice(ip: String): Device? = withContext(Dispatchers.IO) {
    var alive = try { InetAddress.getByName(ip).isReachable(400) } catch (e: Exception) { false }
    if (!alive) {
        for (p in intArrayOf(80, 443, 53, 8080)) {
            try { Socket().use { it.connect(InetSocketAddress(ip, p), 250) }; alive = true; break } catch (e: Exception) {}
        }
    }
    if (!alive) null else {
        val name = try { InetAddress.getByName(ip).canonicalHostName } catch (e: Exception) { ip }
        Device(ip, if (name == ip) "(naam pawa jayni)" else name)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { App() } }
    }
}

@Composable
fun App() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    var wifi by remember { mutableStateOf(readWifi(ctx)) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { wifi = readWifi(ctx) }
    LaunchedEffect(Unit) { permLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION) }
    // signal strength live update
    LaunchedEffect(Unit) { while (true) { wifi = readWifi(ctx); delay(2000) } }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TabRow(selectedTabIndex = tab) {
            listOf("WiFi", "Devices", "Router").forEachIndexed { i, t ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) })
            }
        }
        when (tab) {
            0 -> WifiTab(wifi)
            1 -> DevicesTab(wifi)
            else -> RouterTab(wifi.gateway)
        }
    }
}

@Composable
fun WifiTab(w: WifiData) {
    val scope = rememberCoroutineScope()
    var speed by remember { mutableStateOf<Double?>(null) }
    var testing by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }
    var pings by remember { mutableStateOf("") }
    val quality = when {
        w.rssi > -55 -> "Khub bhalo"
        w.rssi > -67 -> "Bhalo"
        w.rssi > -80 -> "Durbol (slow hote pare)"
        else -> "Khub durbol"
    }
    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Network: ${w.ssid}", style = MaterialTheme.typography.titleMedium)
        Text("Signal: ${w.rssi} dBm  ($quality)")
        Text("Link speed (phone <-> router): ${w.link} Mbps")
        Text("Band: ${if (w.freq > 4900) "5 GHz" else "2.4 GHz"}  (${w.freq} MHz)")
        Text("Amar IP: ${w.myIp}   Router IP: ${w.gateway}")
        HorizontalDivider()
        Button(enabled = !testing, onClick = {
            testing = true; err = ""; speed = null
            scope.launch {
                try { speed = downloadTest { speed = it } } catch (e: Exception) { err = "Speed test fail: ${e.message}" }
                testing = false
            }
        }) { Text(if (testing) "Test cholche..." else "Download speed test") }
        speed?.let { Text("Download: ${"%.1f".format(it)} Mbps", style = MaterialTheme.typography.titleLarge) }
        if (err.isNotEmpty()) Text(err)
        Button(onClick = {
            scope.launch {
                pings = "Ping cholche..."
                val g = gatewayPing(w.gateway)
                val a = tcpPing("8.8.8.8", 53)
                val b = tcpPing("1.1.1.1", 443)
                pings = "Router: ${g?.let { "$it ms" } ?: "pawa jayni"}\n" +
                        "Internet (Google): ${a?.let { "$it ms" } ?: "fail"}\n" +
                        "Internet (Cloudflare): ${b?.let { "$it ms" } ?: "fail"}\n\n" +
                        "Router-e bhalo kintu internet-e beshi ms hole shomoshya ISP-r."
            }
        }) { Text("Ping / latency check") }
        if (pings.isNotEmpty()) Text(pings)
    }
}

@Composable
fun DevicesTab(w: WifiData) {
    val scope = rememberCoroutineScope()
    val devices = remember { mutableStateListOf<Device>() }
    var scanning by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    Column(Modifier.padding(16.dp)) {
        Button(enabled = !scanning, onClick = {
            scanning = true; devices.clear()
            val base = w.myIp.substringBeforeLast(".")
            scope.launch {
                (1..254).chunked(40).forEach { chunk ->
                    progress = "Scan: ${chunk.last()}/254"
                    chunk.map { async { checkDevice("$base.$it") } }.awaitAll().filterNotNull().forEach { devices.add(it) }
                }
                progress = "Scan shesh. ${devices.size} ta device pawa gese."
                scanning = false
            }
        }) { Text(if (scanning) "Scan cholche..." else "Connected device scan koro") }
        Text(progress, Modifier.padding(vertical = 8.dp))
        LazyColumn {
            items(devices) { d ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(d.ip + if (d.ip == w.gateway) "  (Router)" else if (d.ip == w.myIp) "  (Ami)" else "",
                            style = MaterialTheme.typography.titleSmall)
                        Text(d.name)
                    }
                }
            }
        }
        Text("Note: Ei scan shudhu dekhay ke ke online. Kon device koto speed nicche ta Router tab-e router-er nijer page theke dekho.",
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun RouterTab(gateway: String) {
    var ip by remember(gateway) { mutableStateOf(gateway) }
    var url by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            OutlinedTextField(value = ip, onValueChange = { ip = it }, label = { Text("Router IP") },
                modifier = Modifier.weight(1f), singleLine = true)
            Spacer(Modifier.width(8.dp))
            Button(onClick = { url = "http://$ip" }) { Text("Open") }
        }
        Text("Router-er login page nijer ID/password diye login koro. Tarpor 'Connected Devices', 'Traffic Statistics' ba 'Bandwidth Control' menu dekho. Password ei app save kore na.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp))
        url?.let { u ->
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { c ->
                WebView(c).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = WebViewClient()
                    loadUrl(u)
                }
            }, update = { if (it.url != u) it.loadUrl(u) })
        }
    }
}
