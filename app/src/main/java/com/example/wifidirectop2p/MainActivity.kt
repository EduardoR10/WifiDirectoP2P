package com.example.wifidirectop2p

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.wifidirectop2p.ui.theme.WifiDirectoP2PTheme
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

// ──────────────────────────────────────────────────────────
//  COLORES
// ──────────────────────────────────────────────────────────
private val NavyBlue   = Color(0xFF0D47A1)
private val MedBlue    = Color(0xFF1565C0)
private val PaleBlue   = Color(0xFFE3F2FD)
private val GreenBg    = Color(0xFFE8F5E9)
private val ErrorRed   = Color(0xFFC62828)
private val TextDark   = Color(0xFF212121)
private val TextGray   = Color(0xFF546E7A)

// ──────────────────────────────────────────────────────────
//  ESTADO COMPARTIDO (ViewModel-lite con object)
// ──────────────────────────────────────────────────────────

object P2PState {
    var isP2pEnabled     by mutableStateOf(false)
    var statusText       by mutableStateOf("Iniciando...")
    var thisDeviceInfo   by mutableStateOf("Este dispositivo: (esperando...)")
    var connectionInfo   by mutableStateOf("Sin conexión")
    var isConnected      by mutableStateOf(false)
    var peers            = mutableStateListOf<WifiP2pDevice>()
    var messages         = mutableStateListOf<String>()
    var wifiP2pInfo      : WifiP2pInfo? = null
}

