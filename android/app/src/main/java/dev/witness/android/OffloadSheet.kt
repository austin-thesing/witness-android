@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.witness.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.util.Locale

private enum class CopiedField { ADDRESS, PIN }

@Composable
fun OffloadSheet(
    root: File,
    activeBundle: () -> File?,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences("offload", Context.MODE_PRIVATE) }

    var requirePin by remember { mutableStateOf(prefs.getBoolean("require_pin", true)) }
    var status by remember { mutableStateOf(OffloadStatus(requirePin = requirePin)) }
    var starting by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf<CopiedField?>(null) }
    var confirmClose by remember { mutableStateOf(false) }

    val nsd = remember(context) { LocalNsdAdvertiser(context) }
    val server = remember(root) {
        OffloadServer(
            rootsProvider = { listOf(root) },
            activeBundleProvider = activeBundle,
            hostProvider = { androidLocalIPv4(context) ?: OffloadServer.localWiFiIPv4() },
            onStatus = { next ->
                view.post { status = next }
            },
        )
    }

    val sending = status.isRunning && (status.activeConnections > 0 || status.speedMBps > 0.0)
    val showsPin = status.requirePin && status.pin.isNotEmpty()
    val link = remember(status.urlString, status.pin, showsPin) {
        if (status.urlString.isEmpty()) null
        else if (showsPin) "${status.urlString}/?pin=${status.pin}"
        else "${status.urlString}/"
    }

    val stopServer: () -> Unit = {
        starting = false
        nsd.unregister()
        scope.launch(Dispatchers.IO) { server.stop() }
    }

    val requestClose: () -> Unit = {
        if (sending) confirmClose = true
        else {
            stopServer()
            dismiss()
        }
    }

    DisposableEffect(view, status.isRunning) {
        val previous = view.keepScreenOn
        if (status.isRunning) view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }

    DisposableEffect(Unit) {
        onDispose {
            nsd.unregister()
            server.stop()
        }
    }

    LaunchedEffect(copied) {
        if (copied != null) {
            delay(1800)
            copied = null
        }
    }

    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { next ->
            if (next == SheetValue.Hidden && sending) {
                confirmClose = true
                false
            } else {
                true
            }
        },
    )

    ModalBottomSheet(
        onDismissRequest = requestClose,
        sheetState = sheetState,
        containerColor = Panel,
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp)
                .navigationBarsPadding(),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "Local transfer",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Tool(Icons.Outlined.Close, "Close", onClick = requestClose)
            }
            Spacer(Modifier.height(14.dp))

            if (!status.isRunning) {
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        Icons.Outlined.Wifi,
                        contentDescription = null,
                        tint = Muted,
                        modifier = Modifier.size(46.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Copy recordings to a computer on the same Wi-Fi.",
                        color = Muted,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Downloads stream directly as .zip files with no extra disk space.",
                        color = Muted,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                    )
                }

                Spacer(Modifier.height(18.dp))
                HorizontalDivider(color = Line)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable(role = Role.Switch, enabled = !starting) {
                            requirePin = !requirePin
                            prefs.edit().putBoolean("require_pin", requirePin).apply()
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Require 6-digit PIN", fontSize = 15.sp)
                        Text("Recommended on shared Wi-Fi networks", color = Muted, fontSize = 12.sp)
                    }
                    Switch(
                        checked = requirePin,
                        enabled = !starting,
                        onCheckedChange = {
                            requirePin = it
                            prefs.edit().putBoolean("require_pin", it).apply()
                        },
                    )
                }
                HorizontalDivider(color = Line)

                status.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                    Spacer(Modifier.height(12.dp))
                    Text(err, color = Warn, fontSize = 13.sp)
                }

                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = {
                        starting = true
                        status = status.copy(errorMessage = null)
                        val pinEnabled = requirePin
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { server.start(port = 0, requirePin = pinEnabled) }
                            }
                            starting = false
                            result.onSuccess { started ->
                                status = started
                                if (started.port > 0) nsd.register(started.port)
                            }.onFailure { err ->
                                status = status.copy(
                                    isRunning = false,
                                    errorMessage = err.message ?: "Could not start local server.",
                                )
                            }
                        }
                    },
                    enabled = !starting,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                ) {
                    Text(if (starting) "Starting…" else "Start server")
                }
            } else {
                if (link != null) {
                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        QrCodeCard(payload = link, size = 188.dp)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Open this address on your computer",
                            fontWeight = FontWeight.Medium,
                            fontSize = 15.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    CopyRow(
                        label = "Address",
                        value = status.urlString,
                        largeMono = false,
                        copied = copied == CopiedField.ADDRESS,
                        onCopy = {
                            copyToClipboard(context, "Witness Address", status.urlString)
                            copied = CopiedField.ADDRESS
                        },
                    )
                    if (showsPin) {
                        Spacer(Modifier.height(10.dp))
                        CopyRow(
                            label = "PIN",
                            value = status.pin,
                            largeMono = true,
                            copied = copied == CopiedField.PIN,
                            onCopy = {
                                copyToClipboard(context, "Witness PIN", status.pin)
                                copied = CopiedField.PIN
                            },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Keep Witness open while files copy.",
                        color = Muted,
                        fontSize = 12.sp,
                    )
                } else {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Base)
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Outlined.WifiOff, contentDescription = null, tint = Warn)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            "Connect this phone to Wi-Fi, then stop and start again.",
                            color = Ink,
                            fontSize = 14.sp,
                        )
                    }
                }

                if (sending || status.bytesSent > 0L) {
                    Spacer(Modifier.height(14.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Base)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (sending) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Ink,
                            )
                            Spacer(Modifier.width(12.dp))
                        }
                        val label = when {
                            sending && status.speedMBps > 0.0 -> {
                                val fmt = if (status.speedMBps >= 10.0) "%.0f" else "%.1f"
                                "Sending… ${fmt.format(Locale.US, status.speedMBps)} MB/s"
                            }
                            sending -> "Sending…"
                            else -> "Transferred ${bytes(status.bytesSent)}"
                        }
                        Text(label, fontFamily = Mono, fontSize = 13.sp, color = Ink)
                    }
                }

                status.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                    Spacer(Modifier.height(12.dp))
                    Text(err, color = Warn, fontSize = 13.sp)
                }

                Spacer(Modifier.height(20.dp))
                OutlinedButton(
                    onClick = stopServer,
                    border = BorderStroke(1.dp, Tally.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                ) {
                    Text("Stop server", color = Tally, fontWeight = FontWeight.SemiBold)
                }
            }
            Spacer(Modifier.height(26.dp))
        }
    }

    if (confirmClose) {
        AlertDialog(
            onDismissRequest = { confirmClose = false },
            title = { Text("Stop copying files?") },
            text = { Text("Files that are still copying won't finish.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClose = false
                    stopServer()
                    dismiss()
                }) { Text("Stop and Close", color = Tally) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClose = false }) { Text("Keep Copying") }
            },
        )
    }
}

