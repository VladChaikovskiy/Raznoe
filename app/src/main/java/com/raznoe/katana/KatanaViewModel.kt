package com.raznoe.katana

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import com.raznoe.katana.usb.MidiLink
import com.raznoe.katana.ble.BleMidiScanner
import com.raznoe.katana.ble.BleMidiLink
import android.media.midi.MidiManager
import android.bluetooth.BluetoothDevice
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import com.raznoe.katana.audio.Jam
import com.raznoe.katana.audio.JamPlayer
import com.raznoe.katana.model.FactoryPresets
import com.raznoe.katana.model.MusicLibrary
import com.raznoe.katana.model.Patch
import com.raznoe.katana.model.PatchStore
import com.raznoe.katana.model.RawPatch
import com.raznoe.katana.model.RawPatchStore
import com.raznoe.katana.model.Track
import com.raznoe.katana.model.TrackStore
import com.raznoe.katana.model.TslImporter
import com.raznoe.katana.model.ToneSync
import com.raznoe.katana.model.Tracks
import com.raznoe.katana.protocol.KatanaParam
import com.raznoe.katana.protocol.KatanaParams
import com.raznoe.katana.protocol.KatanaSysEx
import com.raznoe.katana.protocol.ParamKind
import com.raznoe.katana.usb.KatanaController
import com.raznoe.katana.usb.UsbMidiConnection
import java.util.concurrent.atomic.AtomicInteger

/** Roland Corporation USB vendor id. */
const val ROLAND_VENDOR_ID = 0x0582

data class DeviceInfo(val device: UsbDevice, val label: String)

/** A block worth reading back from the amp on the diagnostics screen. */
data class DiagBlock(val label: String, val address: IntArray, val size: Int) {
    override fun equals(other: Any?) = other is DiagBlock && other.label == label
    override fun hashCode() = label.hashCode()
}

/**
 * The blocks that decide the tone, in both address spaces.
 *
 * Reading these back is how a wrong address gets found: turn a knob on the amp,
 * read again, see which byte moved. Both generations are listed because which
 * one an amp answers on is itself the question — if the MkII panel block comes
 * back with data, that is the space in use, whatever the profile says.
 */
val DIAG_BLOCKS = listOf(
    DiagBlock("MkII: панель+усилитель", intArrayOf(0x00, 0x00, 0x04, 0x00), 0x2A),
    DiagBlock("MkII: preamp-модель", intArrayOf(0x60, 0x00, 0x00, 0x50), 16),
    DiagBlock("MkII: бустер", intArrayOf(0x60, 0x00, 0x00, 0x30), 16),
    DiagBlock("MkII: шумодав", intArrayOf(0x60, 0x00, 0x06, 0x63), 4),
    DiagBlock("Gen3: усилитель", intArrayOf(0x20, 0x00, 0x06, 0x00), 16),
    DiagBlock("Gen3: вкл/выкл эффектов", intArrayOf(0x20, 0x00, 0x08, 0x00), 16),
    DiagBlock("Gen3: слоты FX-BOX", intArrayOf(0x20, 0x00, 0x04, 0x00), 8),
    DiagBlock("Gen3: шумодав", intArrayOf(0x20, 0x00, 0x58, 0x00), 4),
)

class KatanaViewModel(app: Application) : AndroidViewModel(app) {

    private val app = app
    // Nullable on purpose. This is a property initialiser, so it runs before
    // the init block and outside every guard there: a hard cast that failed
    // here would take the app down before it drew a single frame, with no
    // screen to explain why. And there is no reason to lose the app over it —
    // without USB the backing-track half still works perfectly.
    private val usbManager: UsbManager? =
        runCatching { app.getSystemService(Context.USB_SERVICE) as? UsbManager }.getOrNull()
    private val patchStore = PatchStore(app)
    private val trackStore = TrackStore(app)
    private val rawStore = RawPatchStore(app)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var connection: MidiLink? = null
    private var controller: KatanaController? = null

    /** Backing-track player. Application-scoped so playback outlives the UI. */
    val jam: JamPlayer = Jam.get(app)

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
    /** Name of the preset currently being written to the amp, if any. */
    var presetLoading by mutableStateOf<String?>(null)
        private set
    /** Result of the last preset load, for the Пресеты screen. */
    var presetStatus by mutableStateOf("")
        private set
    /** Stack trace of the last crash, so a field failure can be reported. */
    var lastCrash by mutableStateOf<String?>(null)
        private set

    /**
     * Startup steps that failed, if any.
     *
     * The app once would not open at all, and the reason was a single line of
     * setup throwing inside the constructor. Nothing about reading a saved
     * patch list or scanning the music library is worth losing the whole app
     * over, so every startup step is now independent: one can fail, the rest
     * still run, and what failed is shown on the Патч screen instead of taking
     * the process down.
     */
    var startupError by mutableStateOf<String?>(null)
        private set

    val devices = mutableStateListOf<DeviceInfo>()
    /** BT-DUAL / BLE-MIDI devices found by the last Bluetooth search. */
    val bleDevices = mutableStateListOf<BleMidiScanner.Found>()
    var bleScanning by mutableStateOf(false)
        private set
    /** "USB" or "Bluetooth" while connected: which pipe carries the control. */
    var linkKind by mutableStateOf("")
        private set
    val paramValues = mutableStateMapOf<String, Int>()
    // Diagnostic logs: plain, capped, thread-safe — NOT Compose state. Nothing
    // in the UI reads them, so per-packet snapshot writes were pure main-thread
    // load (the cause of "works then freezes"). appendLog/logAction never touch
    // the main thread now.
    private val log = ArrayDeque<String>()
    private val actionLog = ArrayDeque<String>()
    private var lastActionKey = ""
    // TX/RX counters are hit on the USB threads for every packet; increment
    // lock-free and push to Compose state at most a few times/sec.
    private val txAtomic = AtomicInteger(0)
    private val rxAtomic = AtomicInteger(0)
    @Volatile private var countsPostScheduled = false
    val patches = mutableStateListOf<Patch>()
    // Above init for the same reason as rawPatches: refreshPatches() fills it.
    /** Built-in presets still shown; the user can remove and restore them. */
    val factoryPatches = mutableStateListOf<Patch>()
    var hiddenFactoryCount by mutableStateOf(0)
        private set

    // Raw tones captured from the amp (see the capture section further down).
    // Declared HERE, above the init block, and not next to the code that uses
    // it: `init` calls refreshRawPatches(), and a property declared below the
    // init block has not been assigned yet when that runs. This one was
    // declared 500 lines lower, so every launch threw a NullPointerException
    // inside the constructor and the app never drew a frame.
    // tools/check-init-order.py now fails the build on that mistake.
    val rawPatches = mutableStateListOf<RawPatch>()

    // --- Jam player state -------------------------------------------------
    /** What the Jam tab shows: the phone's library plus hand-picked files. */
    val tracks = mutableStateListOf<Track>()
    /** Phone-library tracks removed from the list (rebuildTrackList, called from init, sets it). */
    var hiddenTrackCount by mutableStateOf(0)
        private set

    /** Hand-picked files (persisted); library tracks are re-found on each scan. */
    private val pickedTracks = mutableListOf<Track>()
    private var libraryTracks: List<Track> = emptyList()

    /** True once the user has granted access to the phone's music. */
    var musicAccess by mutableStateOf(false)
        private set
    var libraryStatus by mutableStateOf("")
        private set
    var scanningLibrary by mutableStateOf(false)
        private set

    var activePreset by mutableStateOf("")
        private set

    // --- What a preset is allowed to write -------------------------------
    // The preset values are provably right; whether they LAND right depends on
    // the Gen 3 address map, which is only partly confirmed. Splitting the
    // write by section turns "the presets ruin the tone" into a question that
    // can be answered by ear in one tap: switch the amp block off, load a
    // preset, and if the tone is sane then the fault is in the amp addresses,
    // not in the preset.
    var writeAmpBlock by mutableStateOf(true)
        private set
    var writeEffects by mutableStateOf(true)
        private set
    var writeGate by mutableStateOf(true)
        private set

