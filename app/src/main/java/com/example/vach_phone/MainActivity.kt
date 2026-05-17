package com.example.vach_phone

import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresPermission
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.vach_phone.ui.theme.VachphoneTheme
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import java.util.concurrent.TimeUnit
import com.spotify.sdk.android.auth.*
class MainActivity : ComponentActivity() {

    // ── Spotify ──────────────────────────────────────────────────────────────
    private val CLIENT_ID    = "b2aa09aa39c6488cb03a2eb4d2a2f02a"   // ← replace with yours
    private val REDIRECT_URI = "vachphone://callback"
    private var spotifyAppRemote: SpotifyAppRemote? = null

    // ── Audio / WebSocket state ──────────────────────────────────────────────
    private var audioRecord: AudioRecord? = null
    private var isStreaming               = false
    private var recordingJob: Job?        = null
    private var webSocket: WebSocket?     = null

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0,  TimeUnit.SECONDS)
        .build()

    private var setListening: ((Boolean) -> Unit)? = null
    private var setStatus:    ((String)  -> Unit)? = null

    // ── Lifecycle ────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        checkMicrophonePermission()

        setContent {
            VachphoneTheme {
                var ipAddress   by remember { mutableStateOf("192.168.0.101") }
                var isListening by remember { mutableStateOf(false) }
                var statusMsg   by remember { mutableStateOf("Idle") }

                setListening = { isListening = it }
                setStatus    = { statusMsg   = it }

                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(17.dp, Alignment.CenterVertically)
                    ) {
                        OutlinedTextField(
                            value         = ipAddress,
                            onValueChange = { ipAddress = it },
                            label         = { Text("Server IP Address") },
                            placeholder   = { Text("e.g., 192.168.1.100") },
                            singleLine    = true,
                            modifier      = Modifier.fillMaxWidth(),
                            enabled       = !isListening
                        )

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier          = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text     = if (isListening) "Streaming…" else "Start listening",
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked         = isListening,
                                onCheckedChange = { on ->
                                    if (on) {
                                        isListening = true
                                        startStreaming(ipAddress)
                                    } else {
                                        stopStreaming()
                                        isListening = false
                                    }
                                }
                            )
                        }

                        Text(
                            text  = statusMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        authorizeSpotify()
    }

    override fun onStop() {
        super.onStop()
        SpotifyAppRemote.disconnect(spotifyAppRemote)
        spotifyAppRemote = null
    }

    override fun onDestroy() {
        super.onDestroy()
        stopStreaming()
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
    }

    // ── Spotify ──────────────────────────────────────────────────────────────

    private fun connectSpotify() {
        val params = ConnectionParams.Builder(CLIENT_ID)
            .setRedirectUri(REDIRECT_URI)
            .showAuthView(true)
            .build()

        SpotifyAppRemote.connect(this, params, object : Connector.ConnectionListener {
            override fun onConnected(remote: SpotifyAppRemote) {
                spotifyAppRemote = remote
                Log.d("Spotify", "Connected to Spotify!")
                setStatus?.invoke("Spotify connected")
            }
            override fun onFailure(error: Throwable) {
                Log.e("Spotify", "Failed to connect: ${error.message}")
                setStatus?.invoke("Spotify error: ${error.message}")
            }
        })
    }

    private fun handleCommand(command: String) {
        val player = spotifyAppRemote?.playerApi ?: run {
            Log.w("Spotify", "Player not connected")
            setStatus?.invoke("Spotify not connected")
            return
        }
        Log.d("Spotify", "Handling command: $command")
        when (command) {
            "next_song" -> player.skipNext()
            "prev_song" -> player.skipPrevious()
            "pause"     -> player.pause()
            "play"      -> player.resume()
            "stop"      -> player.pause()
        }
        setStatus?.invoke("Command: $command")
    }

    // ── Streaming control ────────────────────────────────────────────────────

    private fun startStreaming(ip: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            Log.w("AudioStream", "No mic permission, requesting…")
            requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            setListening?.invoke(false)
            return
        }

        val url = "ws://$ip:9002"
        Log.d("AudioStream", "Connecting to $url")
        setStatus?.invoke("Connecting to $url…")

        val request = Request.Builder().url(url).build()
        webSocket = okHttpClient.newWebSocket(request, webSocketListener)
    }

    private fun stopStreaming() {
        Log.d("AudioStream", "Stopping…")
        isStreaming = false
        recordingJob?.cancel()
        audioRecord?.apply { stop(); release() }
        audioRecord = null
        webSocket?.close(1000, "User stopped")
        webSocket  = null
        setStatus?.invoke("Stopped.")
    }

    // ── WebSocket listener ───────────────────────────────────────────────────

    private val webSocketListener = object : WebSocketListener() {

        @RequiresPermission(Manifest.permission.RECORD_AUDIO)
        override fun onOpen(webSocket: WebSocket, response: Response) {
            Log.d("WebSocket", "Connected — starting audio capture")
            setStatus?.invoke("Connected — streaming audio…")
            startAudioCaptureAndSend()
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val json = bytes.utf8()
            Log.d("WebSocket", "Server says: $json")
            setStatus?.invoke("Server: $json")

            // Parse command from JSON: {"command":"next_song","transcript":"..."}
            val match = """"command"\s*:\s*"([^"]+)"""".toRegex().find(json)
            if (match != null) {
                val command = match.groupValues[1]
                Log.d("Command", "Received command: $command")
                runOnUiThread { handleCommand(command) }
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.e("WebSocket", "Connection error: ${t.message}", t)
            setListening?.invoke(false)
            setStatus?.invoke("Error: ${t.message}")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Log.d("WebSocket", "Closed: $reason")
            setListening?.invoke(false)
            setStatus?.invoke("Disconnected: $reason")
        }
    }

    // ── Audio capture ────────────────────────────────────────────────────────

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun startAudioCaptureAndSend() {
        val sampleRate    = 16000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding      = AudioFormat.ENCODING_PCM_16BIT
        val minBuf        = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        val bufferSize    = minBuf * 2

        audioRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelConfig)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .build()

        isStreaming = true

        recordingJob = CoroutineScope(Dispatchers.IO).launch {
            val audioData = ByteArray(bufferSize)
            audioRecord?.startRecording()
            Log.d("AudioCapture", "Recording started (${sampleRate}Hz mono PCM-16)")

            while (isStreaming) {
                val read = audioRecord?.read(audioData, 0, audioData.size) ?: -1
                if (read > 0) {
                    webSocket?.send(ByteString.of(*audioData.copyOf(read)))
                }
            }
        }
    }

    // ── Permission handling ───────────────────────────────────────────────────

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
            if (isGranted) {
                Log.d("Permission", "Mic permission granted")
            } else {
                Log.w("Permission", "Mic permission denied")
                setStatus?.invoke("Microphone permission denied.")
                setListening?.invoke(false)
            }
        }

    private fun checkMicrophonePermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    private val AUTH_REQUEST_CODE = 1337

    private fun authorizeSpotify() {
        val request = AuthorizationRequest.Builder(
            CLIENT_ID,
            AuthorizationResponse.Type.TOKEN,
            REDIRECT_URI
        )
            .setScopes(arrayOf("app-remote-control"))
            .build()

        AuthorizationClient.openLoginActivity(this, AUTH_REQUEST_CODE, request)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, intent: Intent?) {
        super.onActivityResult(requestCode, resultCode, intent)
        if (requestCode == AUTH_REQUEST_CODE) {
            val response = AuthorizationClient.getResponse(resultCode, intent)
            when (response.type) {
                AuthorizationResponse.Type.TOKEN -> {
                    Log.d("Spotify", "Auth successful, connecting App Remote...")
                    connectSpotify()
                }
                AuthorizationResponse.Type.ERROR -> {
                    Log.e("Spotify", "Auth error: ${response.error}")
                }
                else -> Log.d("Spotify", "Auth cancelled")
            }
        }
    }
}