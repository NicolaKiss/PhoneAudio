package com.phoneaudio

import android.Manifest
import android.content.pm.PackageManager
import android.media.*
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.app.*
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import android.widget.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val PORT = 50505
private const val RATE = 48000
private const val CHUNK = 480   // bytes: 5 ms mono 16-bit

@Volatile private var micOn = true
@Volatile private var spkOn = true
@Volatile private var bufferMs = 40
@Volatile private var limitMs = 150
@Volatile private var volume = 100
@Volatile private var gain = 100
@Volatile private var source = 0
@Volatile private var drops = 0
@Volatile private var gaps = 0
@Volatile private var queued = 0
@Volatile private var running = false
@Volatile private var btMic = false

@Volatile private var micLevel = 0
@Volatile private var spkLevel = 0

// loudest sample in 16-bit audio, as 0..100 (square root so quiet sound still shows)
private fun level(b: ByteArray, from: Int, count: Int): Int {
    var peak = 0
    for (i in from until from + count - 1 step 2)
        peak = maxOf(peak, Math.abs((b[i].toInt() and 255) or (b[i + 1].toInt() shl 8)))
    return (Math.sqrt(peak / 32768.0) * 100).toInt()
}

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val ip = EditText(this).apply { hint = "PC IP address"; setText(prefs.getString("ip", "")) }
        val pin = EditText(this).apply { hint = "PIN"; inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getString("pin", "")) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 120, 48, 96) }
        fun toggle(label: String, initial: Boolean, set: (Boolean) -> Unit) = box.addView(Switch(this).apply {
            text = label; isChecked = initial
            setOnCheckedChangeListener { _, on -> set(on) } })
        val bars = mutableListOf<Pair<SeekBar, Int>>()
        fun slider(key: String, label: String, lo: Int, hi: Int, def: Int, set: (Int) -> Unit) {
            val title = TextView(this)
            val bar = SeekBar(this)
            fun show(v: Int) { title.text = "$label: $v"; set(v); prefs.edit().putInt(key, v).apply() }
            bar.max = hi - lo
            bar.progress = prefs.getInt(key, def) - lo
            show(lo + bar.progress)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar, p: Int, user: Boolean) = show(lo + p)
                override fun onStartTrackingTouch(b: SeekBar) {}
                override fun onStopTrackingTouch(b: SeekBar) {}
            })
            bars.add(bar to def - lo)
            box.addView(title); box.addView(bar)
        }
        val button = Button(this).apply { text = if (running) "Disconnect" else "Connect" }
        button.setOnClickListener {
            val code = pin.text.toString().toIntOrNull()
            if (running) { stopService(Intent(this, AudioService::class.java)); running = false; button.text = "Connect" }
            else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            else if (code != null && ip.text.isNotBlank()) {
                prefs.edit().putString("ip", ip.text.toString()).putString("pin", pin.text.toString()).apply()
                running = true
                startForegroundService(Intent(this, AudioService::class.java)
                    .putExtra("host", ip.text.toString().trim()).putExtra("pin", code))
                button.text = "Disconnect"
            }
        }
        box.addView(TextView(this).apply { text = "PhoneAudio v6" })
        val find = Button(this).apply { text = "Find my PC" }
        find.setOnClickListener { findPc(ip, find) }
        listOf(ip, find, pin, button).forEach { box.addView(it) }
        box.addView(Button(this).apply { text = "STOP AND EXIT APP"
            setOnClickListener { startService(Intent(this@MainActivity, AudioService::class.java).setAction("exit")) } })
        fun meter(label: String): ProgressBar {
            box.addView(TextView(this).apply { text = label })
            return ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).also { it.max = 100; box.addView(it) }
        }
        val micBar = meter("Mic level")
        val spkBar = meter("Speaker level")
        micBar.post(object : Runnable {
            override fun run() {
                micBar.progress = if (running && micOn) micLevel else 0
                spkBar.progress = if (running && spkOn) spkLevel else 0
                spkLevel = spkLevel * 7 / 10
                micBar.postDelayed(this, 80)
            }
        })
        box.addView(Button(this).apply { text = "Allow background running"
            setOnClickListener { allowBackground() } })
        box.addView(Button(this).apply { text = "Notification settings"
            setOnClickListener {
                startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
            } })
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 2)
        toggle("Microphone", micOn) { micOn = it }
        toggle("Speaker", spkOn) { spkOn = it }
        btMic = prefs.getBoolean("bt", false)
        toggle("Bluetooth earbud mic (reconnect to apply)", btMic) { btMic = it; prefs.edit().putBoolean("bt", it).apply() }
        slider("buffer", "Speaker buffer (ms)", 10, 200, 40) { bufferMs = it }
        slider("limit", "Max speaker delay (ms)", 40, 500, 150) { limitMs = it }
        slider("volume", "Speaker volume (%)", 0, 100, 100) { volume = it }
        slider("gain", "Mic gain (%)", 0, 300, 100) { gain = it }
        box.addView(TextView(this).apply { text = "Mic mode" })
        box.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Clean", "Raw", "Call (echo cancel)"))
            setSelection(prefs.getInt("source", 0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, i: Int, id: Long) {
                    source = i; prefs.edit().putInt("source", i).apply() }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        })
        box.addView(Button(this).apply { text = "Reset sliders"
            setOnClickListener { bars.forEach { it.first.progress = it.second } } })
        val stats = TextView(this)
        box.addView(stats)
        stats.post(object : Runnable {
            override fun run() {
                stats.text = "Buffered: $queued ms   Gaps: $gaps   Dropped: $drops"
                stats.postDelayed(this, 500)
            }
        })
        setContentView(ScrollView(this).apply { addView(box) })
    }

    // asks every device on the Wi-Fi; the PC app answers and we read its address
    private fun findPc(ip: EditText, button: Button) {
        button.isEnabled = false; button.text = "Searching..."
        thread {
            var found: String? = null
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    s.soTimeout = 700
                    val targets = NetworkInterface.getNetworkInterfaces().toList()
                        .filter { it.isUp && !it.isLoopback }
                        .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast } +
                        InetAddress.getByName("255.255.255.255")
                    val ask = "PAFIND".toByteArray()
                    var tries = 0
                    while (found == null && tries++ < 3) {
                        targets.forEach { runCatching { s.send(DatagramPacket(ask, ask.size, it, PORT)) } }
                        runCatching {
                            val reply = DatagramPacket(ByteArray(64), 64)
                            s.receive(reply)
                            if (String(reply.data, 0, reply.length).startsWith("PAHERE")) found = reply.address.hostAddress
                        }
                    }
                }
            } catch (_: Exception) {}
            runOnUiThread {
                button.isEnabled = true; button.text = "Find my PC"
                if (found != null) ip.setText(found)
                Toast.makeText(this, if (found != null) "PC found" else "No PC found. Is it running?", Toast.LENGTH_LONG).show()
            }
        }
    }

    @android.annotation.SuppressLint("BatteryLife")
    private fun allowBackground() {
        val power = getSystemService(POWER_SERVICE) as PowerManager
        if (power.isIgnoringBatteryOptimizations(packageName))
            Toast.makeText(this, "Already allowed", Toast.LENGTH_SHORT).show()
        else startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            android.net.Uri.parse("package:$packageName")))
    }
}

