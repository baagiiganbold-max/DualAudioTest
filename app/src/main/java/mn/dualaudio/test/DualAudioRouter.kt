package mn.dualaudio.test

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.sqrt

class DualAudioRouter(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onDevicesChanged: () -> Unit,
    private val onRoutingChanged: (inputText: String, outputText: String) -> Unit,
    private val onMicLevel: (Int) -> Unit
) {

    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val resourceLock = Any()

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var isRunning: Boolean = false

    @Volatile
    var loopbackEnabled: Boolean = true

    @Volatile
    var outputGain: Float = 0.8f

    private var workerThread: Thread? = null

    private var currentUsbMic: AudioDeviceInfo? = null
    private var currentBtOutput: AudioDeviceInfo? = null

    private val routingListener = AudioRouting.OnRoutingChangedListener { routing ->
        val routed = routing.routedDevice
        val role = if (routing === audioRecord) "Оролт" else "Гаралт"
        postLog("$role шилжлээ: ${formatDevice(routed)}")

        if (routing === audioTrack) {
            val bt = findBluetoothA2dpOutput()
            if (bt != null &&
                routed?.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                audioTrack?.preferredDevice?.id != bt.id
            ) {
                val ok = audioTrack?.setPreferredDevice(bt)
                postLog("BT A2DP руу буцааж заах оролдлого: $ok")
            }
        }
        updateRoutingSnapshot()
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            postLog("Шинэ төхөөрөмж холбогдлоо (${addedDevices?.size ?: 0})")
            refreshPreferredDevices()
            mainHandler.post { onDevicesChanged() }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            postLog("Төхөөрөмж саллаа (${removedDevices?.size ?: 0})")
            refreshPreferredDevices()
            mainHandler.post { onDevicesChanged() }
        }
    }

    fun startMonitoring() {
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        refreshPreferredDevices()
    }

    fun stopMonitoring() {
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {
        }
    }

    fun findUsbMic(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull { device ->
            device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    device.type == AudioDeviceInfo.TYPE_USB_HEADSET)
        }
    }

    fun findBluetoothA2dpOutput(): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.firstOrNull { device ->
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    }

    fun describeAllDevices(): String {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val sb = StringBuilder()

        sb.append("Оролтын төхөөрөмж (Мик):\n")
        if (inputs.isEmpty()) {
            sb.append("  • Олдсонгүй\n")
        } else {
            inputs.forEach { d ->
                val mark = if (isUsbDevice(d)) " [СОНГОГДОНО]" else ""
                val rates = if (d.sampleRates.isNotEmpty()) {
                    " rates=${d.sampleRates.joinToString(",")}"
                } else {
                    ""
                }
                sb.append("  • ${d.productName} (${typeName(d.type)}, id=${d.id}$rates)$mark\n")
            }
        }

        sb.append("\nГаралтын төхөөрөмж (Чихэвч):\n")
        if (outputs.isEmpty()) {
            sb.append("  • Олдсонгүй\n")
        } else {
            outputs.forEach { d ->
                val mark = if (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) " [СОНГОГДОНО]" else ""
                sb.append("  • ${d.productName} (${typeName(d.type)}, id=${d.id})$mark\n")
            }
        }
        return sb.toString().trimEnd()
    }

    fun refreshPreferredDevices() {
        currentUsbMic = findUsbMic()
        currentBtOutput = findBluetoothA2dpOutput()

        try {
            if (audioManager.mode != AudioManager.MODE_NORMAL) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        } catch (e: Exception) {
            postLog("MODE_NORMAL тохируулах алдаа: ${e.message}")
        }

        synchronized(resourceLock) {
            currentUsbMic?.let { mic ->
                audioRecord?.setPreferredDevice(mic)?.let { ok ->
                    postLog("USB мик дахин заах (${mic.productName}): $ok")
                }
            }
            currentBtOutput?.let { bt ->
                audioTrack?.setPreferredDevice(bt)?.let { ok ->
                    postLog("BT чихэвч дахин заах (${bt.productName}): $ok")
                }
            }
        }
        updateRoutingSnapshot()
    }

    fun start(requestedSampleRate: Int?): Boolean {
        if (isRunning) return true

        val hasMicPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            postLog("RECORD_AUDIO эрх олгогдоогүй байна.")
            return false
        }

        try {
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            postLog("Audio mode алдаа: ${e.message}")
        }

        currentUsbMic = findUsbMic()
        currentBtOutput = findBluetoothA2dpOutput()

        postLog("Олдсон USB мик: ${formatDevice(currentUsbMic)}")
        postLog("Олдсон BT A2DP: ${formatDevice(currentBtOutput)}")
        if (currentBtOutput == null) {
            postLog("Анхаар: BT чихэвч олдоогүй тул цуурай гарахаас сэргийлж дууны хүчийг багасгаарай.")
        }

        val candidateRates = buildCandidateRates(requestedSampleRate, currentUsbMic)
        var initializedPair: Triple<AudioRecord, AudioTrack, Int>? = null

        for (rate in candidateRates) {
            val pair = tryCreateAudioPair(rate)
            if (pair != null) {
                initializedPair = Triple(pair.first, pair.second, rate)
                break
            } else {
                postLog("${rate} Hz дээр нээж чадсангүй, дараагийнхыг туршина.")
            }
        }

        if (initializedPair == null) {
            postLog("Аудио оролт/гаралт эхлүүлж чадсангүй.")
            return false
        }

        val (record, track, chosenRate) = initializedPair

        currentUsbMic?.let {
            val ok = record.setPreferredDevice(it)
            postLog("setPreferredDevice(MIC=${it.productName}): $ok")
        }
        currentBtOutput?.let {
            val ok = track.setPreferredDevice(it)
            postLog("setPreferredDevice(OUT=${it.productName}): $ok")
        }

        record.addOnRoutingChangedListener(routingListener, mainHandler)
        track.addOnRoutingChangedListener(routingListener, mainHandler)

        try {
            record.startRecording()
            track.play()
        } catch (e: Exception) {
            postLog("Эхлүүлэх алдаа: ${e.message}")
            safeReleasePair(record, track)
            return false
        }

        // Зарим систем play() хийсний дараа preferredDevice-ийг баталгаажуулж авдаг
        currentUsbMic?.let { record.setPreferredDevice(it) }
        currentBtOutput?.let { track.setPreferredDevice(it) }

        synchronized(resourceLock) {
            audioRecord = record
            audioTrack = track
            isRunning = true
        }

        postLog("Амжилттай эхэллээ: ${chosenRate} Hz (MODE_NORMAL)")
        postLog("Бодит оролт: ${formatDevice(record.routedDevice)}")
        postLog("Бодит гаралт: ${formatDevice(track.routedDevice)}")
        updateRoutingSnapshot()

        val readSize = (chosenRate / 50).coerceIn(256, 2048) // ~20 ms
        workerThread = Thread({
            val inBuf = ShortArray(readSize)
            val outBuf = ShortArray(readSize)
            var lastUiMs = 0L

            while (isRunning) {
                val rec = audioRecord ?: break
                val readCount = try {
                    rec.read(inBuf, 0, inBuf.size)
                } catch (e: Exception) {
                    if (isRunning) postLog("Унших алдаа: ${e.message}")
                    break
                }

                if (readCount > 0) {
                    var sumSq = 0.0
                    val gain = outputGain
                    for (i in 0 until readCount) {
                        val sample = inBuf[i]
                        val sd = sample.toDouble()
                        sumSq += sd * sd
                        val scaled = (sample * gain)
                            .toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            .toShort()
                        outBuf[i] = scaled
                    }

                    if (loopbackEnabled) {
                        val trk = audioTrack
                        if (trk != null && isRunning) {
                            try {
                                trk.write(outBuf, 0, readCount)
                            } catch (e: Exception) {
                                if (isRunning) postLog("Тоглуулах алдаа: ${e.message}")
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastUiMs >= 100L) {
                        lastUiMs = now
                        val rms = sqrt(sumSq / readCount)
                        val level = ((rms / 12000.0) * 100.0).toInt().coerceIn(0, 100)
                        mainHandler.post { onMicLevel(level) }
                    }
                } else if (readCount < 0 && isRunning) {
                    postLog("AudioRecord read код: $readCount")
                    try {
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            mainHandler.post { onMicLevel(0) }
        }, "DualAudioLoopThread").apply { start() }

        return true
    }

    fun stop() {
        val thread: Thread?
        val rec: AudioRecord?
        val trk: AudioTrack?

        synchronized(resourceLock) {
            isRunning = false
            rec = audioRecord
            trk = audioTrack
            thread = workerThread
            audioRecord = null
            audioTrack = null
            workerThread = null
        }

        try {
            rec?.stop()
        } catch (_: Exception) {
        }
        try {
            trk?.pause()
            trk?.flush()
            trk?.stop()
        } catch (_: Exception) {
        }

        try {
            thread?.join(1000)
        } catch (_: InterruptedException) {
        }

        if (rec != null || trk != null) {
            safeReleasePair(rec, trk)
            postLog("Зогслоо.")
        }
        mainHandler.post {
            onMicLevel(0)
            onRoutingChanged("-", "-")
        }
    }

    private fun tryCreateAudioPair(sampleRate: Int): Pair<AudioRecord, AudioTrack>? {
        val minIn = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val minOut = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minIn <= 0 || minOut <= 0) {
            return null
        }

        val inBuffer = maxOf(minIn * 2, sampleRate / 10 * 2)
        val outBuffer = maxOf(minOut * 2, sampleRate / 10 * 2)

        var record: AudioRecord? = null
        var track: AudioTrack? = null
        return try {
            record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(inBuffer)
                .build()

            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(outBuffer)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED ||
                track.state != AudioTrack.STATE_INITIALIZED
            ) {
                safeReleasePair(record, track)
                null
            } else {
                Pair(record, track)
            }
        } catch (e: SecurityException) {
            postLog("Эрхийн алдаа: ${e.message}")
            safeReleasePair(record, track)
            null
        } catch (_: Exception) {
            safeReleasePair(record, track)
            null
        }
    }

    private fun safeReleasePair(record: AudioRecord?, track: AudioTrack?) {
        record?.let {
            try {
                it.removeOnRoutingChangedListener(routingListener)
            } catch (_: Exception) {
            }
            try {
                it.release()
            } catch (_: Exception) {
            }
        }
        track?.let {
            try {
                it.removeOnRoutingChangedListener(routingListener)
            } catch (_: Exception) {
            }
            try {
                it.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildCandidateRates(
        requested: Int?,
        usbMic: AudioDeviceInfo?
    ): List<Int> {
        if (requested != null) return listOf(requested)
        val result = LinkedHashSet<Int>()
        val reported = usbMic?.sampleRates ?: IntArray(0)
        val preferredOrder = listOf(48000, 44100, 16000, 32000)
        for (rate in preferredOrder) {
            if (reported.contains(rate)) {
                result.add(rate)
            }
        }
        result.add(48000)
        result.add(44100)
        result.add(16000)
        return result.toList()
    }

    private fun isUsbDevice(device: AudioDeviceInfo): Boolean {
        return device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                device.type == AudioDeviceInfo.TYPE_USB_HEADSET)
    }

    private fun updateRoutingSnapshot() {
        val inText = formatDevice(audioRecord?.routedDevice)
        val outText = formatDevice(audioTrack?.routedDevice)
        mainHandler.post { onRoutingChanged(inText, outText) }
    }

    private fun formatDevice(device: AudioDeviceInfo?): String {
        if (device == null) return "Одоогоор алга"
        return "${device.productName} (${typeName(device.type)}, id=${device.id})"
    }

    private fun typeName(type: Int): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            type == AudioDeviceInfo.TYPE_USB_HEADSET
        ) {
            return "USB_HEADSET"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (type == AudioDeviceInfo.TYPE_BLE_HEADSET) return "BLE_HEADSET"
            if (type == AudioDeviceInfo.TYPE_BLE_SPEAKER) return "BLE_SPEAKER"
        }
        return when (type) {
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB_ACCESSORY"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT_A2DP"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "EARPIECE"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
            else -> "TYPE_$type"
        }
    }

    private fun postLog(msg: String) {
        Log.d(TAG, msg)
        mainHandler.post { onLog(msg) }
    }

    companion object {
        private const val TAG = "DualAudioRouter"
    }
}
