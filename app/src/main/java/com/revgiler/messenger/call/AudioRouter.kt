package com.revgiler.messenger.call

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Куда идёт звук звонка: трубка, громкая связь, проводные наушники или Bluetooth-гарнитура.
 * Гарнитура включается сама, если подключена (и при подключении во время звонка);
 * отключили её — звук возвращается на телефон.
 */
class AudioRouter(ctx: Context, private val onChange: (Route, Boolean) -> Unit) {

    enum class Route(val label: String) {
        EARPIECE("Телефон"), SPEAKER("Динамик"), WIRED("Наушники"), BLUETOOTH("Bluetooth")
    }

    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private var preferSpeaker = false
    private var started = false

    var route = Route.EARPIECE
        private set

    val bluetoothAvailable get() = devices().any { it.isBluetooth() }
    private val wiredAvailable get() = devices().any { it.isWired() }

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            when {
                added.any { it.isBluetooth() } -> select(Route.BLUETOOTH)
                added.any { it.isWired() } && route != Route.BLUETOOTH -> select(Route.WIRED)
                else -> notifyChange()
            }
        }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val lostCurrent = (route == Route.BLUETOOTH && removed.any { it.isBluetooth() } && !bluetoothAvailable) ||
                (route == Route.WIRED && removed.any { it.isWired() } && !wiredAvailable)
            if (lostCurrent) select(fallback()) else notifyChange()
        }
    }

    /** Начать звонок: гарнитура → проводные → громкая (видео) или трубка (аудио). */
    fun start(preferSpeaker: Boolean) {
        this.preferSpeaker = preferSpeaker
        started = true
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        am.registerAudioDeviceCallback(callback, main)
        select(
            when {
                bluetoothAvailable -> Route.BLUETOOTH
                wiredAvailable -> Route.WIRED
                else -> fallback()
            },
        )
    }

    /** Кнопка звука: по кругу между доступными вариантами. */
    fun next() {
        val options = buildList {
            if (bluetoothAvailable) add(Route.BLUETOOTH)
            add(Route.SPEAKER)
            add(if (wiredAvailable) Route.WIRED else Route.EARPIECE)
        }
        val i = options.indexOf(route)
        select(options[(i + 1) % options.size])
    }

    fun select(r: Route) {
        if (!started) return
        route = r
        if (Build.VERSION.SDK_INT >= 31) {
            val wanted: (AudioDeviceInfo) -> Boolean = when (r) {
                Route.BLUETOOTH -> { d -> d.isBluetooth() }
                Route.SPEAKER -> { d -> d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                Route.WIRED -> { d -> d.isWired() }
                Route.EARPIECE -> { d -> d.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }
            val device = am.availableCommunicationDevices.firstOrNull(wanted)
            if (device != null) am.setCommunicationDevice(device) else am.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            when (r) {
                Route.BLUETOOTH -> {
                    am.isSpeakerphoneOn = false
                    runCatching { am.startBluetoothSco() }
                    am.isBluetoothScoOn = true
                }
                Route.SPEAKER -> {
                    stopSco()
                    am.isSpeakerphoneOn = true
                }
                Route.WIRED, Route.EARPIECE -> {
                    stopSco()
                    am.isSpeakerphoneOn = false
                }
            }
        }
        notifyChange()
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { am.unregisterAudioDeviceCallback(callback) }
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else {
                stopSco()
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun fallback() = when {
        wiredAvailable -> Route.WIRED
        preferSpeaker -> Route.SPEAKER
        else -> Route.EARPIECE
    }

    @Suppress("DEPRECATION")
    private fun stopSco() {
        if (am.isBluetoothScoOn) {
            am.isBluetoothScoOn = false
            runCatching { am.stopBluetoothSco() }
        }
    }

    private fun notifyChange() = onChange(route, bluetoothAvailable)

    private fun devices(): List<AudioDeviceInfo> =
        if (Build.VERSION.SDK_INT >= 31) am.availableCommunicationDevices
        else am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()

    private fun AudioDeviceInfo.isBluetooth() = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        (Build.VERSION.SDK_INT >= 31 && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER))

    private fun AudioDeviceInfo.isWired() = type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
        type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || type == AudioDeviceInfo.TYPE_USB_HEADSET
}
