package top.truecamhd.tvremote

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this).apply {
            text = "📺 TrueCam TV Bridge Running...\n\nTV තිරයේ 'Allow USB Debugging' ආවොත් Always Allow දී OK කරන්න."
            textSize = 18f
            setPadding(50, 80, 50, 40)
        }
        setContentView(tv)

        val serviceIntent = Intent(this, TvBridgeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        // Trigger initial ADB pairing popup
        thread {
            try {
                val priv = File(filesDir, "adbkey")
                val pub = File(filesDir, "adbkey.pub")
                if (!priv.exists()) AdbKeyPair.generate(priv, pub)
                val keyPair = AdbKeyPair.read(priv, pub)
                Dadb.create("127.0.0.1", 5555, keyPair).use { dadb ->
                    dadb.shell("echo connected")
                }
                runOnUiThread {
                    tv.append("\n\n✅ ADB Connected Successfully!")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tv.append("\n\n⚠️ ADB Waiting for Permission: ${e.message}")
                }
            }
        }
    }
}
