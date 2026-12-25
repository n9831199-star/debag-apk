@file:Suppress("DEPRECATION")
package com.nihad.offlinechat

import android.content.Context
import android.graphics.*
import android.hardware.Camera
import android.media.*
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.Payload
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.concurrent.thread

class Call(context: Context, private val client: ConnectionsClient) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val rate = 16000
    @Volatile private var active = false
    private var camera: Camera? = null
    private var texture: SurfaceTexture? = null
    private var input: InputStream? = null

    fun start(peer: String, video: Boolean) {
        if (active) return
        active = true
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        audio.isSpeakerphoneOn = true
        sendAudio(peer)
        if (video) sendVideo(peer)
    }

    private fun sendAudio(peer: String) {
        val pipe = ParcelFileDescriptor.createPipe()
        client.sendPayload(peer, Payload.fromStream(pipe[0]))
        thread {
            var recorder: AudioRecord? = null
            try {
                val size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size * 2)
                recorder.startRecording()
                val buffer = ByteArray(640)
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                    while (active) {
                        val n = recorder.read(buffer, 0, buffer.size)
                        if (n > 0) out.write(buffer, 0, n)
                    }
                }
            } catch (_: Exception) {
            } finally {
                recorder?.release()
            }
        }
    }

    fun play(stream: InputStream) {
        input = stream
        thread {
            val size = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack(AudioManager.STREAM_VOICE_CALL, rate, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT, size * 2, AudioTrack.MODE_STREAM)
            try {
                track.play()
                val buffer = ByteArray(640)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    track.write(buffer, 0, n)
                }
            } catch (_: Exception) {
            } finally {
                track.release()
            }
        }
    }

    // Front camera, small JPEG frames. First byte 'V', second byte rotation / 90.
    private fun sendVideo(peer: String) {
        try {
            val info = Camera.CameraInfo()
            var index = 0
            for (i in 0 until Camera.getNumberOfCameras()) {
                Camera.getCameraInfo(i, info)
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) { index = i; break }
            }
            Camera.getCameraInfo(index, info)
            val cam = Camera.open(index)
            camera = cam
            val params = cam.parameters
            val s = params.supportedPreviewSizes.minByOrNull { Math.abs(it.width * it.height - 320 * 240) }!!
            params.setPreviewSize(s.width, s.height)
            cam.parameters = params
            texture = SurfaceTexture(10).also { cam.setPreviewTexture(it) }
            var last = 0L
            cam.setPreviewCallback { data, _ ->
                val now = SystemClock.elapsedRealtime()
                if (active && data != null && now - last >= 125) {
                    last = now
                    val out = ByteArrayOutputStream()
                    out.write('V'.code)
                    out.write(info.orientation / 90)
                    YuvImage(data, ImageFormat.NV21, s.width, s.height, null)
                        .compressToJpeg(Rect(0, 0, s.width, s.height), 40, out)
                    if (out.size() < 32000) client.sendPayload(peer, Payload.fromBytes(out.toByteArray()))
                }
            }
            cam.startPreview()
        } catch (_: Exception) {
            camera?.release()
            camera = null
        }
    }

    fun frame(bytes: ByteArray): Bitmap? {
        if (!active) return null
        val image = BitmapFactory.decodeByteArray(bytes, 2, bytes.size - 2) ?: return null
        val matrix = Matrix().apply { postRotate(bytes[1] * 90f) }
        return Bitmap.createBitmap(image, 0, 0, image.width, image.height, matrix, true)
    }

    fun stop() {
        active = false
        camera?.apply { setPreviewCallback(null); stopPreview(); release() }
        camera = null
        texture?.release()
        texture = null
        runCatching { input?.close() }
        input = null
        audio.isSpeakerphoneOn = false
        audio.mode = AudioManager.MODE_NORMAL
    }
}