@Composable
private fun CopyRow(
    label: String,
    value: String,
    largeMono: Boolean,
    copied: Boolean,
    onCopy: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Base)
            .clickable(onClick = onCopy)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(2.dp))
            Text(
                value,
                color = Ink,
                fontFamily = Mono,
                fontSize = if (largeMono) 22.sp else 14.sp,
                fontWeight = if (largeMono) FontWeight.SemiBold else FontWeight.Medium,
                letterSpacing = if (largeMono) 3.sp else 0.sp,
            )
        }
        Spacer(Modifier.width(10.dp))
        Icon(
            if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
            contentDescription = if (copied) "Copied" else "Copy $label",
            tint = if (copied) Color(0xFF5CD787) else Muted,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun QrCodeCard(payload: String, size: Dp) {
    val matrix = remember(payload) { encodeQrMatrix(payload) } ?: return
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .padding(10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cols = matrix.width
            val rows = matrix.height
            if (cols <= 0 || rows <= 0) return@Canvas
            val cellW = this.size.width / cols
            val cellH = this.size.height / rows
            for (y in 0 until rows) {
                for (x in 0 until cols) {
                    if (matrix[x, y]) {
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset(x * cellW, y * cellH),
                            size = Size(cellW + 0.5f, cellH + 0.5f),
                        )
                    }
                }
            }
        }
    }
}

private fun encodeQrMatrix(payload: String): BitMatrix? = runCatching {
    QRCodeWriter().encode(
        payload,
        BarcodeFormat.QR_CODE,
        0,
        0,
        mapOf(EncodeHintType.MARGIN to 0),
    )
}.getOrNull()

private fun copyToClipboard(context: Context, label: String, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun androidLocalIPv4(context: Context): String? = runCatching {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
    val candidates = buildList {
        cm.activeNetwork?.let(::add)
        @Suppress("DEPRECATION")
        cm.allNetworks.forEach { if (it !in this) add(it) }
    }
    var ethernetIp: String? = null
    for (network in candidates) {
        val caps = cm.getNetworkCapabilities(network) ?: continue
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val isEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!isWifi && !isEth) continue
        val lp = cm.getLinkProperties(network) ?: continue
        val ip = lp.linkAddresses
            .map { it.address }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .firstOrNull { !it.startsWith("127.") && it != "0.0.0.0" && !it.startsWith("169.254.") }
            ?: continue
        if (isWifi) return ip
        if (ethernetIp == null) ethernetIp = ip
    }
    ethernetIp
}.getOrNull()

private class LocalNsdAdvertiser(context: Context) {
    private val manager = runCatching {
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }.getOrNull()
    private var listener: NsdManager.RegistrationListener? = null

    @Synchronized
    fun register(port: Int) {
        unregister()
        val nsd = manager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = "Witness"
            serviceType = "_witness._tcp."
            setPort(port)
        }
        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        listener = regListener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener) }
            .onFailure { listener = null }
    }

    @Synchronized
    fun unregister() {
        val current = listener ?: return
        listener = null
        runCatching { manager?.unregisterService(current) }
    }
}
