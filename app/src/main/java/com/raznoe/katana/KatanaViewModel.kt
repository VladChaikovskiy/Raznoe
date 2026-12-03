package com.raznoe.katana

import android.app.Application
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicInteger
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.raznoe.katana.model.FactoryPresets
import com.raznoe.katana.model.Patch
import com.raznoe.katana.model.PatchStore
import com.raznoe.katana.model.Track
import com.raznoe.katana.model.TrackStore
import com.raznoe.katana.model.TslImporter
import com.raznoe.katana.protocol.Gen3Sections
import com.raznoe.katana.protocol.KatanaParam
import com.raznoe.katana.protocol.KatanaParams
import com.raznoe.katana.protocol.KatanaSysEx
import com.raznoe.katana.protocol.ParamKind
import com.raznoe.katana.usb.KatanaController
import com.raznoe.katana.usb.UsbMidiConnection

/** Roland Corporation USB vendor id. */
const val ROLAND_VENDOR_ID = 0x0582

data class DeviceInfo(val device: UsbDevice, val label: String)

class KatanaViewModel(app: Application) : AndroidViewModel(app) {

    private val app = app
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as UsbManager
    private val patchStore = PatchStore(app)
    private val trackStore = TrackStore(app)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var connection: UsbMidiConnection? = null
    private var controller: KatanaController? = null

    // --- UI state ---------------------------------------------------------
    var status by mutableStateOf("Не подключено")
        private set
    var connected by mutableStateOf(false)
        private set
    var connectedLabel by mutableStateOf("")
        private set
    var identityInfo by mutableStateOf("")
        private set
    var currentChannel by mutableStateOf(0)
        private set
    var txCount by mutableStateOf(0)
        private set
    var rxCount by mutableStateOf(0)
        private set
    var noResponse by mutableStateOf(false)
        private set
    var gotData by mutableStateOf(false)
        private set

    val devices = mutableStateListOf<DeviceInfo>()
    val paramValues = mutableStateMapOf<String, Int>()
    // Diagnostic logs: plain, capped, thread-safe — NOT Compose state. Nothing
    // in the UI reads them, so per-packet snapshot writes were pure main-thread
    // load (the cause of "works then freezes"). appendLog/logAction never touch
    // the main thread now.
    private val log = ArrayDeque<String>()
    private val actionLog = ArrayDeque<String>()
    // TX/RX counters are hit on the USB threads for every packet; increment
    // lock-free and push to Compose state at most a few times/sec.
    private val txAtomic = AtomicInteger(0)
    private val rxAtomic = AtomicInteger(0)
    @Volatile private var countsPostScheduled = false
    val patches = mutableStateListOf<Patch>()
    /** Built-in presets still shown (the user can remove and restore them). */
    val factoryPatches = mutableStateListOf<Patch>()
    var hiddenFactoryCount by mutableStateOf(0)
        private set
    /** One-line result of the last preset action (import, add, delete). */
    var presetStatus by mutableStateOf("")
        private set

    // --- Jam player state -------------------------------------------------
    val tracks = mutableStateListOf<Track>()
    var currentTrack by mutableStateOf<Int?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var positionMs by mutableStateOf(0)
        private set
    var durationMs by mutableStateOf(0)
        private set
    var looping by mutableStateOf(false)
        private set
    var speed by mutableStateOf(1.0f)
        private set
    var mp3Volume by mutableStateOf(0.8f)
        private set
    var jamStatus by mutableStateOf("")
        private set
    var activePreset by mutableStateOf("")
        private set
    /** true => route MP3 to the amp's USB-audio out (mix with guitar in the combo). */
    var jamThroughAmp by mutableStateOf(true)
        private set
    /**
     * true => the Activity swallows hardware volume/media key events. Guards
     * against phantom key presses induced by ground-loop noise when an analog
     * AUX cable and USB are connected at the same time.
     */
    var lockHardwareKeys by mutableStateOf(false)
        private set
    private var player: MediaPlayer? = null

