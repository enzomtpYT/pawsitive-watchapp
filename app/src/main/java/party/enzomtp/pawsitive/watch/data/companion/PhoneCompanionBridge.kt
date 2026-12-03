package party.enzomtp.pawsitive.watch.data.companion

import android.content.Context
import android.net.Uri
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import party.enzomtp.pawsitive.watch.complication.PawsitiveComplicationService
import party.enzomtp.pawsitive.watch.data.local.MoodCheckInPayload
import party.enzomtp.pawsitive.watch.data.local.PendingMoodQueue
import party.enzomtp.pawsitive.watch.data.local.TelemetryBufferDatabase
import party.enzomtp.pawsitive.watch.data.local.WatchPreferences
import party.enzomtp.pawsitive.watch.model.TelemetryPoint
import party.enzomtp.pawsitive.watch.service.TelemetryRuntimeState
import party.enzomtp.pawsitive.watch.service.TransportConnectionState
import party.enzomtp.pawsitive.watch.tile.QuickMoodTileService
import party.enzomtp.pawsitive.watch.tile.TelemetryControlTileService
import java.nio.charset.StandardCharsets

/**
 * Wear OS Data Layer client coordinating encrypted-Bluetooth auto-pairing (`/pawsitive/config`),
 * E2EE-safe wrist mood relay (`/pawsitive/mood_checkin` + local `PendingMoodQueue` offline fallback),
 * and phone-relayed offline telemetry batches (`/pawsitive/telemetry_relay`).
 */
class PhoneCompanionClient(context: Context) {

    private val appContext = context.applicationContext
    private val nodeClient by lazy { Wearable.getNodeClient(appContext) }
    private val messageClient by lazy { Wearable.getMessageClient(appContext) }
    private val dataClient by lazy { Wearable.getDataClient(appContext) }

