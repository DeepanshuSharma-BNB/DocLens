package app.doclens

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.SpecificDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Device
import com.meta.wearable.dat.core.types.DeviceCompatibility
import com.meta.wearable.dat.core.types.DeviceIdentifier
import com.meta.wearable.dat.core.types.LinkState
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.core.types.WearablesError
import com.meta.wearable.dat.display.Display
import com.meta.wearable.dat.display.addDisplay
import com.meta.wearable.dat.display.removeDisplay
import com.meta.wearable.dat.display.types.DisplayState
import com.meta.wearable.dat.display.views.ImageSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class Connection(
    val message: String = "Ready to connect", val name: String = "",
    val waiting: Boolean = false, val ready: Boolean = false
)

internal fun interface DisplaySink { suspend fun send(frame: Bitmap) }

/** Owns the DAT session independently of Activity rotation. Mutations run on the main looper. */
internal class GlassesConnection(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val state = MutableStateFlow(Connection())
    val status = state.asStateFlow()
    private var initialized = false
    private var wantsConnection = false
    private var registered = false
    private val devices = mutableMapOf<DeviceIdentifier, Device>()
    private val monitors = mutableMapOf<DeviceIdentifier, Job>()
    private var selected: DeviceIdentifier? = null
    private var session: DeviceSession? = null
    private var display: Display? = null
    private var sessionJob: Job? = null
    private var errorJob: Job? = null
    private var displayJob: Job? = null
    private var deadline: Job? = null

    fun connect(activity: Activity) {
        if (wantsConnection) return
        if (!initialized) {
            val init = Wearables.initialize(context.applicationContext)
            val ok = init.fold(onSuccess = { true }, onFailure = { error, _ ->
                if (error == WearablesError.ALREADY_INITIALIZED) true else {
                    close("Meta initialization: " + error.description)
                    false
                }
            })
            if (!ok) return
            initialized = true
            observe()
        }
        wantsConnection = true
        registered = Wearables.registrationState.value == RegistrationState.REGISTERED
        deadline = scope.launch {
            delay(75_000)
            if (!state.value.ready) close("Connection timed out. Check Meta AI and reconnect.")
        }
        if (registered) discover() else {
            state.value = Connection("Approve DocLens in Meta AI", waiting = true)
            Wearables.startRegistration(activity)
        }
    }

    private fun observe() {
        scope.launch {
            Wearables.registrationState.collect { current ->
                val lost = registered && current != RegistrationState.REGISTERED
                registered = current == RegistrationState.REGISTERED
                if (lost) close("Meta authorization ended")
                else if (registered && wantsConnection) discover()
            }
        }
        scope.launch {
            Wearables.registrationErrorStream.collect { close("Meta authorization: " + it.description) }
        }
        scope.launch {
            Wearables.devices.collect { ids ->
                for (id in monitors.keys.toList() - ids) {
                    monitors.remove(id)?.cancel()
                    devices.remove(id)
                    if (id == selected) close("Glasses disconnected. Reconnect to resume.")
                }
                for (id in ids - monitors.keys) {
                    monitors[id] = launch {
                        Wearables.devicesMetadata[id]?.collect { device ->
                            devices[id] = device
                            if (id == selected && device.linkState != LinkState.CONNECTED) {
                                close("Glasses disconnected. Reconnect to resume.")
                            } else if (wantsConnection && registered) discover()
                        }
                    }
                }
            }
        }
    }

    private fun discover() {
        if (session != null) return
        val linked = devices.filterValues { it.linkState == LinkState.CONNECTED }
        val candidate = linked.entries.firstOrNull {
            it.value.isDisplayCapable() && it.value.compatibility != DeviceCompatibility.DEVICE_UPDATE_REQUIRED
        }
        if (candidate == null) {
            val message = when {
                linked.values.any { it.compatibility == DeviceCompatibility.DEVICE_UPDATE_REQUIRED } ->
                    "Update glasses firmware in Meta AI"
                linked.isNotEmpty() -> "Connected glasses do not report display support"
                else -> "Looking for paired display glasses"
            }
            state.value = Connection(message, waiting = true)
            return
        }
        val (id, device) = candidate
        selected = id
        state.value = Connection("Starting glasses session", device.name.orEmpty().ifBlank { device.deviceType.description }, waiting = true)
        Wearables.createSession(SpecificDeviceSelector(id)).fold(
            onSuccess = { active ->
                session = active
                errorJob = scope.launch {
                    active.errors.collect { if (active === session) close("Glasses session: " + it.description) }
                }
                sessionJob = scope.launch {
                    active.state.collect { current ->
                        if (session === active) when (current) {
                            DeviceSessionState.STARTED -> if (display == null) attach(active)
                            DeviceSessionState.STOPPED -> close("Glasses session ended")
                            DeviceSessionState.PAUSED -> close("Glasses paused. Reconnect to resume.")
                            else -> Unit
                        }
                    }
                }
                active.start()
            },
            onFailure = { error, _ -> close("Glasses connection: " + error.description) }
        )
    }

    private fun attach(active: DeviceSession) {
        active.addDisplay().fold(
            onSuccess = { target ->
                display = target
                displayJob = scope.launch {
                    var wasReady = false
                    target.state.collect { current ->
                        if (display === target) {
                            if (current == DisplayState.STARTED) {
                                wasReady = true
                                deadline?.cancel()
                                state.value = state.value.copy(message = "Display connected", waiting = false, ready = true)
                            } else if (wasReady) close("Glasses display ended. Reconnect to resume.")
                        }
                    }
                }
            },
            onFailure = { error, _ -> close("Display unavailable: " + error.description) }
        )
    }

    fun sink(): DisplaySink? {
        val target = display?.takeIf { state.value.ready } ?: return null
        return DisplaySink { bitmap ->
            withContext(Dispatchers.IO) {
                target.sendContent {
                    flexBox(padding = 0, gap = 0, onClick = {
                        scope.launch {
                            (context.applicationContext as ReaderApp).advance?.invoke()
                        }
                    }) { image(bitmap = bitmap, sizePreset = ImageSize.FILL) }
                }.onFailure { error, _ -> throw IllegalStateException(error.description) }
            }
        }
    }

    fun close(message: String) {
        wantsConnection = false
        deadline?.cancel()
        sessionJob?.cancel()
        errorJob?.cancel()
        displayJob?.cancel()
        val active = session
        session = null
        selected = null
        val hadDisplay = display != null
        display = null
        state.value = Connection(message)
        if (hadDisplay) active?.removeDisplay()
        active?.stop()
    }
}