    // Not setWriteX: a `var writeX` already occupies that JVM signature.
    fun allowAmpBlock(on: Boolean) { writeAmpBlock = on }
    fun allowEffects(on: Boolean) { writeEffects = on }
    fun allowGate(on: Boolean) { writeGate = on }

    /** Which sections of a patch may be sent, per the switches above. */
    private fun allowedForPreset(param: KatanaParam): Boolean = when (param.category) {
        KatanaParams.AMP_SECTION -> writeAmpBlock
        KatanaParams.NS_SECTION -> writeGate
        else -> writeEffects
    }
    /**
     * true => the Activity swallows hardware volume/media key events. Guards
     * against phantom key presses induced by ground-loop noise when an analog
     * AUX cable and USB are connected at the same time.
     */
    var lockHardwareKeys by mutableStateOf(false)
        private set

    fun setKeyLock(on: Boolean) { lockHardwareKeys = on }

    init {
        step("параметры") { KatanaParams.ALL.forEach { paramValues[it.id] = KatanaParams.neutral(it) } }
        step("поиск комбика") { refreshDevices() }
        step("сохранённые патчи") { refreshPatches() }
        step("снятые тоны") { refreshRawPatches() }
        step("список треков") {
            pickedTracks.addAll(trackStore.list().filterNot { it.fromLibrary })
            rebuildTrackList()
        }
        step("плеер") {
            jam.onLog = { line -> logAction("", line) }
            // Pressing play with nothing loaded starts the first track rather
            // than asking the user to go and pick one.
            jam.onPlayWithNothingLoaded = { tracks.firstOrNull()?.let { playTrack(it) } }
        }
        step("отчёт о падении") { lastCrash = KatanaApplication.lastCrash(app) }
        // Pull the phone's music in straight away when access is already
        // granted, so the Jam tab is populated before it is even opened.
        step("медиатека") { scanLibrary(hasMusicPermission()) }
    }

    /**
     * Run one startup step, and keep going if it fails.
     *
     * See [startupError]. Nothing here is allowed to throw out of the
     * constructor, because that is a crash before the first frame — the app
     * simply does not open, with no screen to say why.
     */
    private fun step(name: String, body: () -> Unit) {
        runCatching(body).onFailure { e ->
            Log.e(TAG, "startup step '$name' failed", e)
            val line = "$name — ${e.javaClass.simpleName}: ${e.message ?: "нет описания"}"
            startupError = startupError?.let { "$it\n$line" } ?: line
        }
    }

    fun hasMusicPermission(): Boolean = runCatching {
        ContextCompat.checkSelfPermission(app, MusicLibrary.permission()) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun dismissStartupError() { startupError = null }

    fun dismissCrashReport() {
        KatanaApplication.clearCrash(app)
        lastCrash = null
    }

    // --- Device discovery / connection -----------------------------------
    fun refreshDevices() {
        devices.clear()
        val found = runCatching { usbManager?.deviceList?.values?.toList() }
            .getOrNull().orEmpty()
        found.filter { it.vendorId == ROLAND_VENDOR_ID }
            .forEach {
                devices.add(
                    DeviceInfo(
                        it,
                        "${it.productName ?: "Roland/BOSS"}  " +
                            "(VID %04X / PID %04X)".format(it.vendorId, it.productId),
                    ),
                )
            }
        if (usbManager == null) {
            status = "Этот телефон не даёт приложению доступ к USB. Джем и пресеты-каналы работают."
        } else if (devices.isEmpty() && !connected) {
            status = "Устройство Roland не найдено. Включи комбик, удерживая [BOOSTER], и подключи кабель."
        }
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager?.hasPermission(device) == true

    // --- Auto-reconnect ---------------------------------------------------
    // A USB-C phone connector under a guitar cable's worth of tugging drops the
    // link regularly, and the app used to just sit there saying "отключён"
    // until you noticed and re-tapped Подключить. Now it comes back by itself.
    private var lastDevice: UsbDevice? = null
    private var autoReconnect = true
    private var reconnectAttempts = 0
    private val reconnectRunnable = Runnable { attemptReconnect() }
    private val noResponseRunnable = Runnable {
        if (connected && !gotData) {
            noResponse = true
            appendLog(
                "⚠ Нет данных от комбика. 1) Проверь, что он включён с зажатым [BOOSTER] " +
                    "(режим USB-MIDI). 2) Покрути любую ручку на самом комбике — приложение " +
                    "выучит правильный заголовок Gen 3 из его ответа.",
            )
        }
    }

    fun connect(device: UsbDevice) {
        val usb = usbManager ?: run {
            status = "Этот телефон не даёт приложению доступ к USB — подключиться нельзя."
            return
        }
        // Control already runs over Bluetooth: the cable is the sound card
        // (amp switched on with [MOD]) and must not knock that link down.
        if (connected && linkKind == "Bluetooth") {
            appendLog("— USB-кабель подключён: по нему идёт звук, управление остаётся по Bluetooth —")
            return
        }
        teardown()
        autoReconnect = true
        lastDevice = device
        val conn = UsbMidiConnection(usb, device)
        val ctl = newController(conn) { scheduleReconnect() }
        val error = conn.open(onSysEx = { sysex -> ctl.handleInbound(sysex) })
        if (error != null) {
            status = "Не удалось подключиться: $error Если комбик включён с [MOD] (музыка по " +
                "USB), управление — через «Bluetooth (BT-DUAL)»."
            connected = false
            scheduleReconnect()
            return
        }
        appendLog("USB: ${conn.diagnostics}")
        onLinkUp(conn, ctl, "USB", device.productName ?: "BOSS Katana")
        appendLog("— подключено (PID %04X) —".format(device.productId))
    }

    /** A controller wired to the shared callbacks; [onLost] runs if the link dies. */
    private fun newController(link: MidiLink, onLost: () -> Unit): KatanaController {
        val ctl = KatanaController(link)
        ctl.onTraffic = { dir, sysex ->
            bumpCount(dir == "RX")
            appendLog("$dir  ${KatanaSysEx.toHex(sysex)}")
        }
        ctl.onIncoming = { incoming ->
            onMain {
                if (!gotData) { gotData = true; reconnectAttempts = 0 }
                applyIncoming(incoming)
            }
        }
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
        link.onDisconnect = {
            // Tear the link down FULLY off the main thread, so a half-dead pipe
            // never blocks a reconnect.
            onMain {
                if (connection === link) {
                    val dead = controller
                    controller = null; connection = null
                    connected = false
                    linkKind = ""
                    if (capturing) finishCapture()
                    if (verifying) { verifying = false; mainHandler.removeCallbacks(verifyRunnable) }
                    status = "Комбик отключён (проверь кабель / Bluetooth)"
                    appendLog("— соединение потеряно —")
                    Thread { runCatching { dead?.shutdown() }; runCatching { link.close() } }
                        .apply { isDaemon = true }.start()
                    onLost()
                }
            }
        }
        return ctl
    }

    private fun onLinkUp(link: MidiLink, ctl: KatanaController, kind: String, label: String) {
        forgetAmpState()
        connection = link
        controller = ctl
        connected = true
        linkKind = kind
        connectedLabel = "$label · $kind"
        status = "Подключено: $connectedLabel"
        txAtomic.set(0); rxAtomic.set(0); txCount = 0; rxCount = 0
        noResponse = false; gotData = false
        appendLog("— рукопожатие + автоопределение диалекта —")
        ctl.begin()
        mainHandler.removeCallbacks(noResponseRunnable)
        mainHandler.postDelayed(noResponseRunnable, NO_RESPONSE_MS)
    }

    // --- Bluetooth (BT-DUAL) control -------------------------------------
    // With the amp switched on holding [MOD], its USB port is a sound card
    // for the phone, so the cable carries the music, and presets/channels go
    // over Bluetooth instead.
    private val bleScanner: BleMidiScanner? = runCatching { BleMidiScanner(app) }.getOrNull()
    private val midiManager: MidiManager? =
        runCatching { app.getSystemService(Context.MIDI_SERVICE) as? MidiManager }.getOrNull()
    private var lastBle: BluetoothDevice? = null
    private var bleRetries = 0
    private val bleStopRunnable = Runnable { stopBleScan() }
    private val bleRetryRunnable = Runnable { lastBle?.let { connectBluetooth(it, retry = true) } }

    fun startBleScan() {
        val sc = bleScanner
        if (sc == null || !sc.available || midiManager == null) {
            status = "На этом телефоне нет Bluetooth-MIDI"
            return
        }
        if (!sc.enabled) { status = "Включи Bluetooth на телефоне"; return }
        bleDevices.clear()
        val err = sc.start { f ->
            onMain {
                if (bleDevices.none { it.device.address == f.device.address }) bleDevices.add(f)
            }
        }
        if (err != null) { status = "Поиск Bluetooth: $err"; return }
        bleScanning = true
        status = "Ищу BT-DUAL… (закрой BOSS Tone Studio)"
        mainHandler.removeCallbacks(bleStopRunnable)
        mainHandler.postDelayed(bleStopRunnable, BLE_SCAN_MS)
    }

    fun stopBleScan() {
        mainHandler.removeCallbacks(bleStopRunnable)
        bleScanner?.stop()
        bleScanning = false
        if (!connected) status = if (bleDevices.isEmpty())
            "BT-DUAL не найден. Он вставлен и горит? BOSS Tone Studio закрыт?" else "Выбери устройство"
    }

    fun connectBluetooth(device: BluetoothDevice, retry: Boolean = false) {
        val mm = midiManager ?: run { status = "На этом телефоне нет MIDI-сервиса"; return }
        stopBleScan()
        if (!retry) bleRetries = 0
        // Bluetooth takes over control; stop the USB side from fighting it.
        autoReconnect = false
        mainHandler.removeCallbacks(reconnectRunnable)
        teardown()
        lastBle = device
        status = "Подключаюсь по Bluetooth…"
        val opened = runCatching {
            mm.openBluetoothDevice(device, { midi ->
                if (midi == null) {
                    status = "BT-DUAL не ответил по MIDI. Закрой BOSS Tone Studio и попробуй ещё раз."
                    scheduleBleRetry()
                    return@openBluetoothDevice
                }
                val (link, err) = BleMidiLink.from(mm, midi, mainHandler)
                if (link == null) {
                    status = "Не удалось подключиться: $err"
                    return@openBluetoothDevice
                }
                val ctl = newController(link) { scheduleBleRetry() }
                link.start { sysex -> ctl.handleInbound(sysex) }
                bleRetries = 0
                val name = runCatching { device.name }.getOrNull() ?: "BT-DUAL"
                onLinkUp(link, ctl, "Bluetooth", name)
                startHeartbeat()
                appendLog("— подключено по Bluetooth: $name —")
            }, mainHandler)
        }
        if (opened.isFailure) {
            status = "Нет разрешения на Bluetooth — разреши «Устройства поблизости»"
        }
    }

    private fun scheduleBleRetry() {
        // Bluetooth comes back on its own far more often than a cable does,
        // so keep trying for as long as the user has not pressed Отключить.
        if (lastBle == null) return
        bleRetries++
        val delay = (BLE_RETRY_STEP_MS * bleRetries).coerceAtMost(BLE_RETRY_MAX_MS)
        status = "Bluetooth: переподключение через ${delay / 1000} с (попытка $bleRetries)…"
        mainHandler.removeCallbacks(bleRetryRunnable)
        mainHandler.postDelayed(bleRetryRunnable, delay)
    }

    // --- Bluetooth heartbeat -------------------------------------------------
    // A Bluetooth link can die silently: Android still calls it connected,
    // writes still "succeed", and nothing comes back. Every few seconds of
    // quiet we ask the amp for one byte; if it stays silent too long the link
    // is dropped and rebuilt instead of leaving a dead connection on stage.
    @Volatile private var lastRxAt = 0L
    private val heartbeatRunnable = Runnable { heartbeat() }

    private fun startHeartbeat() {
        lastRxAt = SystemClock.uptimeMillis()
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_MS)
    }

    private fun heartbeat() {
        val ctl = controller
        val link = connection
        if (ctl == null || link == null || linkKind != "Bluetooth") return
        val quiet = SystemClock.uptimeMillis() - lastRxAt
        if (quiet >= HEARTBEAT_DEAD_MS && !capturing) {
            appendLog("— Bluetooth молчит ${quiet / 1000} с: переподключаюсь —")
            link.onDisconnect?.invoke()
            return
        }
        if (quiet >= HEARTBEAT_MS) ctl.readBlock(KatanaParams.HEARTBEAT_ADDR, 1)
        mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_MS)
    }