    fun setKeyLock(on: Boolean) { lockHardwareKeys = on }

    fun chooseJamOutput(throughAmp: Boolean) {
        jamThroughAmp = throughAmp
        // Re-apply routing live if a track is playing.
        player?.let { applyPreferredOutput(it) }
    }

    /** Names of the current audio output routes (for the UI/log). */
    fun audioOutputs(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return "?"
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .joinToString(", ") { audioTypeName(it.type) }
            .ifEmpty { "нет" }
    }

    /**
     * The amp's audio output as Android sees it: USB audio (amp in Generic USB
     * mode) or Bluetooth A2DP (BT-DUAL adaptor). In Vendor USB mode (power-on
     * with [BOOSTER], needed for MIDI) the amp needs BOSS's proprietary driver,
     * which Android does not have — so no USB-audio device appears and MP3 can
     * only reach the amp via Generic mode, BT-DUAL, or the AUX IN jack.
     */
    private fun ampOutput(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        } ?: outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
    }

    /** True if an amp audio route (USB or BT-DUAL) is available right now. */
    fun ampAudioAvailable(): Boolean = ampOutput() != null

    /** Force MP3 output to the amp's audio route when requested and available. */
    private fun applyPreferredOutput(mp: MediaPlayer) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val target = if (jamThroughAmp) ampOutput() else null
        runCatching { mp.setPreferredDevice(target) }
    }

    private fun audioTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB(комбик)"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "динамик"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "наушники"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
        else -> "тип$type"
    }
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private fun requestAudioFocus() {
        abandonAudioFocus() // release any previous request first
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setWillPauseWhenDucked(false)
                    .build()
                focusRequest = req
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN,
                )
            }
        }
    }

    private fun abandonAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION") audioManager.abandonAudioFocus(null)
            }
        }
        focusRequest = null
    }

    init {
        KatanaParams.ALL.forEach { paramValues[it.id] = it.default }
        refreshDevices()
        refreshPatches()
        tracks.addAll(trackStore.list())
    }

    // --- Device discovery / connection -----------------------------------
    fun refreshDevices() {
        devices.clear()
        usbManager.deviceList.values
            .filter { it.vendorId == ROLAND_VENDOR_ID }
            .forEach {
                devices.add(
                    DeviceInfo(
                        it,
                        "${it.productName ?: "Roland/BOSS"}  " +
                            "(VID %04X / PID %04X)".format(it.vendorId, it.productId),
                    ),
                )
            }
        if (devices.isEmpty()) {
            status = "Устройство Roland не найдено. Включи комбик, удерживая [BOOSTER], и подключи кабель."
        }
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    fun connect(device: UsbDevice) {
        disconnect()
        val conn = UsbMidiConnection(usbManager, device)
        val ctl = KatanaController(conn)
        ctl.onTraffic = { dir, sysex ->
            bumpCount(dir == "RX")
            appendLog("$dir  ${KatanaSysEx.toHex(sysex)}")
        }
        ctl.onIncoming = { incoming -> onMain { if (!gotData) gotData = true; applyIncoming(incoming) } }
        ctl.onInfo = { msg -> appendLog(msg) }
        ctl.onSelectors = { sel ->
            logAction("gen3sel", "Gen3 FX-BOX слоты: booster=${sel[0]} mod=${sel[1]} " +
                "fx=${sel[2]} delay=${sel[3]} reverb=${sel[4]}")
        }
        ctl.onIdentity = { bytes ->
            val hex = bytes.joinToString(" ") { "%02X".format(it) }
            onMain {
                identityInfo = hex
                appendLog("IDENTITY  $hex")
            }
        }

        conn.onDisconnect = {
            // Reader thread died (USB glitch/unplug). Tear the connection down
            // FULLY off the main thread, so we don't leave a half-dead pipe
            // (sender alive, reader dead, interface still claimed) that would
            // make the app look "stuck" and block a future reconnect.
            onMain {
                if (connection === conn) {
                    val dead = controller
                    controller = null; connection = null
                    connected = false
                    status = "Комбик отключён (проверь кабель)"
                    appendLog("— соединение потеряно —")
                    Thread { runCatching { dead?.shutdown() }; runCatching { conn.close() } }
                        .apply { isDaemon = true }.start()
                }
            }
        }
        val error = conn.open(onSysEx = { sysex -> ctl.handleInbound(sysex) })
        if (error != null) {
            status = "Не удалось подключиться: $error"
            connected = false
            return
        }
        connection = conn
        controller = ctl
        connected = true
        connectedLabel = device.productName ?: "BOSS Katana"
        status = "Подключено: $connectedLabel"
        txAtomic.set(0); rxAtomic.set(0); txCount = 0; rxCount = 0
        noResponse = false; gotData = false
        appendLog("— подключено (PID %04X) —".format(device.productId))
        appendLog("USB: ${conn.diagnostics}")
        appendLog("— рукопожатие + автоопределение диалекта —")
        ctl.begin()
        // After the handshake + model-id sweep, if we still have no real data
        // the amp is either not in USB-MIDI mode or needs a physical knob nudge.
        mainHandler.postDelayed({
            if (connected && !gotData) {
                noResponse = true
                appendLog(
                    "⚠ Нет данных от комбика. 1) Проверь, что он включён с зажатым [BOOSTER] " +
                        "(режим USB-MIDI). 2) Покрути любую ручку на самом комбике — приложение " +
                        "выучит правильный заголовок Gen 3 из его ответа.",
                )
            }
        }, 6000)
    }

    fun disconnect() {
        controller?.shutdown()
        controller = null
        connection?.close()
        connection = null
        if (connected) appendLog("— отключено —")
        connected = false
        connectedLabel = ""
        status = "Не подключено"
    }

    // --- Action log (what the user pressed, address used, sent or not) ----
    private var lastActionKey = ""

    private fun logAction(key: String, text: String) = synchronized(actionLog) {
        if (key.isNotEmpty() && key == lastActionKey && actionLog.isNotEmpty()) {
            actionLog[actionLog.size - 1] = text
        } else {
            actionLog.addLast(text)
            while (actionLog.size > 600) actionLog.removeFirst()
        }
        lastActionKey = key
    }

    private fun addrHex(a: IntArray) = a.joinToString(" ") { "%02X".format(it and 0xFF) }

    fun clearActionLog() = synchronized(actionLog) { actionLog.clear(); lastActionKey = "" }

    fun actionLogText(): String = buildString {
        append("Katana Ctl — журнал действий\n")
        append("Подключено: $connected ($connectedLabel)  ID: ${identityInfo.ifEmpty { "—" }}\n")
        append("Профиль: ${KatanaSysEx.generation}  заголовок ${KatanaSysEx.headerHex()}\n")
        append("TX=${txAtomic.get()} RX=${rxAtomic.get()}\n----\n")
        append(synchronized(actionLog) { actionLog.joinToString("\n") })
    }

    /** Push USB-thread packet counters to Compose state a few times/sec. */
    private fun bumpCount(rx: Boolean) {
        if (rx) rxAtomic.incrementAndGet() else txAtomic.incrementAndGet()
        if (!countsPostScheduled) {
            countsPostScheduled = true
            mainHandler.postDelayed({
                countsPostScheduled = false
                txCount = txAtomic.get(); rxCount = rxAtomic.get()
            }, 300)
        }
    }

    // --- Controls ---------------------------------------------------------
    fun setParam(param: KatanaParam, value: Int) {
        val stored = if (param.kind == ParamKind.ENUM) value else value.coerceIn(param.min, param.max)
        paramValues[param.id] = stored
        controller?.setParam(param, stored)
        val gen3 = KatanaSysEx.generation == KatanaSysEx.Gen.GEN3
        val valTxt = when (param.kind) {
            ParamKind.TOGGLE -> if (stored != 0) "ON" else "OFF"
            ParamKind.ENUM -> param.options.getOrElse(param.indexOfValue(stored)) { "$stored" }
            ParamKind.CONTINUOUS -> "$stored"
        }
        val ctl = controller
        val where = if (ctl == null) "(нет связи)"
        else "→ ${addrHex(ctl.resolveAddress(param))}${if (gen3) " G3" else ""}"
        logAction(param.id, "${param.category}/${param.label}: $valTxt  $where")
    }

    fun selectChannel(index: Int) {
        val (name, dataByte) = KatanaParams.CHANNELS.getOrElse(index) { return }
        currentChannel = index
        controller?.selectChannel(dataByte)
        logAction("channel", "Канал → $name  ${if (controller == null) "(нет связи)" else "→ 00 01 00 00"}")
    }

    fun readCurrentState() {
        controller?.readAll()
    }

    /** Experimental new-gen (Gen 3 / Katana:GO dialect) amp command from the console. */
    fun sendNewGenAmp(knob: Int, value: Int): String {
        val ctl = controller ?: return "Не подключено"
        val frame = KatanaSysEx.buildNewGenAmpSet(knob, value)
        ctl.sendSysEx(frame)
        return "→ ${KatanaSysEx.toHex(frame)}"
    }

    fun sendRawHex(hex: String): String {
        val ctl = controller ?: return "Не подключено"
        return try {
            val bytes = KatanaSysEx.fromHex(hex)
            if (bytes.isEmpty()) return "Нечего отправлять"
            ctl.sendSysEx(bytes)
            "Отправлено ${bytes.size} байт"
        } catch (e: Exception) {
            "Ошибка hex: ${e.message}"
        }
    }

    fun readBlockHex(addressHex: String, size: Int): String {
        val ctl = controller ?: return "Не подключено"
        return try {
            val addr = KatanaSysEx.fromHex(addressHex).map { it.toInt() and 0xFF }.toIntArray()
            if (addr.size != 4) return "Адрес должен быть из 4 байт"
            ctl.readBlock(addr, size)
            "Запрошено $size байт"
        } catch (e: Exception) {
            "Ошибка адреса: ${e.message}"
        }
    }

    /**
     * Fold an inbound DT1 (which may be a whole block from an RQ1 read or a
     * single-parameter knob echo) back onto our parameter values. For each
     * param whose address falls inside the reported block, pull its byte(s).
     */
    private fun applyIncoming(incoming: KatanaSysEx.Incoming) {
        val addr = incoming.address
        val data = incoming.data
        if (data.isEmpty()) return
        for (p in KatanaParams.ALL) {
            // Match against both the MkII and Gen 3 address of the parameter.
            for (pa in listOfNotNull(p.address, p.addrGen3)) {
                if (pa[0] != addr[0] || pa[1] != addr[1] || pa[2] != addr[2]) continue
                val offset = pa[3] - addr[3]
                if (offset < 0 || offset >= data.size) continue
                val v = if (p.word && offset + 1 < data.size) {
                    ((data[offset] and 0x7F) shl 7) or (data[offset + 1] and 0x7F)
                } else {
                    data[offset] and 0x7F
                }
                // Skip no-op writes: the amp echoes back every value we send, so
                // most inbound frames match what we already have — updating the
                // snapshot map anyway would trigger needless recomposition.
                if (paramValues[p.id] != v) paramValues[p.id] = v
            }
        }
    }

    // --- Patches (librarian) ---------------------------------------------
    fun refreshPatches() {
        patches.clear()
        patches.addAll(patchStore.list())
        val hidden = patchStore.hiddenFactory()
        factoryPatches.clear()
        factoryPatches.addAll(FactoryPresets.ALL.filterNot { it.name in hidden })
        hiddenFactoryCount = FactoryPresets.ALL.count { it.name in hidden }
    }

    /** Save the current tone as a new preset. Returns false if the name is taken. */
    fun capturePatch(name: String, overwrite: Boolean = false): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return false
        if (!overwrite && patchStore.exists(n)) {
            presetStatus = "Пресет «$n» уже есть — выбери другое имя"
            return false
        }
        val snapshot = KatanaParams.ALL.associate { it.id to (paramValues[it.id] ?: it.default) }
        patchStore.save(Patch(name = n, values = snapshot, note = "Сохранён с комбика"))
        refreshPatches()
        presetStatus = "Добавлен пресет «$n»"
        return true
    }

    /** Copy a built-in preset into "Мои" (so it survives and can be renamed). */
    fun copyToMine(patch: Patch) {
        var n = patch.name
        var i = 2
        while (patchStore.exists(n)) n = "${patch.name} ($i)".also { i++ }
        patchStore.save(patch.copy(name = n))
        refreshPatches()
        presetStatus = "«$n» добавлен в Мои пресеты"
    }

    fun applyPatch(patch: Patch) {
        val ctl = controller
        val gen3Amp = KatanaSysEx.generation == KatanaSysEx.Gen.GEN3
        // Exact path: a Gen 3 .tsl preset goes to the amp byte-for-byte, the
        // same data BOSS Tone Studio writes — no re-voicing, no rounding.
        if (TslImporter.isExactGen3(patch) && (gen3Amp || ctl == null)) {
            val plan = Gen3Sections.writePlan(patch.raw)
            if (ctl != null) plan.forEach { (addr, data) -> ctl.writeBlock(addr, data) }
            patch.values.forEach { (id, v) -> paramValues[id] = v }
            activePreset = patch.name
            val bytes = plan.sumOf { it.second.size }
            appendLog("— пресет '${patch.name}' записан 1:1 (${plan.size} блоков, $bytes байт) —")
            logAction("", "Пресет загружен точно (1:1): ${patch.name}  " +
                if (ctl == null) "(нет связи)" else "($bytes байт)")
            presetStatus = if (ctl == null) "Нет связи с комбиком" else "«${patch.name}» загружен 1:1"
            ctl?.readAll() // refresh selectors + UI from what the amp now holds
            return
        }
        if (patch.values.isEmpty()) {
            presetStatus = "«${patch.name}» — файл от старой Katana (MkI/MkII). Точно перенести его " +
                "на Gen 3 может только BOSS Tone Studio: открой .tsl там и запиши в канал."
            return
        }
        var sent = 0
        patch.values.forEach { (id, value) ->
            val param = KatanaParams.BY_ID[id] ?: return@forEach
            val stored = if (param.kind == ParamKind.ENUM) value else value.coerceIn(param.min, param.max)
            paramValues[param.id] = stored
            // Paced single-slot batch write — avoids flooding the amp's MIDI
            // buffer (which made only the first 1–2 presets land).
            ctl?.applyParam(param, stored)
            sent++
        }
        activePreset = patch.name
        presetStatus = if (ctl == null) "Нет связи с комбиком" else "«${patch.name}» загружен"
        appendLog("— применён пресет '${patch.name}' ($sent параметров) —")
        logAction("", "Пресет загружен: ${patch.name}  " +
            "${if (ctl == null) "(нет связи)" else "(отправлено $sent параметров)"}")
    }

    fun deletePatch(name: String) {
        patchStore.delete(name)
        if (activePreset == name) activePreset = ""
        refreshPatches()
        presetStatus = "Удалён «$name»"
    }

    fun hideFactory(name: String) {
        patchStore.hideFactory(name)
        refreshPatches()
        presetStatus = "Убран встроенный «$name» (можно вернуть внизу списка)"
    }

    fun restoreFactory() {
        patchStore.unhideAllFactory()
        refreshPatches()
        presetStatus = "Встроенные пресеты возвращены"
    }

    /** Import every preset from a BOSS .tsl liveset into "Мои пресеты". */
    fun importTsl(uri: Uri) {
        val text = runCatching {
            app.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()
        if (text == null) { presetStatus = "Не удалось открыть файл"; return }
        val res = runCatching { TslImporter.parse(text) }.getOrElse {
            presetStatus = "Ошибка чтения .tsl: ${it.message}"; return
        }
        var added = 0
        for (p in res.patches) {
            var n = p.name
            var i = 2
            while (patchStore.exists(n)) n = "${p.name} ($i)".also { i++ }
            patchStore.save(p.copy(name = n))
            added++
        }
        refreshPatches()
        presetStatus = buildString {
            append("Импортировано $added из «${res.liveset}». ")
            append(
                if (res.format == TslImporter.Format.GEN3) "Формат Gen 3 — грузятся 1:1."
                else "Файл от старой Katana (MkI/MkII): на Gen 3 точно перенесёт только BOSS Tone Studio."
            )
            if (res.skippedSections.isNotEmpty())
                append(" Неизвестные разделы пропущены: ${res.skippedSections.joinToString()}.")
        }
        appendLog("— импорт .tsl: $presetStatus —")
    }

    // --- Jam player (MP3 backing tracks) ---------------------------------
    fun addTrack(uri: Uri) = addTracks(listOf(uri))

    /** Add one or more tracks picked from the phone (duplicates are skipped). */
    fun addTracks(uris: List<Uri>) {
        var added = 0
        var dup = 0
        for (uri in uris) {
            runCatching {
                app.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val name = queryDisplayName(uri) ?: uri.lastPathSegment ?: "track"
            if (tracks.none { it.uri == uri.toString() }) {
                tracks.add(Track(uri.toString(), name)); added++
                logAction("", "Джем: добавлен трек «$name»")
            } else dup++
        }
        trackStore.saveAll(tracks.toList())
        jamStatus = buildString {
            if (added > 0) append("Добавлено треков: $added")
            if (dup > 0) append(if (isEmpty()) "Уже в списке: $dup" else ", уже были: $dup")
        }
    }

    /** Move a track one step up (-1) or down (+1) — handy for a set list. */
    fun moveTrack(index: Int, delta: Int) {
        val to = index + delta
        if (index !in tracks.indices || to !in tracks.indices) return
        val t = tracks.removeAt(index)
        tracks.add(to, t)
        currentTrack = when (currentTrack) {
            index -> to
            to -> index
            else -> currentTrack
        }
        trackStore.saveAll(tracks.toList())
    }

    fun clearTracks() {
        stopPlayback()
        tracks.clear()
        currentTrack = null
        trackStore.saveAll(emptyList())
        jamStatus = "Список треков очищен"
    }

    fun changeMp3Volume(v: Float) {
        mp3Volume = v.coerceIn(0f, 1f)
        runCatching { player?.setVolume(mp3Volume, mp3Volume) }
    }

    fun removeTrack(index: Int) {
        if (index !in tracks.indices) return
        val cur = currentTrack
        if (cur == index) stopPlayback()
        val name = tracks[index].name
        tracks.removeAt(index)
        trackStore.saveAll(tracks.toList())
        currentTrack = when {
            cur == null || cur == index -> null
            cur > index -> cur - 1
            else -> cur
        }
        jamStatus = "Удалён: $name"
    }

    fun playTrack(index: Int) {
        if (index !in tracks.indices) return
        releasePlayer()
        val t = tracks[index]
        // Note: don't use MediaPlayer().apply { } here — inside `apply` the
        // receiver is the MediaPlayer, whose read-only `isPlaying` would shadow
        // our own state property. Configure via an explicit local instead.
        val mp = MediaPlayer()
        mp.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        mp.setOnPreparedListener { p ->
            durationMs = p.duration
            p.isLooping = looping
            requestAudioFocus()
            applyPreferredOutput(p)
            runCatching { p.setVolume(mp3Volume, mp3Volume) }
            p.start()
            applySpeed(p) // after start() — setting speed pre-start throws on some devices
            isPlaying = true
            val amp = ampOutput()
            val out = when {
                jamThroughAmp && amp != null -> "комбик (${audioTypeName(amp.type)})"
                amp != null -> "динамик (комбик доступен — включи «через комбик»)"
                else -> "динамик · комбик не виден как аудио (нужен Generic-режим/BT-DUAL/AUX — см. «Как вывести звук в комбик»)"
            }
            jamStatus = "Играет: ${t.name} · $out"
            logAction("", "Джем: играет «${t.name}» (${durationMs / 1000}с, громкость ${(mp3Volume * 100).toInt()}%, выход: $out; все выходы: ${audioOutputs()})")
        }
        mp.setOnCompletionListener {
            if (!looping) { isPlaying = false; positionMs = durationMs; abandonAudioFocus() }
        }
        mp.setOnErrorListener { _, what, extra ->
            isPlaying = false
            jamStatus = "Ошибка воспроизведения ($what/$extra). Попробуй другой файл."
            logAction("", "Джем: ОШИБКА воспроизведения «${t.name}» (код $what/$extra)")
            releasePlayer(); abandonAudioFocus()
            true
        }
        player = mp
        currentTrack = index
        positionMs = 0
        jamStatus = "Загрузка: ${t.name}…"
        logAction("", "Джем: запуск «${t.name}»")
        runCatching {
            mp.setDataSource(app, Uri.parse(t.uri))
            mp.prepareAsync()
        }.onFailure {
            isPlaying = false
            jamStatus = "Не удалось открыть файл: ${it.message}"
            logAction("", "Джем: ошибка открытия «${t.name}»: ${it.message} " +
                "(возможно, потерян доступ к файлу — добавь его заново)")
        }
    }

    fun togglePlayPause() {
        val mp = player
        if (mp == null) { currentTrack?.let { playTrack(it) } ?: tracks.indices.firstOrNull()?.let { playTrack(it) }; return }
        // MediaPlayer throws IllegalStateException if called in a bad state.
        runCatching {
            if (mp.isPlaying) { mp.pause(); isPlaying = false } else { mp.start(); isPlaying = true }
        }
    }

    fun stopPlayback() {
        releasePlayer(); isPlaying = false; positionMs = 0; abandonAudioFocus()
    }

    fun seekTo(ms: Int) {
        runCatching { player?.seekTo(ms.coerceIn(0, durationMs)); positionMs = ms }
    }

    fun toggleLoop() {
        looping = !looping; runCatching { player?.isLooping = looping }
    }

    fun cycleSpeed() {
        speed = when (speed) { 1.0f -> 0.75f; 0.75f -> 0.5f; 0.5f -> 1.25f; else -> 1.0f }
        val mp = player ?: return
        runCatching { if (mp.isPlaying) applySpeed(mp) }
    }

    /** Called from the UI to refresh the seek position while playing. */
    fun refreshPosition() {
        runCatching { player?.let { if (it.isPlaying) positionMs = it.currentPosition } }
    }

    private fun applySpeed(mp: MediaPlayer) {
        runCatching { mp.playbackParams = mp.playbackParams.setSpeed(speed) }
    }

    private fun queryDisplayName(uri: Uri): String? =
        runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()

    private fun releasePlayer() {
        runCatching { player?.release() }
        player = null
    }

    // --- Log --------------------------------------------------------------
    fun clearLog() = synchronized(log) { log.clear() }

    /** Full log as shareable text (for sending diagnostics). */
    fun logText(): String = buildString {
        append("Katana Ctl — диагностика\n")
        append("Подключено: $connected  ($connectedLabel)\n")
        append("ID: ${identityInfo.ifEmpty { "—" }}\n")
        append("TX=${txAtomic.get()}  RX=${rxAtomic.get()}  noResponse=$noResponse\n")
        append("Профиль modelId=0x%02X\n".format(KatanaSysEx.modelId))
        append("----\n")
        append(synchronized(log) { log.joinToString("\n") })
    }

    // Off the main thread, cheap, capped — called for every USB packet.
    private fun appendLog(line: String) = synchronized(log) {
        log.addLast(line)
        while (log.size > MAX_LOG_LINES) log.removeFirst()
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    override fun onCleared() {
        releasePlayer()
        disconnect()
        super.onCleared()
    }

    companion object {
        private const val MAX_LOG_LINES = 400
    }
}
