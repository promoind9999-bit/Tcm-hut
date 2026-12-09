package top.truecamhd.tvremote

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import dadb.AdbKeyPair
import dadb.Dadb
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Timer
import java.util.TimerTask
import kotlin.concurrent.thread

class TvBridgeService : Service() {
    private var server: LocalTvServer? = null
    private var tunnelProcess: Process? = null
    private var isRunning = true
    private var sleepTimer: Timer? = null

    private val SECRET = "NishamTV2026"
    private val UPDATE_ENDPOINT = "https://daily.truecamhd.top/remote/update_url.php"

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        server = LocalTvServer(8899)
        server?.start()
        startTunnelLoop()
    }

    private fun startForegroundNotification() {
        val channelId = "tv_bridge_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "TV Remote Bridge", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("TrueCam TV Bridge Active")
            .setContentText("Listening for Remote Commands...")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
        startForeground(1, notification)
    }

    private fun runAdbShell(command: String): String {
        val priv = File(filesDir, "adbkey")
        val pub = File(filesDir, "adbkey.pub")
        if (!priv.exists()) AdbKeyPair.generate(priv, pub)
        val keyPair = AdbKeyPair.read(priv, pub)
        Dadb.create("127.0.0.1", 5555, keyPair).use { dadb ->
            return dadb.shell(command).output
        }
    }

    private fun startTunnelLoop() {
        thread {
            val cfBin = File(applicationInfo.nativeLibraryDir, "libcloudflared.so").absolutePath
            var currentUrl = ""
            while (isRunning) {
                try {
                    if (tunnelProcess == null || !tunnelProcess!!.isAlive) {
                        currentUrl = ""
                        val pb = ProcessBuilder(cfBin, "tunnel", "--url", "http://127.0.0.1:8899")
                        pb.redirectErrorStream(true)
                        tunnelProcess = pb.start()
                        val reader = BufferedReader(InputStreamReader(tunnelProcess!!.inputStream))
                        var line: String?
                        val regex = Regex("https://[a-z0-9-]+\\.trycloudflare\\.com")
                        while (reader.readLine().also { line = it } != null && isRunning) {
                            val match = regex.find(line!!)
                            if (match != null && currentUrl.isEmpty()) {
                                currentUrl = match.value
                                syncUrlToServer(currentUrl)
                            }
                        }
                    }
                } catch (_: Exception) {}
                Thread.sleep(10000)
            }
        }
    }

    private fun syncUrlToServer(tunnelUrl: String) {
        thread {
            try {
                val url = URL(UPDATE_ENDPOINT)
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                val body = "key=$SECRET&url=${URLEncoder.encode(tunnelUrl, "UTF-8")}"
                conn.outputStream.use { it.write(body.toByteArray()) }
                conn.inputStream.close()
            } catch (_: Exception) {}
        }
    }

    inner class LocalTvServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val files = HashMap<String, String>()
            try { session.parseBody(files) } catch (_: Exception) {}
            val params = session.parms

            if (params["key"] != SECRET) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Unauthorized!")
            }

            val action = params["action"] ?: ""
            val text = (params["text"] ?: "").trim()
            val minutes = (params["minutes"] ?: "").trim()

            val keys = mapOf(
                "power" to 26, "vol_up" to 24, "vol_down" to 25, "mute" to 164,
                "home" to 3, "back" to 4, "up" to 19, "down" to 20, "left" to 21, "right" to 22, "ok" to 23,
                "play_pause" to 85, "next" to 87, "prev" to 88,
                "vlc_sub" to 175, "vlc_audio" to 170, "vlc_aspect" to 176
            )

            return try {
                when {
                    action == "scan_media" -> {
                        val raw1 = runAdbShell("content query --uri content://media/external/file --projection _data 2>/dev/null")
                        val raw2 = runAdbShell("find /sdcard /storage /mnt/media_rw -maxdepth 5 -type f 2>/dev/null")
                        val allowed = setOf("mp4", "mkv", "avi", "mov", "webm", "ts", "mp3", "m4a", "flac", "wav", "aac")
                        val arr = JSONArray()
                        val seen = HashSet<String>()
                        for (rawLine in (raw1 + "\n" + raw2).split("\n")) {
                            var p = rawLine.trim()
                            if (p.contains("_data=")) p = p.substringAfter("_data=").trim()
                            if (!p.startsWith("/") || p.contains("/Android/") || p.contains("/.")) continue
                            val ext = p.substringAfterLast('.', "").lowercase()
                            if (ext !in allowed) continue
                            val name = File(p).name
                            if (!seen.add(name)) continue
                            val type = if (ext in setOf("mp3", "m4a", "flac", "wav", "aac")) "audio" else "video"
                            arr.put(JSONObject().put("name", name).put("path", p).put("type", type))
                            if (arr.length() >= 120) break
                        }
                        newFixedLengthResponse(Response.Status.OK, "application/json", arr.toString())
                    }
                    action == "play_media" && text.isNotEmpty() -> {
                        val mime = if (minutes == "audio") "audio/*" else "video/*"
                        runAdbShell("am start -a android.intent.action.VIEW -d 'file://$text' -t '$mime' -p org.videolan.vlc")
                        newFixedLengthResponse("Playing in VLC: ${File(text).name}")
                    }
                    action == "vlc_open" -> {
                        runAdbShell("monkey -p org.videolan.vlc -c android.intent.category.LAUNCHER 1")
                        newFixedLengthResponse("VLC Player Opened")
                    }
                    action == "ott" -> {
                        val pkgs = listOf("studio.scillarium.ottnavigator", "ar.tvplayer.tv", "lk.dialog.viu", "com.nst.iptvsmarters")
                        var msg = "OTT App Not Installed"
                        for (pkg in pkgs) {
                            if (runAdbShell("pm path $pkg 2>/dev/null").trim().isNotEmpty()) {
                                runAdbShell("monkey -p $pkg -c android.intent.category.LAUNCHER 1")
                                msg = "OTT App Opened"
                                break
                            }
                        }
                        newFixedLengthResponse(msg)
                    }
                    action == "text" && text.isNotEmpty() -> {
                        val safe = text.replace(" ", "%s").replace("'", "")
                        runAdbShell("input text '$safe'")
                        newFixedLengthResponse("Text Typed!")
                    }
                    action == "cast" && text.isNotEmpty() -> {
                        if (text.contains("youtube.com") || text.contains("youtu.be")) {
                            runAdbShell("am start -a android.intent.action.VIEW -d '$text' -p com.google.android.youtube.tv")
                            newFixedLengthResponse("Casting to YouTube TV!")
                        } else {
                            runAdbShell("am start -a android.intent.action.VIEW -d '$text' -t 'video/*' -p org.videolan.vlc")
                            newFixedLengthResponse("Casting to VLC Player!")
                        }
                    }
                    action == "sleep_timer" -> {
                        val mins = minutes.toIntOrNull() ?: 0
                        sleepTimer?.cancel()
                        if (mins > 0) {
                            sleepTimer = Timer()
                            sleepTimer?.schedule(object : TimerTask() {
                                override fun run() {
                                    try { runAdbShell("input keyevent 223") } catch (_: Exception) {}
                                }
                            }, mins * 60 * 1000L)
                            newFixedLengthResponse("Sleep Timer: ${mins}m Set!")
                        } else {
                            newFixedLengthResponse("Sleep Timer Cancelled")
                        }
                    }
                    keys.containsKey(action) -> {
                        runAdbShell("input keyevent ${keys[action]}")
                        newFixedLengthResponse("${action.uppercase()} Executed")
                    }
                    action == "youtube" -> {
                        runAdbShell("monkey -p com.google.android.youtube.tv -c android.intent.category.LAUNCHER 1")
                        newFixedLengthResponse("YouTube Opened")
                    }
                    action == "netflix" -> {
                        runAdbShell("monkey -p com.netflix.ninja -c android.intent.category.LAUNCHER 1")
                        newFixedLengthResponse("Netflix Opened")
                    }
                    action == "settings" -> {
                        runAdbShell("am start -a android.settings.SETTINGS")
                        newFixedLengthResponse("Settings Opened")
                    }
                    else -> newFixedLengthResponse("Unknown Command")
                }
            } catch (e: Exception) {
                newFixedLengthResponse("ADB Error: ${e.message}")
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        tunnelProcess?.destroy()
        server?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
