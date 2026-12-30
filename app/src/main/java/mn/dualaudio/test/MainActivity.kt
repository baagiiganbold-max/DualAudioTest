package mn.dualaudio.test

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvDetectedDevices: TextView
    private lateinit var tvActualRouting: TextView
    private lateinit var tvMicLevel: TextView
    private lateinit var pbMicLevel: ProgressBar
    private lateinit var tvGainLabel: TextView
    private lateinit var tvLogs: TextView
    private lateinit var spinnerRate: Spinner
    private lateinit var seekGain: SeekBar
    private lateinit var cbLoopback: CheckBox
    private lateinit var btnRefresh: Button
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnCopyLogs: Button

    private lateinit var router: DualAudioRouter
    private val logLines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private var startAfterPermission = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
                hasPermission(Manifest.permission.RECORD_AUDIO)

            if (!micGranted) {
                appendLog("Микрофоны эрх зөвшөөрөгдөөгүй тул эхлүүлж чадахгүй.")
                Toast.makeText(this, "Микрофоны эрх олгоно уу", Toast.LENGTH_SHORT).show()
                startAfterPermission = false
                return@registerForActivityResult
            }

            refreshDevicesUi()
            if (startAfterPermission) {
                startAfterPermission = false
                startAudioSession()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvDetectedDevices = findViewById(R.id.tvDetectedDevices)
        tvActualRouting = findViewById(R.id.tvActualRouting)
        tvMicLevel = findViewById(R.id.tvMicLevel)
        pbMicLevel = findViewById(R.id.pbMicLevel)
        tvGainLabel = findViewById(R.id.tvGainLabel)
        tvLogs = findViewById(R.id.tvLogs)
        spinnerRate = findViewById(R.id.spinnerRate)
        seekGain = findViewById(R.id.seekGain)
        cbLoopback = findViewById(R.id.cbLoopback)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnCopyLogs = findViewById(R.id.btnCopyLogs)

        val rateOptions = listOf(
            "Автомат (санал болгох)",
            "48000 Hz",
            "44100 Hz",
            "16000 Hz"
        )
        spinnerRate.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            rateOptions
        )

        router = DualAudioRouter(
            context = this,
            onLog = { msg -> appendLog(msg) },
            onDevicesChanged = { refreshDevicesUi() },
            onRoutingChanged = { inDev, outDev ->
                tvActualRouting.text = "Оролт: $inDev\nГаралт: $outDev"
            },
            onMicLevel = { level ->
                pbMicLevel.progress = level
                tvMicLevel.text = "Микрофоны түвшин: $level%"
            }
        )

        seekGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                router.outputGain = progress / 100f
                tvGainLabel.text = "Чихэвч рүү очих дууны хүч: $progress%"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        cbLoopback.setOnCheckedChangeListener { _, isChecked ->
            router.loopbackEnabled = isChecked
        }

        btnRefresh.setOnClickListener {
            router.refreshPreferredDevices()
            refreshDevicesUi()
            appendLog("Төхөөрөмжийн жагсаалт шинэчлэгдлээ.")
        }

        btnStart.setOnClickListener {
            if (hasRequiredPermissions()) {
                startAudioSession()
            } else {
                startAfterPermission = true
                requestMissingPermissions()
            }
        }

        btnStop.setOnClickListener {
            router.stop()
            setRunningUi(false)
        }

        btnCopyLogs.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("DualAudioLogs", tvLogs.text))
            Toast.makeText(this, "Лог хуулагдлаа", Toast.LENGTH_SHORT).show()
        }

        router.startMonitoring()
        refreshDevicesUi()
        appendLog("Android API ${Build.VERSION.SDK_INT} • ${Build.MANUFACTURER} ${Build.MODEL}")
        if (!hasRequiredPermissions()) {
            requestMissingPermissions()
        }
    }

    private fun startAudioSession() {
        val selectedRate: Int? = when (spinnerRate.selectedItemPosition) {
            1 -> 48000
            2 -> 44100
            3 -> 16000
            else -> null
        }
        router.loopbackEnabled = cbLoopback.isChecked
        router.outputGain = seekGain.progress / 100f

        val ok = router.start(selectedRate)
        setRunningUi(ok)
        if (!ok) {
            Toast.makeText(this, "Эхлүүлж чадсангүй — логийг шалгана уу", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setRunningUi(running: Boolean) {
        btnStart.isEnabled = !running
        btnStop.isEnabled = running
        spinnerRate.isEnabled = !running
        tvStatus.text = if (running) "Төлөв: Ажиллаж байна" else "Төлөв: Зогссон"
    }

    private fun refreshDevicesUi() {
        tvDetectedDevices.text = router.describeAllDevices()
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasRequiredPermissions(): Boolean {
        val micOk = hasPermission(Manifest.permission.RECORD_AUDIO)
        val btOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            true
        }
        return micOk && btOk
    }

    private fun requestMissingPermissions() {
        val needed = mutableListOf<String>()
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun appendLog(message: String) {
        val stamp = timeFormat.format(Date())
        logLines.addLast("[$stamp] $message")
        while (logLines.size > 40) {
            logLines.removeFirst()
        }
        tvLogs.text = logLines.joinToString("\n")
    }

    override fun onDestroy() {
        router.stop()
        router.stopMonitoring()
        super.onDestroy()
    }
}
