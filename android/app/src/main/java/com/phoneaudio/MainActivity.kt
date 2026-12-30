package com.phoneaudio

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.*
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.*
import java.net.*
import java.nio.ByteBuffer
import kotlin.concurrent.thread

private const val PORT = 50505
private const val RATE = 48000
private const val CHUNK = 480   // bytes: 5 ms mono 16-bit

class MainActivity : Activity() {
    @Volatile private var session = 0
    @Volatile private var micOn = true
    @Volatile private var spkOn = true
    private var socket: DatagramSocket? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val ip = EditText(this).apply { hint = "PC IP address" }
        val pin = EditText(this).apply { hint = "PIN"; inputType = InputType.TYPE_CLASS_NUMBER }
        val mic = Switch(this).apply { text = "Microphone"; isChecked = true
            setOnCheckedChangeListener { _, on -> micOn = on } }
        val spk = Switch(this).apply { text = "Speaker"; isChecked = true
            setOnCheckedChangeListener { _, on -> spkOn = on } }
        val button = Button(this).apply { text = "Connect" }
        button.setOnClickListener {
            val code = pin.text.toString().toIntOrNull()
            if (socket != null) { stop(); button.text = "Connect" }
            else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            else if (code != null && ip.text.isNotBlank()) {
                start(ip.text.toString().trim(), code); button.text = "Disconnect"
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 160, 48, 48)
            listOf(ip, pin, mic, spk, button).forEach { addView(it) }
        })
    }

    private fun start(host: String, pin: Int) {
        val s = DatagramSocket()
        socket = s
        val id = ++session
        thread {   // mic -> PC (also the keep-alive); mic is released while switched off
            var rec: AudioRecord? = null
            try {
                val address = InetAddress.getByName(host)
                val packet = ByteArray(6 + CHUNK)
                ByteBuffer.wrap(packet).put('P'.code.toByte()).put('A'.code.toByte()).putInt(pin)
                while (session == id) {
                    if (!micOn) {
                        rec?.release(); rec = null
                        s.send(DatagramPacket(packet, 6, address, PORT))
                        Thread.sleep(100)
                        continue
                    }
                    val r = rec ?: newRecorder().also { rec = it; it.startRecording() }
                    val n = r.read(packet, 6, CHUNK)
                    if (n > 0) s.send(DatagramPacket(packet, 6 + n, address, PORT))
                }
            } catch (e: Exception) {
                if (session == id) runOnUiThread { Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally { rec?.release() }
        }
        thread {   // PC -> speaker
            val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(min, RATE * 2 * 60 / 1000))
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            val data = ByteArray(2048)
            val packet = DatagramPacket(data, data.size)
            try {
                track.play()
                while (session == id) {
                    packet.length = data.size
                    s.receive(packet)
                    // non-blocking: excess audio is dropped, so delay can't pile up
                    if (spkOn) track.write(data, 0, packet.length, AudioTrack.WRITE_NON_BLOCKING)
                }
            } catch (_: Exception) {   // socket closed on disconnect
            } finally { track.release() }
        }
    }

    // VOICE_RECOGNITION avoids call-style processing, which can distort playback
    @android.annotation.SuppressLint("MissingPermission")
    private fun newRecorder(): AudioRecord {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK * 4))
    }

    private fun stop() { session++; socket?.close(); socket = null }

    override fun onDestroy() { stop(); super.onDestroy() }
}
