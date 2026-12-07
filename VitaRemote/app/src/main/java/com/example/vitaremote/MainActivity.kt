package com.example.vitaremote

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.SocketTimeoutException

class MainActivity : AppCompatActivity() {

    private lateinit var network: Ps3NetworkManager
    private lateinit var ds3: Ds3BluetoothHandler
    private lateinit var surfaceView: SurfaceView
    private lateinit var panel: View
    private lateinit var pinInput: EditText
    private lateinit var connectButton: Button
    private lateinit var statusText: TextView
    private lateinit var controllerText: TextView

    private var decoder: VideoDecoder? = null
    private var sessionJob: Job? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { /* sonuç gerekmiyor */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        surfaceView = findViewById(R.id.videoSurface)
        panel = findViewById(R.id.panel)
        pinInput = findViewById(R.id.pinInput)
        connectButton = findViewById(R.id.connectButton)
        statusText = findViewById(R.id.statusText)
        controllerText = findViewById(R.id.controllerText)

        network = Ps3NetworkManager(this)
        ds3 = Ds3BluetoothHandler(this) { connected, name ->
            runOnUiThread {
                controllerText.text = if (connected) "DS3: bağlı (${name ?: "DualShock 3"})" else "DS3: bağlı değil"
            }
        }

        requestBluetoothPermissions()
        connectButton.setOnClickListener { onConnectClicked() }
    }

    override fun onStart() {
        super.onStart()
        ds3.start()
    }

    override fun onStop() {
        super.onStop()
        ds3.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopSession()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val needed = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
                .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
            if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
        }
    }

    // ------------------------------------------------------------------ Oturum

    private fun onConnectClicked() {
        if (sessionJob?.isActive == true) {
            stopSession()
            return
        }
        val pin = pinInput.text.toString().trim()
        if (pin.length != 8 || !pin.all { it.isDigit() }) {
            statusText.text = "PIN 8 haneli olmalı"
            return
        }
        connectButton.text = "İptal"
        sessionJob = lifecycleScope.launch {
            try {
                statusText.text = "PS3 aranıyor..."
                val host = network.discover()
                if (host == null) {
                    statusText.text = "PS3 bulunamadı (aynı ağda mısınız?)"
                    return@launch
                }
                statusText.text = "Bulundu: ${host.hostName} (${host.address.hostAddress})"

                when (val r = network.handshake(host, pin)) {
                    is HandshakeResult.Accepted -> statusText.text = "El sıkışma tamam: ${r.statusLine}"
                    is HandshakeResult.Rejected -> {
                        statusText.text = "PS3 reddetti: ${r.statusLine}"
                        return@launch
                    }
                    is HandshakeResult.Error -> {
                        statusText.text = "Hata: ${r.message}"
                        return@launch
                    }
                }

                startStreaming(host)
            } finally {
                if (!isFinishing) {
                    panel.visibility = View.VISIBLE
                    connectButton.text = "Bağlan"
                }
                decoder?.release(); decoder = null
                network.shutdown()
            }
        }
    }

    private suspend fun startStreaming(host: Ps3Host) = kotlinx.coroutines.coroutineScope {
        network.openInput(host)
        val dec = VideoDecoder(surfaceView.holder.surface, 960, 544).also { decoder = it }
        dec.start()
        panel.visibility = View.GONE

        // Giriş döngüsü: ~60 Hz
        launch(Dispatchers.IO) {
            while (isActive) {
                network.sendControllerState(ds3.snapshot())
                delay(16)
            }
        }

        // Video alma döngüsü
        withContext(Dispatchers.IO) {
            val socket = network.openVideo()
            val buf = ByteArray(65535)
            while (isActive) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    socket.receive(p)
                    dec.feed(p.data, p.length)
                } catch (_: SocketTimeoutException) {
                } catch (e: Exception) {
                    if (isActive) break
                }
            }
        }
    }

    private fun stopSession() {
        sessionJob?.cancel()
        sessionJob = null
    }

    // ------------------------------------------------------------------ Girişler

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (ds3.handleKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (ds3.handleMotionEvent(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }
}

/**
 * Düşük gecikmeli H.264 (AVC) çözücü iskeleti.
 * Gelen her UDP datagramının Annex-B NAL verisi içerdiği varsayılır.
 */
class VideoDecoder(private val surface: Surface, width: Int, height: Int) {

    private val codec: MediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 20)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        setInteger(MediaFormat.KEY_PRIORITY, 0) // gerçek zamanlı
    }
    @Volatile private var running = false
    private var drainThread: Thread? = null

    fun start() {
        codec.configure(format, surface, null, 0)
        codec.start()
        running = true
        drainThread = Thread({
            val info = MediaCodec.BufferInfo()
            while (running) {
                try {
                    val idx = codec.dequeueOutputBuffer(info, 10_000)
                    if (idx >= 0) codec.releaseOutputBuffer(idx, true)
                } catch (_: IllegalStateException) {
                    break
                }
            }
        }, "vita-decoder-drain").apply { start() }
    }

    fun feed(data: ByteArray, length: Int) {
        if (!running) return
        try {
            val idx = codec.dequeueInputBuffer(5_000)
            if (idx < 0) return // gecikmeyi düşük tutmak için kareyi at
            val buf = codec.getInputBuffer(idx) ?: return
            buf.clear()
            val n = minOf(length, buf.remaining())
            buf.put(data, 0, n)
            codec.queueInputBuffer(idx, 0, n, System.nanoTime() / 1000, 0)
        } catch (_: IllegalStateException) {
        }
    }

    fun release() {
        running = false
        runCatching { drainThread?.join(200) }
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}
