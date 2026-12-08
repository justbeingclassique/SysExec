package com.sysexec.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var menuLayout: LinearLayout
    private lateinit var viewer: ImageView
    private lateinit var senderStatus: TextView
    private lateinit var senderButton: Button
    private lateinit var ipInput: EditText

    @Volatile
    private var receiving = false
    private var socket: Socket? = null

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val svc = Intent(this, MirrorService::class.java)
                    .putExtra(MirrorService.EXTRA_CODE, result.resultCode)
                    .putExtra(MirrorService.EXTRA_DATA, result.data)
                startForegroundService(svc)
                senderButton.postDelayed({ refreshSender() }, 600)
            } else {
                Toast.makeText(this, "Screen capture was not allowed", Toast.LENGTH_SHORT).show()
            }
        }

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { launchCapturePrompt() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (receiving) {
                    disconnect()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        refreshSender()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = android.widget.FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#0B0F14"))

        menuLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
        }

        fun title(t: String, size: Float, color: String = "#FFFFFF") = TextView(this).apply {
            text = t
            textSize = size
            setTextColor(Color.parseColor(color))
            typeface = Typeface.DEFAULT_BOLD
        }

        fun body(t: String) = TextView(this).apply {
            text = t
            textSize = 14f
            setTextColor(Color.parseColor("#9AA7B5"))
            setPadding(0, dp(4), 0, dp(12))
        }

        menuLayout.addView(title("SysExec", 32f))
        menuLayout.addView(body("Mirror one Android phone onto another over Wi-Fi."))

        // Sender card
        menuLayout.addView(title("Phone A: Sender", 18f, "#4FC3F7").also { it.setPadding(0, dp(24), 0, 0) })
        senderStatus = body("Not sharing")
        menuLayout.addView(senderStatus)
        senderButton = Button(this).apply {
            setOnClickListener { onSenderClicked() }
        }
        menuLayout.addView(senderButton)

        // Receiver card
        menuLayout.addView(title("Phone B: Receiver", 18f, "#81C784").also { it.setPadding(0, dp(32), 0, 0) })
        menuLayout.addView(body("Enter the IP address shown on Phone A."))
        ipInput = EditText(this).apply {
            hint = "e.g. 192.168.1.23"
            setHintTextColor(Color.parseColor("#5C6B7A"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_PHONE
            setText(getPreferences(Context.MODE_PRIVATE).getString("ip", ""))
        }
        menuLayout.addView(ipInput)
        menuLayout.addView(Button(this).apply {
            text = "Connect"
            setOnClickListener { connect() }
        })

        viewer = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }

        root.addView(menuLayout, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(viewer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
    }

    // ---------- Sender ----------

    private fun onSenderClicked() {
        if (MirrorService.running) {
            startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
            senderButton.postDelayed({ refreshSender() }, 600)
        } else if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchCapturePrompt()
        }
    }

    private fun launchCapturePrompt() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun refreshSender() {
        if (MirrorService.running) {
            senderStatus.text = "Sharing. Your IP: ${localIp() ?: "unknown"}"
            senderButton.text = "Stop sharing"
        } else {
            senderStatus.text = "Not sharing. Your IP: ${localIp() ?: "not on Wi-Fi"}"
            senderButton.text = "Start sharing this screen"
        }
    }

    private fun localIp(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }
                ?.hostAddress
        } catch (e: Exception) {
            null
        }
    }

    // ---------- Receiver ----------

    private fun connect() {
        val ip = ipInput.text.toString().trim()
        if (ip.isEmpty()) {
            Toast.makeText(this, "Enter Phone A's IP address", Toast.LENGTH_SHORT).show()
            return
        }
        getPreferences(Context.MODE_PRIVATE).edit().putString("ip", ip).apply()

        receiving = true
        menuLayout.visibility = View.GONE
        viewer.visibility = View.VISIBLE
        viewer.setImageBitmap(null)

        thread(name = "sysexec-receiver") {
            var error: String? = null
            try {
                val s = Socket()
                socket = s
                s.connect(InetSocketAddress(ip, MirrorService.PORT), 5000)
                val input = DataInputStream(BufferedInputStream(s.getInputStream()))
                while (receiving) {
                    val len = input.readInt()
                    if (len <= 0 || len > 8_000_000) throw IllegalStateException("Bad frame")
                    val buf = ByteArray(len)
                    input.readFully(buf)
                    val bmp: Bitmap? = BitmapFactory.decodeByteArray(buf, 0, len)
                    if (bmp != null) runOnUiThread { if (receiving) viewer.setImageBitmap(bmp) }
                }
            } catch (e: Exception) {
                if (receiving) error = "Connection lost: ${e.message ?: "unknown error"}"
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                runOnUiThread {
                    if (receiving) {
                        disconnect()
                        if (error != null) Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun disconnect() {
        receiving = false
        try { socket?.close() } catch (_: Exception) {}
        viewer.visibility = View.GONE
        menuLayout.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        receiving = false
        try { socket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }
}
