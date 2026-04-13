package com.example.wifidirectop2p

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.util.Log

/**
 * WiFiDirectBroadcastReceiver — Escucha los 4 eventos del sistema WiFi Direct.
 *
 *
 * Evento 1: WIFI_P2P_STATE_CHANGED_ACTION   → WiFi Direct activado/desactivado
 * Evento 2: WIFI_P2P_PEERS_CHANGED_ACTION   → Lista de peers cercanos cambió
 * Evento 3: WIFI_P2P_CONNECTION_CHANGED_ACTION → Estado de conexión cambió
 * Evento 4: WIFI_P2P_THIS_DEVICE_CHANGED_ACTION → Info de este dispositivo cambió
 */
class WiFiDirectBroadcastReceiver(
    private val manager  : WifiP2pManager,
    private val channel  : WifiP2pManager.Channel,
    private val activity : MainActivity
) : BroadcastReceiver() {

    companion object {
        private const val TAG = "WiFiDirectReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {

            // ─────────────────────────────────────────────────────────
            // 1. WiFi Direct activado o desactivado en el dispositivo
            // ─────────────────────────────────────────────────────────
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                val state   = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                val enabled = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                activity.setIsWifiP2pEnabled(enabled)
                Log.d(TAG, "WiFi P2P ${if (enabled) "ACTIVADO" else "DESACTIVADO"}")
            }

            // ─────────────────────────────────────────────────────────
            // 2. La lista de peers disponibles cambió → pedir lista actualizada
            // ─────────────────────────────────────────────────────────
            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                // requestPeers() llama a onPeersAvailable() en la Activity
                try {
                    activity.requestPeersUpdate()
                } catch (e: SecurityException) {
                    Log.e(TAG, "Sin permiso para requestPeers", e)
                }
                Log.d(TAG, "PEERS_CHANGED: solicitando lista actualizada")
            }

            // ─────────────────────────────────────────────────────────
            // 3. El estado de la conexión P2P cambió
            // ─────────────────────────────────────────────────────────
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                val networkInfo = intent.getParcelableExtra<NetworkInfo>(
                    WifiP2pManager.EXTRA_NETWORK_INFO
                )
                if (networkInfo?.isConnected == true) {
                    // Hay conexión → pedir info del grupo (IP, rol GO/cliente)
                    activity.requestConnectionUpdate()
                    Log.d(TAG, "Conectado → requestConnectionInfo")
                } else {
                    Log.d(TAG, "Desconectado")
                }
            }

            // ─────────────────────────────────────────────────────────
            // 4. La configuración de este dispositivo cambió
            // ─────────────────────────────────────────────────────────
            WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                val device = intent.getParcelableExtra<WifiP2pDevice>(
                    WifiP2pManager.EXTRA_WIFI_P2P_DEVICE
                )
                device?.let {
                    activity.updateThisDevice(it)
                    Log.d(TAG, "Este dispositivo: ${it.deviceName}")
                }
            }
        }
    }
}