package com.nihad.offlinechat

import android.Manifest.permission.*
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.*
import android.view.View
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val client by lazy { Nearby.getConnectionsClient(this) }
    private val serviceId = "com.nihad.offlinechat"
    private val strategy = Strategy.P2P_POINT_TO_POINT
    private var peer: String? = null
    private val names = HashMap<Long, String>()
    private val incoming = HashMap<Long, Payload>()
    private val call by lazy { Call(this, client) }
    private lateinit var remote: ImageView
    private lateinit var nameBox: EditText
    private lateinit var log: TextView
    private lateinit var status: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(32, 32, 32, 32)
        }
        nameBox = EditText(this).apply { hint = "আপনার নাম" }
        status = TextView(this).apply { text = "সংযোগ নেই" }
        log = TextView(this).apply { textSize = 16f; setTextIsSelectable(true) }
        val message = EditText(this).apply { hint = "মেসেজ লিখুন" }
        fun button(label: String, action: () -> Unit) =
            Button(this).apply { text = label; setOnClickListener { action() } }

        root.addView(nameBox)
        root.addView(button("অপেক্ষা করুন (ফোন ১)") { host() })
        root.addView(button("খুঁজুন (ফোন ২)") { search() })
        root.addView(status)
        remote = ImageView(this).apply { visibility = View.GONE }
        root.addView(button("অডিও কল") { invite("audio") })
        root.addView(button("ভিডিও কল") { invite("video") })
        root.addView(button("কল কাটুন") { send("E|"); endCall() })
        root.addView(remote, LinearLayout.LayoutParams(-1, 0, 2f))
        root.addView(ScrollView(this).apply { addView(log) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(message)
        root.addView(button("পাঠান") {
            val id = peer
            val text = message.text.toString().take(5000)
            if (id != null && text.isNotBlank()) {
                client.sendPayload(id, Payload.fromBytes("T|$text".toByteArray()))
                add("আমি: $text")
                message.setText("")
            }
        })
        root.addView(button("ফাইল পাঠান") {
            if (peer != null) startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 2)
        })
        setContentView(root)
        requestPermissions(permissions(), 1)
    }

    private fun permissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT <= 32) list += listOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) list += listOf(BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        if (Build.VERSION.SDK_INT >= 33) list += NEARBY_WIFI_DEVICES
        list += listOf(RECORD_AUDIO, CAMERA)
        return list.toTypedArray()
    }

    private fun myName() = nameBox.text.toString().ifBlank { Build.MODEL }
    private fun add(line: String) = log.append("$line\n")

    private fun send(text: String) {
        peer?.let { client.sendPayload(it, Payload.fromBytes(text.toByteArray())) }
    }

    private fun allowed(p: String) = checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun invite(type: String) {
        if (peer != null) { send("C|$type"); add("কল করা হচ্ছে...") }
    }

    private fun startCall(video: Boolean) {
        val id = peer ?: return
        if (!allowed(RECORD_AUDIO) || (video && !allowed(CAMERA))) {
            add("মাইক্রোফোন/ক্যামেরার permission দিন")
            send("E|")
            return
        }
        if (video) remote.visibility = View.VISIBLE
        call.start(id, video)
    }

    private fun endCall() {
        call.stop()
        remote.setImageDrawable(null)
        remote.visibility = View.GONE
    }

    override fun onStop() {
        send("E|")
        endCall()
        super.onStop()
    }

    private fun reset() {
        endCall()
        client.stopAllEndpoints()
        client.stopAdvertising()
        client.stopDiscovery()
        peer = null
    }

    private fun host() {
        reset()
        status.text = "অপেক্ষা করছি..."
        client.startAdvertising(myName(), serviceId, lifecycle,
            AdvertisingOptions.Builder().setStrategy(strategy).build())
            .addOnFailureListener { status.text = "সমস্যা: ${it.message}" }
    }

    private fun search() {
        reset()
        status.text = "খুঁজছি..."
        client.startDiscovery(serviceId, object : EndpointDiscoveryCallback() {
            override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
                client.stopDiscovery()
                client.requestConnection(myName(), id, lifecycle)
                    .addOnFailureListener { status.text = "সমস্যা: ${it.message}" }
            }
            override fun onEndpointLost(id: String) {}
        }, DiscoveryOptions.Builder().setStrategy(strategy).build())
            .addOnFailureListener { status.text = "সমস্যা: ${it.message}" }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            AlertDialog.Builder(this@MainActivity)
                .setTitle("${info.endpointName} এর সাথে যুক্ত হবেন?")
                .setMessage("দুই ফোনে কোড মিলছে কি না দেখুন: ${info.authenticationDigits}")
                .setPositiveButton("হ্যাঁ") { _, _ -> client.acceptConnection(id, payloads) }
                .setNegativeButton("না") { _, _ -> client.rejectConnection(id) }
                .setCancelable(false)
                .show()
        }
        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            if (result.status.isSuccess) {
                peer = id
                client.stopAdvertising()
                status.text = "যুক্ত হয়েছে"
            } else status.text = "সংযোগ হয়নি"
        }
        override fun onDisconnected(id: String) {
            peer = null
            endCall()
            status.text = "সংযোগ বিচ্ছিন্ন"
        }
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            if (payload.type == Payload.Type.FILE) {
                incoming[payload.id] = payload
                return
            }
            if (payload.type == Payload.Type.STREAM) {
                call.play(payload.asStream()!!.asInputStream())
                return
            }
            val bytes = payload.asBytes() ?: return
            if (bytes.size > 2 && bytes[0] == 'V'.code.toByte()) {
                call.frame(bytes)?.let { remote.setImageBitmap(it) }
                return
            }
            val parts = String(bytes).split("|", limit = 3)
            if (parts[0] == "C") {
                val video = parts[1] == "video"
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(if (video) "ভিডিও কল আসছে" else "অডিও কল আসছে")
                    .setPositiveButton("ধরুন") { _, _ -> send("A|${parts[1]}"); startCall(video) }
                    .setNegativeButton("কাটুন") { _, _ -> send("E|") }
                    .show()
                return
            }
            if (parts[0] == "A") { startCall(parts[1] == "video"); return }
            if (parts[0] == "E") { endCall(); add("কল শেষ"); return }
            if (parts[0] == "T") add("বন্ধু: ${parts.drop(1).joinToString("|")}")
            else if (parts.size == 3) names[parts[1].toLong()] = parts[2].replace("/", "_")
        }
        override fun onPayloadTransferUpdate(id: String, u: PayloadTransferUpdate) {
            if (u.totalBytes > 100_000) status.text = "ফাইল: ${u.bytesTransferred * 100 / u.totalBytes}%"
            if (u.status == PayloadTransferUpdate.Status.FAILURE) add("ট্রান্সফার ব্যর্থ হয়েছে")
            if (u.status == PayloadTransferUpdate.Status.SUCCESS) {
                val file = incoming.remove(u.payloadId) ?: return
                save(file.asFile()?.asUri() ?: return, names.remove(u.payloadId) ?: "file_${u.payloadId}")
            }
        }
    }

    private fun save(source: Uri, name: String) = thread {
        val result = try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val target = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
            contentResolver.openInputStream(source)!!.use { input ->
                contentResolver.openOutputStream(target)!!.use { input.copyTo(it) }
            }
            runCatching { contentResolver.delete(source, null, null) }
            "Downloads ফোল্ডারে সেভ হয়েছে: $name"
        } catch (e: Exception) {
            "সেভ করা যায়নি: ${e.message}"
        }
        runOnUiThread { add(result) }
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        val id = peer ?: return
        if (request != 2 || result != RESULT_OK) return
        try {
            var name = "file"
            contentResolver.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            }
            val payload = Payload.fromFile(contentResolver.openFileDescriptor(uri, "r")!!)
            client.sendPayload(id, Payload.fromBytes("F|${payload.id}|$name".toByteArray()))
            client.sendPayload(id, payload)
            add("ফাইল পাঠানো হচ্ছে: $name")
        } catch (e: Exception) {
            add("ফাইল খোলা যায়নি: ${e.message}")
        }
    }

    override fun onDestroy() {
        reset()
        super.onDestroy()
    }
}