// Foreground service: keeps audio running with the screen off
class AudioService : Service() {
    @Volatile private var session = 0
    private var socket: DatagramSocket? = null
    private var wifi: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "exit") { exitApp(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("run", "PhoneAudio", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "run").setContentTitle("PhoneAudio is running")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(open).setOngoing(true)
        note.addAction(Notification.Action.Builder(null, "Stop and exit", PendingIntent.getService(
            this, 1, Intent(this, AudioService::class.java).setAction("exit"), PendingIntent.FLAG_IMMUTABLE)).build())
        if (Build.VERSION.SDK_INT >= 31) note.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        startForeground(1, note.build())
        val host = intent?.getStringExtra("host")
        if (host == null) stopSelf() else { stop(); start(host, intent.getIntExtra("pin", 0)) }
        return START_NOT_STICKY
    }

    // stops audio, removes the notification and the recent-apps entry, then ends the process
    private fun exitApp() {
        stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
        Handler(mainLooper).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 300)
    }

    private fun start(host: String, pin: Int) {
        val s = DatagramSocket()
        socket = s
        val id = ++session
        drops = 0; gaps = 0; running = true
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (btMic) {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) am.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }?.let { am.setCommunicationDevice(it) }
            else { am.startBluetoothSco(); am.isBluetoothScoOn = true }
        }
        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneaudio:run").apply { acquire() }
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                   else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createWifiLock(mode, "phoneaudio").apply { acquire() }
        val queue = LinkedBlockingDeque<ByteArray>()
        thread {   // mic -> PC; keeps sending often even when off, so Wi-Fi stays awake
            var rec: AudioRecord? = null
            var current = -1
            try {
                val address = InetAddress.getByName(host)
                val packet = ByteArray(6 + CHUNK)
                ByteBuffer.wrap(packet).put('P'.code.toByte()).put('A'.code.toByte()).putInt(pin)
                while (session == id) {
                    if (!micOn || current != source) { rec?.release(); rec = null }
                    if (!micOn) {
                        s.send(DatagramPacket(packet, 6, address, PORT))
                        Thread.sleep(10)
                        continue
                    }
                    val r = rec ?: run { current = source; newRecorder().also {
                        rec = it
                        am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { d ->
                            d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || d.type == AudioDeviceInfo.TYPE_USB_HEADSET
                        }?.let { d -> it.setPreferredDevice(d) }
                        it.startRecording()
                    } }
                    val n = r.read(packet, 6, CHUNK)
                    if (n <= 0) continue
                    val g = gain
                    if (g != 100) for (i in 6 until 6 + n step 2) {
                        val v = ((packet[i].toInt() and 255) or (packet[i + 1].toInt() shl 8)) * g / 100
                        val c = v.coerceIn(-32768, 32767)
                        packet[i] = c.toByte(); packet[i + 1] = (c shr 8).toByte()
                    }
                    micLevel = level(packet, 6, n)
                    s.send(DatagramPacket(packet, 6 + n, address, PORT))
                }
            } catch (e: Exception) {
                if (session == id) Handler(mainLooper).post { Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally { rec?.release() }
        }
        thread {   // network -> queue (each packet is about 5 ms)
            val packet = DatagramPacket(ByteArray(2048), 2048)
            try {
                while (session == id) {
                    packet.length = 2048
                    s.receive(packet)
                    if (!spkOn) continue
                    queue.offer(packet.data.copyOf(packet.length))
                    if (queue.size * 5 > maxOf(limitMs, bufferMs + 20))
                        while (queue.size * 5 > bufferMs) { queue.poll(); drops++ }
                }
            } catch (_: Exception) {}   // socket closed on disconnect
        }
        thread {   // queue -> speaker, waits for the buffer to fill before playing
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(if (btMic) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min, RATE * 2 * 20 / 1000))
                .build()
            var primed = false
            try {
                track.play()
                while (session == id) {
                    queued = queue.size * 5
                    if (!primed) {
                        if (queued < bufferMs) { Thread.sleep(2); continue }
                        primed = true
                    }
                    val data = queue.poll(30, TimeUnit.MILLISECONDS)
                    if (data == null) { primed = false; gaps++; continue }
                    track.setVolume(volume / 100f)
                    spkLevel = maxOf(spkLevel, level(data, 0, data.size))
                    track.write(data, 0, data.size)
                }
            } finally { track.release() }
        }
    }

    // VOICE_RECOGNITION avoids call-style processing, which can distort playback
    @android.annotation.SuppressLint("MissingPermission")
    private fun newRecorder(): AudioRecord {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val input = when (source) {
            1 -> MediaRecorder.AudioSource.MIC
            2 -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        return AudioRecord(input, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK * 4))
    }

    private fun stop() { session++; socket?.close(); socket = null
        wifi?.release(); wifi = null
        wake?.release(); wake = null
        if (running && btMic) {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else { am.stopBluetoothSco() }
            am.mode = AudioManager.MODE_NORMAL
        }
        running = false
    }

    override fun onDestroy() { stop(); super.onDestroy() }
}