// ──────────────────────────────────────────────────────────
//  MAIN ACTIVITY
// ──────────────────────────────────────────────────────────
class MainActivity : ComponentActivity(),
    WifiP2pManager.PeerListListener,
    WifiP2pManager.ConnectionInfoListener {

    companion object {
        private const val TAG  = "WiFiDirectP2P"
        private const val PORT = 8988
    }

    // --- WiFi P2P ---
    private lateinit var manager: WifiP2pManager
    private lateinit var channel: WifiP2pManager.Channel
    private lateinit var receiver: BroadcastReceiver
    private lateinit var intentFilter: IntentFilter

    // --- Socket servidor ---
    private var serverSocket: ServerSocket? = null

    // --- Dispositivo seleccionado en la lista ---
    private var selectedDevice: WifiP2pDevice? = null

    // ── Launcher de permisos ──────────────────────────────
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (!allGranted) {
            P2PState.statusText = "⚠️ Permisos necesarios no concedidos"
        }
    }

    // ─────────────────────────────────────────────────────
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // 1️⃣  Inicializar WifiP2pManager
        manager = getSystemService(WIFI_P2P_SERVICE) as WifiP2pManager

        // 2️⃣  Crear canal de comunicación con el framework P2P
        channel = manager.initialize(this, mainLooper) {
            Log.d(TAG, "Canal WiFi P2P desconectado")
            P2PState.statusText = "Canal P2P desconectado"
        }

        // 3️⃣  Crear BroadcastReceiver para escuchar eventos del sistema
        receiver = WiFiDirectBroadcastReceiver(manager, channel, this)

        // 4️⃣  Definir qué intents escuchar
        intentFilter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }

        // 5️⃣  Solicitar permisos
        requestRequiredPermissions()

        // 6️⃣  UI con Compose
        setContent {
            WifiDirectoP2PTheme {
                WiFiDirectScreen(
                    onDiscover    = { safeDiscoverPeers() },
                    onConnect     = { safeConnectToPeer() },
                    onDisconnect  = { disconnect() },
                    onSend        = { msg -> sendMessage(msg) },
                    onSelectPeer  = { device ->
                        selectedDevice = device
                    }
                )
            }
        }
    }

    // ─────────────────────────────────────────────────────
    //  CICLO DE VIDA — registrar/liberar receiver
    // ─────────────────────────────────────────────────────
    override fun onResume() {
        super.onResume()
        registerReceiver(receiver, intentFilter)
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(receiver)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopServer()
    }

    // ─────────────────────────────────────────────────────
    //  DESCUBRIMIENTO DE PEERS (SEGURO)
    // ─────────────────────────────────────────────────────
    private fun safeDiscoverPeers() {
        if (!hasRequiredPermissions()) {
            requestRequiredPermissions()
            return
        }
        
        if (ActivityCompat.checkSelfPermission(this, getRequiredPermission()) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        if (!P2PState.isP2pEnabled) {
            P2PState.statusText = "⚠️ Activa WiFi Direct en ajustes"
            return
        }

        P2PState.statusText = "🔍 Buscando dispositivos..."
        P2PState.peers.clear()
        selectedDevice = null

        manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                P2PState.statusText = "Descubrimiento iniciado, esperando peers..."
                Log.d(TAG, "discoverPeers → éxito")
            }
            override fun onFailure(reason: Int) {
                P2PState.statusText = "❌ Error al buscar: ${reasonToString(reason)}"
                Log.e(TAG, "discoverPeers → fallo $reason")
            }
        })
    }

    // ─────────────────────────────────────────────────────
    //  CONEXIÓN AL PEER SELECCIONADO (SEGURO)
    // ─────────────────────────────────────────────────────
    private fun safeConnectToPeer() {
        val device = selectedDevice ?: run {
            P2PState.statusText = "⚠️ Selecciona un dispositivo primero"
            return
        }

        if (!hasRequiredPermissions()) {
            requestRequiredPermissions()
            return
        }

        if (ActivityCompat.checkSelfPermission(this, getRequiredPermission()) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        val config = WifiP2pConfig().apply { deviceAddress = device.deviceAddress }

        manager.connect(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                P2PState.statusText = "Conectando a ${device.deviceName}..."
                Log.d(TAG, "connect → solicitud enviada")
            }
            override fun onFailure(reason: Int) {
                P2PState.statusText = "❌ Conexión fallida: ${reasonToString(reason)}"
                Log.e(TAG, "connect → fallo $reason")
            }
        })
    }

    // ─────────────────────────────────────────────────────
    //  DESCONEXIÓN
    // ─────────────────────────────────────────────────────
    fun disconnect() {
        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                P2PState.isConnected    = false
                P2PState.wifiP2pInfo    = null
                P2PState.connectionInfo = "Sin conexión"
                P2PState.statusText     = "Desconectado"
                P2PState.messages.clear()
                selectedDevice = null
                stopServer()
                Log.d(TAG, "removeGroup → éxito")
            }
            override fun onFailure(reason: Int) {
                Log.e(TAG, "removeGroup → fallo $reason")
            }
        })
    }

    // ─────────────────────────────────────────────────────
    //  ENVÍO DE MENSAJE (socket TCP)
    // ─────────────────────────────────────────────────────
    fun sendMessage(msg: String) {
        val info = P2PState.wifiP2pInfo ?: run {
            P2PState.statusText = "⚠️ Sin conexión activa"
            return
        }
        val ownerAddress = info.groupOwnerAddress ?: return

        Thread {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(ownerAddress, PORT), 5000)
                    socket.getOutputStream().apply {
                        write(msg.toByteArray())
                        flush()
                    }
                    Log.d(TAG, "Mensaje enviado: $msg")
                    runOnUiThread { P2PState.messages.add("Yo: $msg") }
                }
            } catch (e: IOException) {
                Log.e(TAG, "Error enviando", e)
                runOnUiThread {
                    P2PState.statusText = "❌ Error al enviar: ${e.message}"
                }
            }
        }.start()
    }

    // ─────────────────────────────────────────────────────
    //  SERVIDOR TCP (solo Group Owner)
    // ─────────────────────────────────────────────────────
    fun startServer() {
        Thread {
            try {
                serverSocket = ServerSocket(PORT)
                Log.d(TAG, "Servidor escuchando en puerto $PORT")
                runOnUiThread { P2PState.messages.add("📡 Servidor activo (puerto $PORT)") }

                while (serverSocket?.isClosed == false) {
                    val client = serverSocket!!.accept()
                    val buffer = ByteArray(1024)
                    val bytes  = client.getInputStream().read(buffer)
                    if (bytes > 0) {
                        val received = String(buffer, 0, bytes)
                        Log.d(TAG, "Mensaje recibido: $received")
                        runOnUiThread { P2PState.messages.add("Peer: $received") }
                    }
                    client.close()
                }
            } catch (e: IOException) {
                if (e.message?.contains("Socket closed") == false) {
                    Log.e(TAG, "Error en servidor", e)
                }
            }
        }.start()
    }

    private fun stopServer() {
        serverSocket?.takeIf { !it.isClosed }?.close()
    }

    // ─────────────────────────────────────────────────────
    //  CALLBACKS DEL FRAMEWORK P2P
    // ─────────────────────────────────────────────────────

    /** Llamado cuando cambia la lista de peers — implementa PeerListListener */
    override fun onPeersAvailable(peerList: WifiP2pDeviceList) {
        P2PState.peers.clear()
        P2PState.peers.addAll(peerList.deviceList)
        P2PState.statusText = if (P2PState.peers.isEmpty())
            "No se encontraron dispositivos"
        else
            "${P2PState.peers.size} dispositivo(s) encontrado(s)"
        selectedDevice = null
    }

    /** Llamado cuando cambia el estado de la conexión — implementa ConnectionInfoListener */
    override fun onConnectionInfoAvailable(info: WifiP2pInfo) {
        P2PState.wifiP2pInfo = info
        P2PState.isConnected = info.groupFormed

        if (info.groupFormed) {
            val role    = if (info.isGroupOwner) "🏠 Group Owner (Servidor)" else "💻 Cliente"
            val ownerIp = info.groupOwnerAddress?.hostAddress ?: "desconocida"
            P2PState.connectionInfo = "✅ Conectado\nRol: $role\nIP Group Owner: $ownerIp"
            P2PState.statusText     = "¡Conectado!"

            // Solo el Group Owner inicia el servidor de escucha
            if (info.isGroupOwner) startServer()
        } else {
            P2PState.connectionInfo = "Sin conexión"
        }
    }

    // ─────────────────────────────────────────────────────
    //  MÉTODOS PÚBLICOS PARA EL BROADCAST RECEIVER
    // ─────────────────────────────────────────────────────
    fun setIsWifiP2pEnabled(enabled: Boolean) {
        P2PState.isP2pEnabled = enabled
        P2PState.statusText   = if (enabled) "✅ WiFi Direct activado" else "❌ WiFi Direct desactivado"
    }

    fun updateThisDevice(device: WifiP2pDevice) {
        P2PState.thisDeviceInfo = "Este dispositivo:\n${device.deviceName} — ${device.deviceAddress}"
    }

    fun requestPeersUpdate() {
        if (hasRequiredPermissions()) {
            if (ActivityCompat.checkSelfPermission(this, getRequiredPermission()) == PackageManager.PERMISSION_GRANTED) {
                manager.requestPeers(channel, this)
            }
        }
    }

    fun requestConnectionUpdate() {
        manager.requestConnectionInfo(channel, this)
    }

    // ─────────────────────────────────────────────────────
    //  PERMISOS EN TIEMPO DE EJECUCIÓN
    // ─────────────────────────────────────────────────────
    private fun getRequiredPermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.NEARBY_WIFI_DEVICES
        else
            Manifest.permission.ACCESS_FINE_LOCATION
    }

    private fun hasRequiredPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, getRequiredPermission()) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRequiredPermissions() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(this@MainActivity,
                        Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED)
                    add(Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                if (ContextCompat.checkSelfPermission(this@MainActivity,
                        Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (perms.isNotEmpty()) permissionLauncher.launch(perms.toTypedArray())
    }

    // ─────────────────────────────────────────────────────
    //  UTILIDAD
    // ─────────────────────────────────────────────────────
    private fun reasonToString(reason: Int) = when (reason) {
        WifiP2pManager.ERROR           -> "Error interno"
        WifiP2pManager.P2P_UNSUPPORTED -> "P2P no soportado"
        WifiP2pManager.BUSY            -> "Framework ocupado"
        else                           -> "Razón desconocida ($reason)"
    }
}

// ──────────────────────────────────────────────────────────
//  COMPOSABLE PRINCIPAL — PANTALLA COMPLETA
// ──────────────────────────────────────────────────────────
@Composable
fun WiFiDirectScreen(
    onDiscover   : () -> Unit,
    onConnect    : () -> Unit,
    onDisconnect : () -> Unit,
    onSend       : (String) -> Unit,
    onSelectPeer : (WifiP2pDevice) -> Unit
) {
    // Estado local de UI
    var selectedIndex  by remember { mutableIntStateOf(-1) }
    var messageInput   by remember { mutableStateOf("") }
    val scrollState    = rememberScrollState()

    // Leer del estado global observable
    val isP2pEnabled  = P2PState.isP2pEnabled
    val isConnected   = P2PState.isConnected
    val statusText    = P2PState.statusText
    val thisDevice    = P2PState.thisDeviceInfo
    val connInfo      = P2PState.connectionInfo
    val peers         = P2PState.peers
    val messages      = P2PState.messages

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF5F8FF))
            .verticalScroll(scrollState)
            .padding(WindowInsets.systemBars.asPaddingValues())
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {

        // ── Título ──────────────────────────────────────
        Text(
            text       = "📡 WiFi Direct P2P",
            fontSize   = 22.sp,
            fontWeight = FontWeight.Bold,
            color      = NavyBlue,
            modifier   = Modifier.fillMaxWidth(),
            textAlign  = TextAlign.Center
        )

        Spacer(Modifier.height(10.dp))

        // ── Info de este dispositivo ─────────────────────
        InfoCard(text = thisDevice, background = PaleBlue)

        Spacer(Modifier.height(8.dp))

        // ── Estado WiFi P2P ──────────────────────────────
        InfoCard(
            text       = statusText,
            background = Color(0xFFBBDEFB),
            textColor  = NavyBlue,
            bold       = true
        )

        Spacer(Modifier.height(12.dp))

        // ── Botones Buscar / Conectar ────────────────────
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick  = onDiscover,
                enabled  = isP2pEnabled,
                colors   = ButtonDefaults.buttonColors(containerColor = MedBlue),
                modifier = Modifier.weight(1f)
            ) { Text("🔍 Buscar") }

            Button(
                onClick  = onConnect,
                enabled  = selectedIndex >= 0 && !isConnected,
                colors   = ButtonDefaults.buttonColors(containerColor = Color(0xFF388E3C)),
                modifier = Modifier.weight(1f)
            ) { Text("🔗 Conectar") }
        }

        Spacer(Modifier.height(8.dp))

        // ── Botón Desconectar ────────────────────────────
        Button(
            onClick  = onDisconnect,
            enabled  = isConnected,
            colors   = ButtonDefaults.buttonColors(containerColor = ErrorRed),
            modifier = Modifier.fillMaxWidth()
        ) { Text("✖ Desconectar") }

        Spacer(Modifier.height(14.dp))

        // ── Lista de dispositivos ────────────────────────
        Text("Dispositivos encontrados:", fontWeight = FontWeight.Bold, color = NavyBlue)
        Spacer(Modifier.height(4.dp))

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (peers.isEmpty()) 50.dp else (peers.size * 64).coerceAtMost(192).dp),
            shape    = RoundedCornerShape(8.dp),
            color    = Color.White,
            shadowElevation = 2.dp
        ) {
            if (peers.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Sin dispositivos aún", color = TextGray, fontSize = 13.sp)
                }
            } else {
                LazyColumn {
                    items(peers) { device ->
                        val index = peers.indexOf(device)
                        val isSelected = index == selectedIndex
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (isSelected) PaleBlue else Color.White)
                                .clickable {
                                    selectedIndex = index
                                    onSelectPeer(device)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("📱", fontSize = 22.sp)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(
                                    device.deviceName.ifEmpty { "Dispositivo desconocido" },
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize   = 14.sp,
                                    color      = if (isSelected) NavyBlue else TextDark
                                )
                                Text(
                                    device.deviceAddress,
                                    fontSize = 11.sp,
                                    color    = TextGray,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        if (index < peers.lastIndex) HorizontalDivider(color = Color(0xFFE0E0E0))
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // ── Info de conexión ─────────────────────────────
        InfoCard(text = connInfo, background = GreenBg)

        Spacer(Modifier.height(14.dp))

        // ── Mensajes ─────────────────────────────────────
        Text("Mensajes:", fontWeight = FontWeight.Bold, color = NavyBlue)
        Spacer(Modifier.height(4.dp))

        Surface(
            modifier        = Modifier.fillMaxWidth().height(130.dp),
            shape           = RoundedCornerShape(8.dp),
            color           = Color.White,
            shadowElevation = 2.dp
        ) {
            LazyColumn(
                modifier        = Modifier.padding(10.dp),
                reverseLayout   = false
            ) {
                if (messages.isEmpty()) {
                    item {
                        Text("(sin mensajes aún)", color = TextGray, fontSize = 12.sp)
                    }
                }
                items(messages) { msg ->
                    val isMine = msg.startsWith("Yo:")
                    Text(
                        text     = msg,
                        fontSize = 13.sp,
                        color    = if (isMine) NavyBlue else TextDark,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // ── Input + Enviar ────────────────────────────────
        Row(
            modifier              = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment     = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value         = messageInput,
                onValueChange = { messageInput = it },
                placeholder   = { Text("Escribe un mensaje...") },
                enabled       = isConnected,
                modifier      = Modifier.weight(1f),
                singleLine    = true,
                shape         = RoundedCornerShape(8.dp)
            )
            Button(
                onClick  = {
                    if (messageInput.isNotBlank()) {
                        onSend(messageInput.trim())
                        messageInput = ""
                    }
                },
                enabled  = isConnected && messageInput.isNotBlank(),
                colors   = ButtonDefaults.buttonColors(containerColor = MedBlue)
            ) { Text("Enviar") }
        }

        Spacer(Modifier.height(16.dp))
    }
}

// ── Componente reutilizable de tarjeta informativa ──────
@Composable
private fun InfoCard(
    text       : String,
    background : Color,
    textColor  : Color  = TextDark,
    bold       : Boolean = false
) {
    Text(
        text       = text,
        fontSize   = 13.sp,
        color      = textColor,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        modifier   = Modifier
            .fillMaxWidth()
            .background(background, RoundedCornerShape(6.dp))
            .padding(10.dp)
    )
}