    suspend fun getConnectedPhoneNodes(): List<Node> = withContext(Dispatchers.IO) {
        try {
            nodeClient.connectedNodes.await()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Asks connected phone node(s) to push their current server URL & favorite tags over Data Layer.
     * Returns the number of connected phone nodes messaged.
     */
    suspend fun requestConfigFromPhone(): Int = withContext(Dispatchers.IO) {
        val nodes = getConnectedPhoneNodes()
        var sent = 0
        for (node in nodes) {
            try {
                messageClient.sendMessage(
                    node.id,
                    CompanionDataCodec.PATH_REQUEST_CONFIG,
                    ByteArray(0),
                ).await()
                sent++
            } catch (_: Throwable) {
                // Try remaining nodes
            }
        }
        sent
    }

    /**
     * Pulls the latest persisted `/pawsitive/config` `DataItem` pushed by the phone companion app.
     */
    suspend fun pullLatestConfigFromDataClient(): Boolean = withContext(Dispatchers.IO) {
        try {
            val uri = Uri.parse("wear://*${CompanionDataCodec.PATH_CONFIG}")
            val buffer = dataClient.getDataItems(uri).await()
            var applied = false
            try {
                for (item in buffer) {
                    val dataMap = DataMapItem.fromDataItem(item).dataMap
                    val config = extractConfigFromDataMap(dataMap)
                    if (config != null && applyConfigPayload(appContext, config)) {
                        applied = true
                    }
                }
            } finally {
                buffer.release()
            }
            applied
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Sends a wrist mood check-in to the connected phone companion app (which encrypts with the
     * user's E2EE DEK and syncs). If no phone node is reachable or BT send fails, persists the
     * check-in into `PendingMoodQueue` SQLite for automatic delivery on reconnect.
     *
     * @return `true` if delivered immediately over BT, `false` if queued offline for later delivery.
     */
    suspend fun sendMoodCheckInOrQueue(payload: MoodCheckInPayload): Boolean = withContext(Dispatchers.IO) {
        val prefs = WatchPreferences.getInstance(appContext)
        prefs.setTodayMoodScore(payload.score)
        PawsitiveComplicationService.requestUpdate(appContext)
        QuickMoodTileService.requestUpdate(appContext)

        val delivered = sendMoodMessageToPhone(payload)
        if (!delivered) {
            val queue = PendingMoodQueue(appContext)
            try {
                queue.enqueue(payload)
            } finally {
                try {
                    queue.close()
                } catch (_: Exception) {
                }
            }
        }
        delivered
    }

    /**
     * Drains all queued offline wrist mood check-ins once a connected phone node is available.
     */
    suspend fun flushPendingMoods(): Int = withContext(Dispatchers.IO) {
        val nodes = getConnectedPhoneNodes()
        if (nodes.isEmpty()) return@withContext 0

        val queue = PendingMoodQueue(appContext)
        try {
            val outcome = PendingMoodQueue.drainMoodQueue(
                peekOldest = { limit -> queue.peekOldest(limit) },
                sendToPhone = { payload -> sendMoodMessageToNodes(nodes, payload) },
                deleteIds = { ids -> queue.deleteByIds(ids) },
                countPending = { queue.countPending() },
            )
            outcome.sentCount
        } finally {
            try {
                queue.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Relays buffered offline HR/HRV telemetry samples to the phone over Bluetooth when the watch
     * lacks direct Wi-Fi/LTE connectivity. The phone forwards to `POST /api/v1/data/batch` and
     * replies on `/pawsitive/telemetry_relay_ack` so the watch deletes confirmed rows cleanly.
     */
    suspend fun relayOfflineTelemetryBatch(points: List<TelemetryPoint>): Boolean = withContext(Dispatchers.IO) {
        if (points.isEmpty()) return@withContext false
        val nodes = getConnectedPhoneNodes()
        if (nodes.isEmpty()) return@withContext false
        val bytes = CompanionDataCodec.encodeTelemetryRelayJson(points).toByteArray(StandardCharsets.UTF_8)
        for (node in nodes) {
            try {
                messageClient.sendMessage(node.id, CompanionDataCodec.PATH_TELEMETRY_RELAY, bytes).await()
                return@withContext true
            } catch (_: Throwable) {
            }
        }
        false
    }

    private suspend fun sendMoodMessageToPhone(payload: MoodCheckInPayload): Boolean {
        val nodes = getConnectedPhoneNodes()
        if (nodes.isEmpty()) return false
        return sendMoodMessageToNodes(nodes, payload)
    }

    private suspend fun sendMoodMessageToNodes(nodes: List<Node>, payload: MoodCheckInPayload): Boolean {
        val bytes = CompanionDataCodec.encodeMoodCheckInJson(payload).toByteArray(StandardCharsets.UTF_8)
        for (node in nodes) {
            try {
                messageClient.sendMessage(node.id, CompanionDataCodec.PATH_MOOD_CHECKIN, bytes).await()
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    companion object {
        internal fun extractConfigFromDataMap(dataMap: com.google.android.gms.wearable.DataMap): CompanionConfigPayload? {
            val rawPayload = dataMap.getString(CompanionDataCodec.DATA_MAP_PAYLOAD_KEY)
            if (!rawPayload.isNullOrBlank()) {
                return CompanionDataCodec.parseConfigJson(rawPayload)
            }
            val serverUrl = dataMap.getString("server_url")?.trim()?.takeIf { it.isNotEmpty() }
            val accessToken = dataMap.getString("access_token")?.trim()?.takeIf { it.isNotEmpty() }
            val allowLan = if (dataMap.containsKey("allow_cleartext_lan")) {
                dataMap.getBoolean("allow_cleartext_lan", false)
            } else {
                null
            }
            val favoriteTags = dataMap.getStringArrayList("favorite_tags")
            val updatedAt = dataMap.getLong("updated_at_ms", 0L)
            if (serverUrl == null && accessToken == null && favoriteTags == null) return null
            return CompanionConfigPayload(
                serverUrl = serverUrl,
                accessToken = accessToken,
                allowCleartextLan = allowLan,
                favoriteTags = favoriteTags,
                updatedAtMs = updatedAt,
            )
        }

        /**
         * Validates and persists a `/pawsitive/config` payload into `WatchPreferences` (using
         * Android Keystore AES-256-GCM encryption for `accessToken` and strict URL validation).
         */
        fun applyConfigPayload(context: Context, config: CompanionConfigPayload): Boolean {
            val prefs = WatchPreferences.getInstance(context)
            var changed = false

            if (config.allowCleartextLan != null) {
                prefs.setAllowCleartextLan(config.allowCleartextLan)
                changed = true
            }

            if (!config.serverUrl.isNullOrBlank()) {
                val allowLan = config.allowCleartextLan ?: prefs.isAllowCleartextLan()
                if (prefs.setServerUrl(config.serverUrl, allowCleartextLan = allowLan)) {
                    changed = true
                }
            }

            if (!config.accessToken.isNullOrBlank()) {
                if (prefs.setApiToken(config.accessToken)) {
                    if (TelemetryRuntimeState.connectionState.value == TransportConnectionState.AUTH_EXPIRED) {
                        TelemetryRuntimeState.updateConnectionState(TransportConnectionState.IDLE)
                    }
                    changed = true
                }
            }

            if (config.favoriteTags != null) {
                prefs.setFavoriteTags(config.favoriteTags)
                changed = true
            }

            if (changed) {
                val syncedAt = if (config.updatedAtMs > 0L) config.updatedAtMs else System.currentTimeMillis()
                prefs.setCompanionSyncedAtMs(syncedAt)
                TelemetryControlTileService.requestUpdate(context)
            }
            return changed
        }
    }
}

/**
 * Background Wear OS `WearableListenerService` receiving `/pawsitive/config`, `/pawsitive/mood_ack`,
 * `/pawsitive/telemetry_relay_ack`, and node-reconnection triggers from the companion phone `App`.
 */
class PhoneCompanionListenerService : WearableListenerService() {

    private val listenerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val configs = mutableListOf<CompanionConfigPayload>()
        try {
            for (event in dataEvents) {
                if (event.type == DataEvent.TYPE_CHANGED &&
                    event.dataItem.uri.path == CompanionDataCodec.PATH_CONFIG
                ) {
                    val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
                    PhoneCompanionClient.extractConfigFromDataMap(dataMap)?.let { configs.add(it) }
                }
            }
        } finally {
            dataEvents.release()
        }

        for (config in configs) {
            PhoneCompanionClient.applyConfigPayload(applicationContext, config)
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        val raw = String(messageEvent.data, StandardCharsets.UTF_8)
        when (messageEvent.path) {
            CompanionDataCodec.PATH_CONFIG -> {
                val config = CompanionDataCodec.parseConfigJson(raw)
                if (config != null) {
                    PhoneCompanionClient.applyConfigPayload(applicationContext, config)
                }
            }
            CompanionDataCodec.PATH_MOOD_ACK -> {
                val ackId = CompanionDataCodec.parseMoodAckId(raw) ?: return
                listenerScope.launch {
                    val queue = PendingMoodQueue(applicationContext)
                    try {
                        queue.deleteByIds(listOf(ackId))
                    } finally {
                        try {
                            queue.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            CompanionDataCodec.PATH_TELEMETRY_RELAY_ACK -> {
                val ack = CompanionDataCodec.parseTelemetryRelayAck(raw) ?: return
                listenerScope.launch {
                    val bufferDb = TelemetryBufferDatabase(applicationContext)
                    try {
                        val remaining = bufferDb.deleteUpToMeasuredAt(ack.maxMeasuredAtMs)
                        TelemetryRuntimeState.updateBufferedCount(remaining)
                        TelemetryRuntimeState.markSent(System.currentTimeMillis())
                        TelemetryControlTileService.requestUpdate(applicationContext)
                    } finally {
                        try {
                            bufferDb.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    override fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
        if (capabilityInfo.nodes.isNotEmpty()) {
            listenerScope.launch {
                PhoneCompanionClient(applicationContext).flushPendingMoods()
            }
        }
    }

    override fun onDestroy() {
        listenerScope.cancel()
        super.onDestroy()
    }
}