    private fun scheduleReconnect() {
        if (!autoReconnect) return
        if (lastDevice == null) return
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            status = "Связь потеряна. Проверь кабель и нажми «Обновить список»."
            return
        }
        reconnectAttempts++
        val delay = RECONNECT_STEP_MS * reconnectAttempts
        status = "Переподключение через ${delay / 1000} с (попытка $reconnectAttempts)…"
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delay)
    }

    private fun attemptReconnect() {
        if (!autoReconnect || connected) return
        val wanted = lastDevice ?: return
        refreshDevices()
        // Re-plugging gives the amp a new UsbDevice instance, so match on the
        // stable device name rather than on object identity.
        val fresh = devices.firstOrNull { it.device.deviceName == wanted.deviceName }?.device
        when {
            fresh == null -> scheduleReconnect()
            !hasPermission(fresh) -> {
                status = "Комбик найден, но нужно разрешение USB — нажми «Подключить»."
                appendLog("— переподключение: нет разрешения USB —")
            }
            else -> {
                appendLog("— автопереподключение (попытка $reconnectAttempts) —")
                connect(fresh)
            }
        }
    }

    /** User-initiated disconnect: stop trying to come back. */
    fun disconnect() {
        autoReconnect = false
        reconnectAttempts = 0
        mainHandler.removeCallbacks(reconnectRunnable)
        lastBle = null
        mainHandler.removeCallbacks(bleRetryRunnable)
        mainHandler.removeCallbacks(heartbeatRunnable)
        val was = connected
        teardown()
        if (was) appendLog("— отключено —")
        status = "Не подключено"
    }

    /** Close the link without touching the auto-reconnect decision. */
    private fun teardown() {
        mainHandler.removeCallbacks(noResponseRunnable)
        controller?.shutdown()
        controller = null
        connection?.close()
        connection = null
        connected = false
        connectedLabel = ""
        linkKind = ""
    }

    // --- Action log (what the user pressed, address used, sent or not) ----
    // lastActionKey lives with the other log state above the init block.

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
        append("$APP_NAME — журнал действий\n")
        append("Подключено: $connected ($connectedLabel)  ID: ${identityInfo.ifEmpty { "—" }}\n")
        append("Профиль: ${KatanaSysEx.generation}  заголовок ${KatanaSysEx.headerHex()}\n")
        append("TX=${txAtomic.get()} RX=${rxAtomic.get()}\n----\n")
        append(synchronized(actionLog) { actionLog.joinToString("\n") })
    }

    /** Push USB-thread packet counters to Compose state a few times/sec. */
    private fun bumpCount(rx: Boolean) {
        if (rx) { rxAtomic.incrementAndGet(); lastRxAt = SystemClock.uptimeMillis() }
        else txAtomic.incrementAndGet()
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
        val stored = KatanaParams.sanitize(param, value)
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
        forgetAmpState() // the amp now plays that channel's own patch
        activePreset = ""
        controller?.selectChannel(dataByte)
        logAction("channel", "Канал → $name  ${if (controller == null) "(нет связи)" else "→ 00 01 00 00"}")
    }

    fun readCurrentState() {
        controller?.readAll()
    }

    /** Current dialect, for the diagnostics screen. */
    val profileLabel: String
        get() = "${KatanaSysEx.generation}  ${KatanaSysEx.headerHex()}"

    /**
     * Which amp-type field the amp turned out to expose. The two use
     * incompatible codes, so this decides what a character selection sends.
     */
    val ampTypeSpaceLabel: String
        get() = if (controller?.ampTypeIsPreampSpace == true) {
            "расширенное (28 моделей GT-100)"
        } else {
            "панельное (5 характеров)"
        }

    /** Pick the dialect by hand when auto-detection did not fire. */
    fun forceProfile(gen: KatanaSysEx.Gen) {
        KatanaSysEx.forceGeneration(gen)
        appendLog("— профиль вручную: $gen ${KatanaSysEx.headerHex()} —")
        logAction("", "Профиль вручную: $gen (${KatanaSysEx.headerHex()})")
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

    // --- Diagnostics: raw blocks the amp reported ------------------------
    /**
     * Every block of bytes the amp has reported, keyed by the address it came
     * from. This is the raw truth about the Gen 3 address map, which is still
     * partly guessed: the presets can be perfect and still land wrong if a
     * value goes to the wrong address, and reading the amp back is the only way
     * to tell the two apart.
     */
    val blocks = mutableStateMapOf<String, List<Int>>()
    private var blockSnapshot: Map<String, List<Int>> = emptyMap()
    var diffReport by mutableStateOf("")
        private set

    /** Remember the current bytes, so a physical knob turn can be spotted. */
    fun snapshotBlocks() {
        blockSnapshot = blocks.mapValues { it.value.toList() }
        diffReport = "Снимок сделан (${blockSnapshot.size} блоков). Теперь покрути " +
            "ручку на самом комбике, нажми «Прочитать» и потом «Сравнить»."
    }

    /** Report every byte that changed since [snapshotBlocks], with its address. */
    fun compareBlocks() {
        if (blockSnapshot.isEmpty()) {
            diffReport = "Сначала нажми «Снимок»."
            return
        }
        val report = StringBuilder()
        for ((key, after) in blocks.entries.sortedBy { it.key }) {
            val before = blockSnapshot[key] ?: continue
            for (i in after.indices) {
                val old = before.getOrNull(i) ?: continue
                if (old == after[i]) continue
                val base = runCatching { KatanaSysEx.fromHex(key).map { it.toInt() and 0xFF }.toIntArray() }
                    .getOrNull() ?: continue
                if (base.size != 4) continue
                val full = addrHex(KatanaSysEx.addrPlus(base, i))
                report.append("$full : $old → ${after[i]}   (блок $key, байт +$i)\n")
            }
        }
        diffReport = if (report.isEmpty()) {
            "Изменений нет. Покрути ручку на комбике и нажми «Прочитать», потом «Сравнить»."
        } else {
            "Изменились байты:\n$report"
        }
    }

    fun readNamedBlock(block: DiagBlock) {
        val ctl = controller
        if (ctl == null) { diffReport = "Нет связи с комбиком"; return }
        ctl.readBlock(block.address, block.size)
        diffReport = "Запрошен ${block.label} (${addrHex(block.address)}, ${block.size} байт)"
    }

    /**
     * Write an amp-type value directly, bypassing the preset machinery, so the
     * mapping between our list and what the amp actually does can be heard one
     * index at a time.
     */
    fun sendAmpTypeRaw(index: Int): String {
        val ctl = controller ?: return "Нет связи"
        ctl.setParam(KatanaParams.AMP_TYPE, index)
        return "Отправлен тип $index → ${addrHex(ctl.resolveAddress(KatanaParams.AMP_TYPE))}"
    }

    fun diagnosticsText(): String = buildString {
        append("$APP_NAME — диагностика адресов\n")
        append("Профиль: ${KatanaSysEx.generation}  заголовок ${KatanaSysEx.headerHex()}\n")
        append("ID: ${identityInfo.ifEmpty { "—" }}  TX=${txAtomic.get()} RX=${rxAtomic.get()}\n")
        append("Блоков получено: ${blocks.size}\n----\n")
        for ((key, bytes) in blocks.entries.sortedBy { it.key }) {
            append("$key : ${bytes.joinToString(" ") { "%02X".format(it) }}\n")
            append("          дес: ${bytes.joinToString(" ")}\n")
        }
        if (diffReport.isNotEmpty()) append("----\n$diffReport\n")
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
        if (learningVolume) noteLearn(addr, data.map { it and 0x7F })
        val liveArea = addr[0] == 0x20 && addr[1] in 0x00..0x01
        if (liveArea) {
            val base = RawPatch.flat(addr[0], addr[1], addr[2], addr[3])
            data.forEachIndexed { i, b -> knownAmp[base + i] = b and 0x7F }
        }
        if (capturing && liveArea) {
            // During a capture the replies go into the byte image, not the
            // diagnostics map (a thousand state updates would just churn the UI).
            val base = RawPatch.flat(addr[0], addr[1], addr[2], addr[3])
            data.forEachIndexed { i, b -> captureImage[base + i] = b and 0x7F }
            captureLastRxAt = SystemClock.uptimeMillis()
        } else if (verifying && liveArea) {
            val base = RawPatch.flat(addr[0], addr[1], addr[2], addr[3])
            data.forEachIndexed { i, b -> verifyImage[base + i] = b and 0x7F }
            verifyLastRxAt = SystemClock.uptimeMillis()
        } else {
            blocks[addrHex(addr)] = data.map { it and 0x7F }
        }
        val ctl = controller
        for (p in KatanaParams.ALL) {
            // Match against the MkII and Gen 3 address of the parameter — and,
            // for a Gen 3 effect that can sit in one of three slots, the slot it
            // is in right now. Without that last one, effect values (Direct
            // Mix, Level…) were never read back from the amp at all, so saving
            // the current tone stored 0 for them and the saved preset was mute.
            val slotAddr = if (p.gen3Slots != null && ctl != null && ctl.selectorsKnown &&
                KatanaSysEx.generation == KatanaSysEx.Gen.GEN3) ctl.resolveAddress(p) else null
            for (pa in listOfNotNull(p.address, p.addrGen3, slotAddr)) {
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

    /** True if a preset with this name is already in "Мои пресеты". */
    fun isInMine(name: String): Boolean = patches.any { it.name == name } || rawPatches.any { it.name == name }

    /** Put a built-in preset into "Мои пресеты" on the home page. */
    fun addFactoryToMine(p: Patch) {
        if (isInMine(p.name)) return
        patchStore.save(p)
        refreshPatches()
        captureStatus = "Добавлен «${p.name}»"
    }

    /** Take it back off the home page (the built-in original stays). */
    fun removeFromMine(name: String) {
        patchStore.delete(name)
        if (activePreset == name) activePreset = ""
        refreshPatches()
        captureStatus = "Убран «$name» из моих пресетов"
    }

    fun hideFactory(name: String) {
        patchStore.hideFactory(name)
        if (activePreset == name) activePreset = ""
        refreshPatches()
        presetStatus = "Убран «$name» — вернуть можно кнопкой внизу списка"
    }

    fun restoreFactory() {
        patchStore.unhideAllFactory()
        refreshPatches()
        presetStatus = "Встроенные пресеты возвращены"
    }

    /**
     * "Сохранить текущий тон". On a Gen 3 that is connected this is the full
     * byte-for-byte capture, the only save that is guaranteed to sound the
     * same; otherwise a snapshot of the known parameters.
     */
    fun saveCurrentTone(name: String) {
        if (controller != null) {
            captureFromAmp(name)
        } else {
            capturePatch(name)
            captureStatus = "Сохранено в «Мои пресеты»: «${name.trim()}»"
        }
    }

    fun capturePatch(name: String) {
        val snapshot = KatanaParams.ALL.associate { it.id to (paramValues[it.id] ?: KatanaParams.neutral(it)) }
        patchStore.save(Patch(name = name, values = snapshot))
        refreshPatches()
    }

    /**
     * Load a patch: knobs and types first, on/off switches last, as one atomic
     * batch (see [KatanaController.applyPreset]). The whole parameter set is
     * always sent — a patch never inherits anything from the previous tone.
     */
    fun applyPatch(patch: Patch) {
        val entries = FactoryPresets.loadOrder(patch.values).filter { allowedForPreset(it.first) }
        if (entries.isEmpty()) {
            presetStatus = "Нечего отправлять: все разделы выключены"
            return
        }
        // Reflect it locally first so the UI is right even with no cable.
        entries.forEach { (p, v) -> paramValues[p.id] = v }
        activePreset = patch.name
        val ctl = controller
        val skipped = KatanaParams.ALL.size - entries.size
        if (ctl == null) {
            presetStatus = "«${patch.name}»: нет связи — значения только в приложении"
            logAction("", "Пресет '${patch.name}': нет связи (${entries.size} параметров локально)")
            return
        }
        presetLoading = patch.name
        presetStatus = "Загружаю «${patch.name}»…"
        appendLog("— применяю пресет '${patch.name}' (${entries.size} параметров) —")
        val vol = patch.values["volume"]
        forgetAmpState() // a parameter preset changes bytes we do not track one by one
        ctl.applyPreset(entries) { sent, total ->
            // A learned volume address may differ from the map's; send there too.
            if (vol != null && learnedVolume != null) onMain { sendVolume(vol.coerceIn(0, 100)) }
            onMain {
                presetLoading = null
                presetStatus = if (sent == total) {
                    "Загружен: «${patch.name}» ($sent сообщений)"
                } else {
                    "«${patch.name}» прерван на $sent из $total — загрузи ещё раз"
                }
                logAction("", "Пресет '${patch.name}': отправлено $sent из $total сообщений" +
                    if (skipped > 0) " (пропущено параметров: $skipped)" else "")
            }
        }
    }

    /**
     * Keep the tone as it stands right now under a name based on [presetName].
     *
     * The per-preset knobs edit the live tone, which lasts until the next
     * preset load; this is how a fix that worked survives. Returns the name it
     * was saved under.
     */
    fun saveTunedPreset(presetName: String): String {
        val base = presetName.removePrefix("★ ").trim().ifBlank { "Мой тон" }
        var name = "$base (мой)"
        var n = 2
        while (patches.any { it.name == name }) {
            name = "$base (мой $n)"
            n++
        }
        capturePatch(name)
        logAction("", "Сохранён свой вариант пресета: «$name»")
        return name
    }

    fun deletePatch(name: String) {
        patchStore.delete(name)
        refreshPatches()
    }

    // --- Raw tones captured from the amp ---------------------------------
    // The one way to get a tone back exactly as it sounded without knowing
    // what each address means: read the amp's live area, keep the bytes, write
    // the same bytes to the same addresses later. Our labels for those bytes
    // can be wrong and the recall is still faithful.
    // (`rawPatches` itself is declared up with the other state, above `init`.)
    var capturing by mutableStateOf(false)
        private set
    var captureStatus by mutableStateOf("")
        private set

    private val captureRunnable = Runnable { checkCapture() }
    private var captureName = ""
    /** Bytes the amp reported during a capture: flat address -> value. */
    private val captureImage = HashMap<Int, Int>()
    /** 1 = main scan, 2 = retry/complete pass. */
    private var capturePhase = 0
    private var captureAllSent = false
    private var captureStartedAt = 0L
    private var captureLastRxAt = 0L

    fun refreshRawPatches() {
        rawPatches.clear()
        rawPatches.addAll(rawStore.list())
    }

    /**
     * Read the amp's live area and store it under [name].
     *
     * The read is a burst of requests whose replies arrive over the next
     * second or two, so the capture is taken on a timer once they have landed.
     */
    fun captureFromAmp(name: String) {
        val ctl = controller
        if (ctl == null) {
            captureStatus = "Нет связи с комбиком"
            return
        }
        if (capturing) return
        if (verifying) {
            captureStatus = "Подожди, идёт проверка тона"
            return
        }
        captureName = name.trim().ifBlank { "Тон с комбика" }
        capturing = true
        captureStatus = "Читаю весь патч комбика… около 30 секунд, не трогай ручки"
        captureImage.clear()
        captureAllSent = false
        captureStartedAt = SystemClock.uptimeMillis()
        captureLastRxAt = captureStartedAt
        capturePhase = 1
        ctl.readRanges(KatanaParams.GEN3_CAPTURE_SCAN + ToneSync.GEN3_PROBE_HIGH, captureSettle()) {
            onMain { captureAllSent = true }
        }
        mainHandler.removeCallbacks(captureRunnable)
        mainHandler.postDelayed(captureRunnable, CAPTURE_POLL_MS)
    }

    /** Finish once every request is out and the amp has gone quiet. */
    private fun checkCapture() {
        if (!capturing) return
        val now = SystemClock.uptimeMillis()
        val quiet = now - captureLastRxAt >= CAPTURE_QUIET_MS
        if (captureAllSent && quiet && capturePhase == 1) {
            // Second pass: re-ask every piece whose reply did not come back
            // (Bluetooth drops some under load) and read in full any extra
            // pages the probe found. Only then is the capture complete.
            val retry = ToneSync.retryRanges(captureImage)
            val ctl = controller
            if (retry.isEmpty() || ctl == null) { finishCapture(); return }
            capturePhase = 2
            captureAllSent = false
            captureLastRxAt = now
            appendLog("— снятие тона: дочитываю ${retry.size} кусков —")
            ctl.readRanges(retry, captureSettle()) { onMain { captureAllSent = true } }
            mainHandler.postDelayed(captureRunnable, CAPTURE_POLL_MS)
        } else if ((captureAllSent && quiet) || now - captureStartedAt > CAPTURE_TIMEOUT_MS) {
            finishCapture()
        } else {
            val sec = (now - captureStartedAt) / 1000
            captureStatus = "Читаю весь патч комбика… $sec с, получено ${captureImage.size} байт"
            mainHandler.postDelayed(captureRunnable, CAPTURE_POLL_MS)
        }
    }

    private fun captureSettle() =
        if (linkKind == "Bluetooth") CAPTURE_SETTLE_BLE_MS else CAPTURE_SETTLE_MS

    private fun finishCapture() {
        capturing = false
        capturePhase = 0
        mainHandler.removeCallbacks(captureRunnable)
        val live = RawPatch.fromImage(captureImage)
        if (live.isEmpty()) {
            if (controller != null && KatanaSysEx.generation != KatanaSysEx.Gen.GEN3) {
                // Not a Gen 3 (no 20 00 area): fall back to the parameter snapshot.
                capturePatch(captureName)
                captureStatus = "Сохранено «$captureName» (по параметрам — это не Katana Gen 3)"
                return
            }
            captureStatus = "Комбик не ответил — проверь связь на вкладке «Патч» " +
                "и профиль в «Диагностике»"
            return
        }
        var name = captureName
        var n = 2
        while (rawPatches.any { it.name == name }) { name = "$captureName $n"; n++ }
        val patch = RawPatch(
            name = name,
            blocks = live,
            note = "Снято с комбика целиком · ${live.size} блоков, ${live.values.sumOf { it.size }} байт",
        )
        rawStore.save(patch)
        refreshRawPatches()
        captureStatus = "Сохранено: «$name» (${patch.byteCount} байт)"
        logAction("", "Снят тон с комбика: «$name», ${live.size} блоков, ${patch.byteCount} байт")
    }

    // --- Recall with proof ----------------------------------------------------
    // Writing a tone is not the same as the amp holding it: over Bluetooth a
    // write can be dropped, and then part of the previous tone stays and the
    // recall "sounds different". So every recall is read back and compared
    // byte for byte; whatever differs is written again (up to 3 rounds), and
    // the result is shown: "совпадает 100%" or exactly how many bytes do not.
    var verifying by mutableStateOf(false)
        private set

    /**
     * What the amp's temporary patch holds, as far as we know: every byte the
     * amp reported (captures, reads, knob echoes) and every byte we wrote.
     * A recall sends only the bytes that differ from this, so switching between
     * two saved tones moves tens of bytes instead of thousands. Anything we
     * cannot vouch for (a channel change, a reconnect) clears it, and the next
     * recall is then a full one.
     */
    private val knownAmp = HashMap<Int, Int>()

    private fun forgetAmpState() = knownAmp.clear()
    private var verifyName = ""
    private var verifyWrite = true
    private var verifyRound = 0
    private var verifyExpected: Map<Int, Int> = emptyMap()
    private val verifyImage = HashMap<Int, Int>()
    private var verifyAllSent = false
    private var verifyLastRxAt = 0L
    private var verifyStartedAt = 0L
    private val verifyRunnable = Runnable { checkVerify() }

    /**
     * Recall a saved tone.
     *
     * The first recall of a tone writes all of it and reads it back once to
     * prove it landed; a few service bytes the amp will not take are found
     * there and dropped from the tone for good. Every recall after that sends
     * only what differs from the amp, without any read-back, so it is fast and
     * never "дозаписывает".
     */
    fun applyRawPatch(patch: RawPatch) {
        val ctl = controller
        if (ctl == null) {
            captureStatus = "Нет связи с комбиком"
            return
        }
        if (capturing) {
            captureStatus = "Подожди, идёт снятие тона"
            return
        }
        if (verifying) {
            mainHandler.removeCallbacks(verifyRunnable)
            verifying = false
        }
        val expected = ToneSync.expected(patch.blocks)
        activePreset = patch.name
        if (!patch.verified) {
            writeBytes(ctl, RawPatch.liveAreaOnly(patch.blocks))
            logAction("", "Первое включение «${patch.name}»: ${expected.size} байт, проверяю")
            startVerify(patch.name, expected, write = true)
            return
        }
        val diff = expected.filter { (a, v) -> knownAmp[a] != v }
        if (diff.isEmpty()) {
            captureStatus = "«${patch.name}» уже включён"
            return
        }
        val t0 = SystemClock.uptimeMillis()
        writeBytes(ctl, RawPatch.fromImage(diff))
        val full = diff.size == expected.size
        // An empty read queued after the writes: runs once they are all sent.
        ctl.readRanges(emptyList(), 0) {
            onMain {
                if (activePreset == patch.name) {
                    val sec = (SystemClock.uptimeMillis() - t0) / 1000.0
                    captureStatus = "«${patch.name}» · %.1f с".format(sec) +
                        if (full) " (полностью)" else ""
                }
            }
        }
        logAction("", "Включён «${patch.name}»: отправлено ${diff.size} из ${expected.size} байт")
    }

    /**
     * Compare a saved tone with what the amp holds right now, writing nothing.
     * Load the original in Katana Librarian first: "совпадает 100%" then means
     * the saved tone is exactly that sound.
     */
    fun compareWithAmp(patch: RawPatch) {
        if (controller == null) { captureStatus = "Нет связи с комбиком"; return }
        if (capturing) { captureStatus = "Подожди, идёт снятие тона"; return }
        startVerify(patch.name, ToneSync.expected(patch.blocks), write = false)
    }

    private fun writeBytes(ctl: KatanaController, blocks: Map<String, List<Int>>) {
        for ((addrHex, bytes) in RawPatch.writeOrder(blocks)) {
            val addr = runCatching {
                KatanaSysEx.fromHex(addrHex).map { it.toInt() and 0xFF }.toIntArray()
            }.getOrNull() ?: continue
            if (addr.size != 4) continue
            ctl.writeBlock(addr, bytes.map { it and 0x7F }.toIntArray())
            val base = RawPatch.flat(addr[0], addr[1], addr[2], addr[3])
            bytes.forEachIndexed { i, b -> knownAmp[base + i] = b and 0x7F }
        }
    }

    private fun startVerify(name: String, expected: Map<Int, Int>, write: Boolean) {
        val ctl = controller ?: return
        if (expected.isEmpty()) { captureStatus = "«$name»: в тоне нет байт для проверки"; return }
        verifyName = name
        verifyWrite = write
        verifyExpected = expected
        verifyRound = 1
        verifying = true
        captureStatus = if (write) "«$name»: записываю и проверяю…" else "«$name»: сверяю с комбиком…"
        readBackFor(ctl, expected)
    }

    private fun readBackFor(ctl: KatanaController, bytes: Map<Int, Int>) {
        verifyImage.clear()
        verifyAllSent = false
        verifyStartedAt = SystemClock.uptimeMillis()
        verifyLastRxAt = verifyStartedAt
        // Queued after the writes on the same sender, so it reads what landed.
        ctl.readRanges(ToneSync.readBack(bytes), captureSettle()) { onMain { verifyAllSent = true } }
        mainHandler.removeCallbacks(verifyRunnable)
        mainHandler.postDelayed(verifyRunnable, CAPTURE_POLL_MS)
    }

    private fun checkVerify() {
        if (!verifying) return
        val now = SystemClock.uptimeMillis()
        val done = verifyAllSent && now - verifyLastRxAt >= VERIFY_QUIET_MS
        if (!done && now - verifyStartedAt < VERIFY_TIMEOUT_MS) {
            mainHandler.postDelayed(verifyRunnable, CAPTURE_POLL_MS)
            return
        }
        val ctl = controller
        val bad = ToneSync.mismatches(verifyExpected, verifyImage)
        if (bad.isNotEmpty() && verifyWrite && ctl != null && verifyRound < VERIFY_ROUNDS) {
            verifyRound++
            appendLog("— «$verifyName»: не совпало ${bad.size} байт, дописываю (круг $verifyRound) —")
            val repair = ToneSync.repairBlocks(verifyExpected, bad)
            writeBytes(ctl, repair)
            captureStatus = "«$verifyName»: дописываю ${bad.size} байт…"
            readBackFor(ctl, verifyExpected.filterKeys { it in bad })
            return
        }
        finishVerify(bad)
    }

    private fun finishVerify(bad: Set<Int>) {
        verifying = false
        mainHandler.removeCallbacks(verifyRunnable)
        val total = verifyExpected.size
        val ok = total - bad.size
        // Read-back is the amp's own word for what it now holds.
        knownAmp.putAll(verifyImage)
        if (verifyWrite) {
            val p = rawPatches.firstOrNull { it.name == verifyName }
            if (p != null && bad.size <= MAX_SERVICE_BYTES) {
                // Bytes that kept their own value through three rewrites are
                // service bytes the amp manages itself, not part of the sound.
                val kept = ToneSync.expected(p.blocks).filterKeys { it !in bad }
                rawStore.save(p.copy(blocks = RawPatch.fromImage(kept), verified = true))
                refreshRawPatches()
                captureStatus = "«$verifyName» проверен: совпадает" +
                    (if (bad.isEmpty()) " 100% ($total байт)" else " (${bad.size} служебных байт убрано)") +
                    ". Дальше переключается быстро."
                logAction("", captureStatus)
                return
            }
        }
        captureStatus = if (bad.isEmpty()) {
            if (verifyWrite) "«$verifyName» загружен и проверен: совпадает 100% ($total байт)"
            else "«$verifyName» = звук в комбике: совпадает 100% ($total байт)"
        } else {
            val pct = ok * 100 / total
            val where = bad.sorted().take(6).joinToString(", ") { a ->
                "%02X %02X %02X %02X".format((a shr 21) and 0x7F, (a shr 14) and 0x7F, (a shr 7) and 0x7F, a and 0x7F)
            }
            appendLog("— «$verifyName»: расхождения ${bad.size} байт: $where … —")
            if (verifyWrite) "«$verifyName»: совпало $pct% — ${bad.size} байт комбик не принял. Нажми ещё раз."
            else "«$verifyName» отличается от звука в комбике: ${bad.size} из $total байт ($pct% совпадает)"
        }
        logAction("", captureStatus)
        controller?.readAll() // show the tone the amp now holds
    }

    // --- Per-preset volume --------------------------------------------------
    // Tones differ in loudness mostly through their gain and effects, so one
    // number cannot level them; what levels them is setting each one's volume
    // by ear against the others. This changes only that one byte — the rest
    // of an exact tone stays exactly as it was.
    // Where Gen 3 keeps the amp Volume is not confirmed (the address map has
    // been wrong before), so the app can LEARN it: turn the amp's VOLUME knob
    // and the byte that moves with it is the one. Until then, the map's guess.
    private val prefs = app.getSharedPreferences("katana", Context.MODE_PRIVATE)
    var learnedVolume by mutableStateOf(
        runCatching { prefs.getString(KEY_VOLUME_ADDR, null) }.getOrNull()
    )
        private set
    var learningVolume by mutableStateOf(false)
        private set
    var learnStatus by mutableStateOf("")
        private set
    private val learnSeen = HashMap<Int, MutableSet<Int>>()
    private val learnRunnable = Runnable { finishLearnVolume() }

    // --- Home page size ------------------------------------------------------
    /** Scale of the home page (text, buttons, rows together); remembered. */
    var uiScale by mutableStateOf(
        runCatching { prefs.getFloat(KEY_UI_SCALE, 1f) }.getOrDefault(1f)
            .coerceIn(UI_SCALE_MIN, UI_SCALE_MAX),
    )
        private set

    fun changeUiScale(v: Float) {
        uiScale = v.coerceIn(UI_SCALE_MIN, UI_SCALE_MAX)
        runCatching { prefs.edit().putFloat(KEY_UI_SCALE, uiScale).apply() }
    }

    private val volumeAddr: IntArray?
        get() = learnedVolume?.let { hex ->
            hex.split(" ").mapNotNull { it.toIntOrNull(16) }.takeIf { it.size == 4 }?.toIntArray()
        } ?: KatanaParams.VOLUME.addrGen3

    fun startLearnVolume() {
        if (controller == null) { learnStatus = "Сначала подключись к комбику"; return }
        learnSeen.clear()
        learningVolume = true
        learnStatus = "Крути ручку VOLUME на комбике туда-сюда (10 секунд)…"
        mainHandler.removeCallbacks(learnRunnable)
        mainHandler.postDelayed(learnRunnable, LEARN_MS)
    }

    private fun noteLearn(addr: IntArray, data: List<Int>) {
        if (addr[0] != 0x20 || addr[1] != 0x00) return
        val base = RawPatch.flat(addr[0], addr[1], addr[2], addr[3])
        data.forEachIndexed { i, b -> learnSeen.getOrPut(base + i) { HashSet() }.add(b and 0x7F) }
    }

    fun finishLearnVolume() {
        mainHandler.removeCallbacks(learnRunnable)
        if (!learningVolume) return
        learningVolume = false
        // The knob is the byte that took the most different values; a few
        // stray echoes of other params change one or two values at most.
        val best = learnSeen.maxByOrNull { it.value.size }
        if (best == null || best.value.size < 3) {
            learnStatus = "Комбик не прислал движения ручки. Покрути VOLUME сильнее и попробуй ещё раз."
            return
        }
        val f = best.key
        val hex = listOf((f shr 21) and 0x7F, (f shr 14) and 0x7F, (f shr 7) and 0x7F, f and 0x7F)
            .joinToString(" ") { "%02X".format(it) }
        learnedVolume = hex
        runCatching { prefs.edit().putString(KEY_VOLUME_ADDR, hex).apply() }
        learnStatus = "Готово: громкость найдена ($hex). Ползунки теперь двигают её."
        logAction("", "Выучен адрес громкости: $hex")
    }

    /** Send a volume straight to the (learned or mapped) address. */
    private fun sendVolume(v: Int) {
        val addr = volumeAddr ?: return
        paramValues[KatanaParams.VOLUME.id] = v
        controller?.writeBlock(addr, intArrayOf(v and 0x7F))
    }

    /** Volume (0–100) stored in an exact tone, or null if it does not carry one. */
    fun rawVolume(p: RawPatch): Int? = volumeAddr?.let { RawPatch.byteAt(p.blocks, it) }

    fun setRawVolume(name: String, v: Int) {
        val addr = volumeAddr ?: return
        val p = rawPatches.firstOrNull { it.name == name } ?: return
        val value = v.coerceIn(0, 100)
        rawStore.save(p.copy(blocks = RawPatch.withByte(p.blocks, addr, value)))
        refreshRawPatches()
        // Hear it at once if this is the tone that is playing.
        if (activePreset == name) sendVolume(value)
    }

    /** Play a volume on the amp without saving it (slider being dragged). */
    fun previewVolume(name: String, v: Int) {
        if (activePreset == name) sendVolume(v.coerceIn(0, 100))
    }

    fun patchVolume(p: Patch): Int = p.values["volume"] ?: KatanaParams.neutral(KatanaParams.VOLUME)

    fun setPatchVolume(name: String, v: Int) {
        val p = patches.firstOrNull { it.name == name } ?: return
        val value = v.coerceIn(0, 100)
        patchStore.save(p.copy(values = p.values + ("volume" to value)))
        refreshPatches()
        if (activePreset == name) sendVolume(value)
    }

    /** Rename a saved exact tone. Returns false (and says why) if it cannot. */
    fun renameRawPatch(old: String, newName: String): Boolean {
        val n = newName.trim()
        if (n.isEmpty() || n == old) return n == old
        if (rawPatches.any { it.name == n } || patches.any { it.name == n }) {
            captureStatus = "Имя «$n» уже занято"
            return false
        }
        val p = rawPatches.firstOrNull { it.name == old } ?: return false
        rawStore.save(p.copy(name = n))
        rawStore.delete(old)
        if (activePreset == old) activePreset = n
        refreshRawPatches()
        captureStatus = "Переименован: «$n»"
        return true
    }

    /** Rename a preset from "Мои пресеты" (parameter snapshot kind). */
    fun renamePatch(old: String, newName: String): Boolean {
        val n = newName.trim()
        if (n.isEmpty() || n == old) return n == old
        if (rawPatches.any { it.name == n } || patches.any { it.name == n }) {
            captureStatus = "Имя «$n» уже занято"
            return false
        }
        val p = patches.firstOrNull { it.name == old } ?: return false
        patchStore.delete(old)
        patchStore.save(p.copy(name = n))
        if (activePreset == old) activePreset = n
        refreshPatches()
        captureStatus = "Переименован: «$n»"
        return true
    }

    fun deleteRawPatch(name: String) {
        rawStore.delete(name)
        refreshRawPatches()
    }

    /**
     * Import every preset of a BOSS Tone Studio liveset (.tsl) as an exact tone.
     *
     * Gen 3 files become [RawPatch]es — the file's own bytes at the amp's own
     * addresses — so "Вернуть" plays them exactly as BOSS Tone Studio would.
     * Files from MkI/MkII use another layout; converting those faithfully is
     * something only BOSS Tone Studio does, so they are refused with a reason
     * rather than approximated.
     */
    fun importTsl(uri: Uri) {
        val text = runCatching {
            app.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()
        if (text == null) {
            captureStatus = "Не удалось открыть файл"
            return
        }
        val res = runCatching { TslImporter.parse(text) }.getOrElse {
            captureStatus = "Это не похоже на .tsl: ${it.message}"
            return
        }
        if (res.format == TslImporter.Format.NAMED) {
            var added = 0
            for (p in res.appPatches) {
                var name = p.name
                var n = 2
                while (isInMine(name)) { name = "${p.name} ($n)"; n++ }
                patchStore.save(p.copy(name = name))
                added++
            }
            refreshPatches()
            captureStatus = "Из «${res.liveset}» добавлено $added в «Мои пресеты». Это файл старой " +
                "Katana (MkI/MkII): звук близкий, но не 1:1. Для точного — запиши пресет в комбик " +
                "из Katana Librarian и нажми «+ Сохранить»."
            logAction("", "Импорт .tsl MkI/MkII «${res.liveset}»: $added пресетов")
            return
        }
        if (res.format == TslImporter.Format.OLDER) {
            captureStatus = "«${res.liveset}» — файл от старой Katana (MkI/MkII). Точно перенести " +
                "его на Gen 3 может только BOSS Tone Studio: открой файл там, запиши тон в комбик " +
                "и нажми «Снять тон с комбика»."
            logAction("", "Импорт .tsl: «${res.liveset}» — формат MkI/MkII, не импортирован")
            return
        }
        var added = 0
        for (p in res.patches) {
            var name = p.name
            var n = 2
            while (rawPatches.any { it.name == name }) { name = "${p.name} ($n)"; n++ }
            rawStore.save(p.copy(name = name))
            refreshRawPatches()
            added++
        }
        captureStatus = "Импортировано из «${res.liveset}»: $added. Формат .tsl Gen 3 ещё не сверен " +
            "с настоящим файлом — сравни звук с BOSS Tone Studio, прежде чем играть на нём." +
            if (res.skippedSections.isEmpty()) "" else
                " Пропущены разделы с неизвестным адресом: ${res.skippedSections.joinToString()}."
        logAction("", "Импорт .tsl «${res.liveset}»: $added пресетов, пропущено разделов: " +
            res.skippedSections.size)
    }

    // --- Jam tracks -------------------------------------------------------

    /**
     * Read the phone's music library.
     *
     * The cursor walks every audio file, so it runs on its own thread — on a
     * phone with a few thousand tracks doing this on the main thread is a
     * visible freeze.
     */
    fun scanLibrary(hasPermission: Boolean) {
        musicAccess = hasPermission
        if (!hasPermission) {
            libraryTracks = emptyList()
            libraryStatus = "Нет доступа к музыке телефона"
            rebuildTrackList()
            return
        }
        if (scanningLibrary) return
        scanningLibrary = true
        libraryStatus = "Читаю музыку телефона…"
        Thread {
            val found = runCatching { MusicLibrary.query(app) }
            onMain {
                scanningLibrary = false
                libraryTracks = found.getOrDefault(emptyList())
                libraryStatus = when {
                    found.isFailure -> "Не удалось прочитать медиатеку: ${found.exceptionOrNull()?.message}"
                    libraryTracks.isEmpty() -> "Музыка на телефоне не найдена — добавь файл кнопкой «+ файл»"
                    else -> "Музыка телефона: ${libraryTracks.size}"
                }
                rebuildTrackList()
                logAction("", "Джем: медиатека — ${libraryTracks.size} треков")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun rebuildTrackList() {
        val hidden = trackStore.hidden()
        val visibleLibrary = libraryTracks.filterNot { it.uri in hidden }
        hiddenTrackCount = libraryTracks.size - visibleLibrary.size
        val merged = Tracks.merge(visibleLibrary, pickedTracks)
        tracks.clear()
        tracks.addAll(merged)
    }

    /**
     * Add a file chosen through the system picker.
     *
     * The picker asks for a PERSISTABLE grant (see [com.raznoe.katana.ui.PickAudio]),
     * so taking it here succeeds and the track still opens after a restart. It
     * used to throw and be swallowed, which is why hand-added tracks "lost
     * access to the file" later on.
     */
    fun addTracks(uris: List<Uri>) {
        var added = 0
        var failed = 0
        for (uri in uris) {
            val held = runCatching {
                app.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            if (held.isFailure) {
                failed++
                logAction("", "Джем: не удалось закрепить доступ к $uri: ${held.exceptionOrNull()?.message}")
            }
            val key = uri.toString()
            if (pickedTracks.any { it.uri == key } || libraryTracks.any { it.uri == key }) continue
            val name = queryDisplayName(uri) ?: uri.lastPathSegment ?: "трек"
            pickedTracks.add(Track(uri = key, name = name))
            added++
        }
        runCatching { trackStore.saveAll(pickedTracks.toList()) }
        rebuildTrackList()
        libraryStatus = when {
            uris.isEmpty() -> "Ничего не выбрано"
            added == 0 -> "Уже в списке"
            failed > 0 -> "Добавлено: $added (у $failed не закрепился доступ)"
            else -> "Добавлено: $added"
        }
        logAction("", "Джем: добавлено файлов — $added из ${uris.size}")
    }

    /**
     * Remove a track from the Jam list. A hand-picked file is forgotten; a
     * phone-library track is hidden so a rescan does not bring it back. The
     * file itself is never touched.
     */
    fun removeTrack(track: Track) {
        if (jam.trackUri == track.uri) jam.stop()
        if (track.fromLibrary) {
            trackStore.hide(track.uri)
        } else {
            pickedTracks.removeAll { it.uri == track.uri }
            runCatching { trackStore.saveAll(pickedTracks.toList()) }
        }
        rebuildTrackList()
        libraryStatus = "Убран: ${track.name}"
    }

    /** Bring back every phone-library track that was removed from the list. */
    fun restoreHiddenTracks() {
        trackStore.unhideAll()
        rebuildTrackList()
        libraryStatus = "Скрытые треки возвращены"
    }

    fun playTrack(track: Track) = jam.play(track.uri, track.name)

    /** The track the player currently holds, as an entry of [tracks]. */
    val playingTrack: Track?
        get() = jam.trackUri?.let { uri -> tracks.firstOrNull { it.uri == uri } }

    fun playNext() = step(+1)
    fun playPrev() = step(-1)

    /** Move [delta] tracks through the visible list, wrapping at the ends. */
    private fun step(delta: Int) {
        if (tracks.isEmpty()) return
        val current = jam.trackUri?.let { uri -> tracks.indexOfFirst { it.uri == uri } } ?: -1
        val next = if (current < 0) 0 else (current + delta).mod(tracks.size)
        playTrack(tracks[next])
    }

    private fun queryDisplayName(uri: Uri): String? =
        runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()

    // --- Log --------------------------------------------------------------
    fun clearLog() = synchronized(log) { log.clear() }

    /** Full log as shareable text (for sending diagnostics). */
    fun logText(): String = buildString {
        append("$APP_NAME — диагностика\n")
        append("Подключено: $connected  ($connectedLabel)\n")
        append("ID: ${identityInfo.ifEmpty { "—" }}\n")
        append("TX=${txAtomic.get()}  RX=${rxAtomic.get()}  noResponse=$noResponse\n")
        append("Профиль modelId=0x%02X\n".format(KatanaSysEx.modelId))
        append("Звук: выход=${jam.output.label} маршрут=${jam.routeLabel}\n")
        lastCrash?.let { append("--- последний сбой ---\n$it\n") }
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
        // The player deliberately outlives the ViewModel: the Activity being
        // recreated (rotation, USB attach intent) must not cut the track off.
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(noResponseRunnable)
        mainHandler.removeCallbacks(captureRunnable)
        mainHandler.removeCallbacks(verifyRunnable)
        mainHandler.removeCallbacks(learnRunnable)
        mainHandler.removeCallbacks(bleStopRunnable)
        mainHandler.removeCallbacks(bleRetryRunnable)
        mainHandler.removeCallbacks(heartbeatRunnable)
        runCatching { bleScanner?.stop() }
        autoReconnect = false
        teardown()
        super.onCleared()
    }

    companion object {
        private const val TAG = "KatanaViewModel"
        const val APP_NAME = "Katana by Vlad_i_c"
        private const val MAX_LOG_LINES = 400
        private const val NO_RESPONSE_MS = 6_000L
        private const val RECONNECT_STEP_MS = 1_500L
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val BLE_SCAN_MS = 10_000L
        private const val LEARN_MS = 10_000L
        private const val KEY_VOLUME_ADDR = "gen3_volume_addr"
        private const val KEY_UI_SCALE = "home_ui_scale"
        const val UI_SCALE_MIN = 0.7f
        const val UI_SCALE_MAX = 1.4f
        private const val BLE_RETRY_STEP_MS = 1_000L
        private const val BLE_RETRY_MAX_MS = 5_000L
        private const val HEARTBEAT_MS = 3_000L
        private const val HEARTBEAT_DEAD_MS = 10_000L

        // Full-patch capture: 1024 requests of 16 bytes, 25 ms apart (≈26 s),
        // then done once the amp has been silent for CAPTURE_QUIET_MS.
        private const val CAPTURE_SETTLE_MS = 25L
        private const val CAPTURE_SETTLE_BLE_MS = 45L
        private const val CAPTURE_POLL_MS = 400L
        private const val CAPTURE_QUIET_MS = 1_500L
        private const val VERIFY_QUIET_MS = 900L
        private const val VERIFY_TIMEOUT_MS = 30_000L
        private const val VERIFY_ROUNDS = 3
        /** More stubborn bytes than this means a bad link, not service bytes. */
        private const val MAX_SERVICE_BYTES = 32
        private const val CAPTURE_TIMEOUT_MS = 120_000L
    }
}
