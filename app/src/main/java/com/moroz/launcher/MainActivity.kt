package com.moroz.launcher

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Base64
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val otaDir: File by lazy { File(filesDir, "ota") }
    private val otaIndex: File by lazy { File(otaDir, "index.html") }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        setContentView(webView)
        webView.setBackgroundColor(android.graphics.Color.BLACK)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Не даём уйти из лаунчера по внешним ссылкам
                val url = request?.url?.toString() ?: return false
                return !url.startsWith("file://")
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                // Приоритет: OTA-файлы из filesDir, если они есть
                val url = request?.url?.toString() ?: return null
                if (!url.startsWith("file:///android_asset/")) return null
                val rel = url.removePrefix("file:///android_asset/")
                val local = File(otaDir, rel)
                if (local.exists() && local.isFile) {
                    return try {
                        WebResourceResponse(
                            guessMime(rel),
                            "UTF-8",
                            local.inputStream()
                        )
                    } catch (e: Exception) {
                        null
                    }
                }
                return null
            }
        }

        webView.addJavascriptInterface(AppBridge(), "AndroidBridge")

        // Загружаем OTA-версию, если она есть, иначе — встроенную
        val entry = if (otaIndex.exists()) "file://${otaIndex.absolutePath}"
                    else "file:///android_asset/index.html"
        webView.loadUrl(entry)

        // Кнопка «Назад» → JS handleBack()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.handleBack && window.handleBack();", null)
            }
        })
    }

    private fun guessMime(name: String): String = when {
        name.endsWith(".html", true) -> "text/html"
        name.endsWith(".js", true)   -> "application/javascript"
        name.endsWith(".css", true)  -> "text/css"
        name.endsWith(".json", true) -> "application/json"
        name.endsWith(".png", true)  -> "image/png"
        name.endsWith(".jpg", true) || name.endsWith(".jpeg", true) -> "image/jpeg"
        name.endsWith(".svg", true)  -> "image/svg+xml"
        name.endsWith(".woff2", true)-> "font/woff2"
        else -> "application/octet-stream"
    }

    inner class AppBridge {

        /** Все установленные приложения с иконками (base64 PNG) */
        @JavascriptInterface
        fun getApps(): String {
            val pm = packageManager
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            val jsonArray = JSONArray()

            for (app in apps) {
                if (app.packageName == packageName) continue
                if (pm.getLaunchIntentForPackage(app.packageName) == null) continue

                val obj = JSONObject()
                obj.put("name", pm.getApplicationLabel(app).toString())
                obj.put("package", app.packageName)

                try {
                    val icon = pm.getApplicationIcon(app.packageName)
                    val bitmap = Bitmap.createBitmap(
                        icon.intrinsicWidth.coerceAtLeast(48),
                        icon.intrinsicHeight.coerceAtLeast(48),
                        Bitmap.Config.ARGB_8888
                    )
                    val canvas = Canvas(bitmap)
                    icon.setBounds(0, 0, canvas.width, canvas.height)
                    icon.draw(canvas)

                    val stream = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                    val base64 = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
                    obj.put("icon", "data:image/png;base64,$base64")
                } catch (e: Exception) {
                    obj.put("icon", "")
                }
                jsonArray.put(obj)
            }
            return jsonArray.toString()
        }

        @JavascriptInterface
        fun launchApp(packageName: String) {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            }
        }

        @JavascriptInterface
        fun openSettings() {
            val intent = Intent(android.provider.Settings.ACTION_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        }

        /** Уровень заряда батареи устройства (0-100) */
        @JavascriptInterface
        fun getBattery(): Int {
            return try {
                val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            } catch (e: Exception) {
                -1
            }
        }

        /** Уровень заряда Bluetooth-пульта (0-100) или -1 */
        @JavascriptInterface
        fun getRemoteBattery(): Int {
            return try {
                val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                val adapter: BluetoothAdapter = bluetoothManager.adapter ?: return -1
                if (!adapter.isEnabled) return -1
                val paired = adapter.bondedDevices ?: return -1

                for (device in paired) {
                    val dc = device.bluetoothClass?.deviceClass
                    if (dc == android.bluetooth.BluetoothClass.Device.Major.PERIPHERAL) {
                        // API 33+: публичный getBatteryLevel()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            try {
                                val level = device.javaClass.getMethod("getBatteryLevel").invoke(device) as Int
                                if (level in 0..100) return level
                            } catch (_: Exception) {}
                        } else {
                            // Рефлексия для старых версий
                            try {
                                val m = device.javaClass.getMethod("getBatteryLevel")
                                val level = m.invoke(device) as Int
                                if (level in 0..100) return level
                            } catch (_: Exception) {}
                        }
                    }
                }
                -1
            } catch (e: Exception) {
                -1
            }
        }

        /** Вибрация (мс) */
        @JavascriptInterface
        fun vibrate(ms: Int) {
            try {
                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vm.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(ms.toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(ms.toLong())
                }
            } catch (_: Exception) {}
        }

        /** Показать системную клавиатуру (для полей ввода). Возвращает true, если удалось */
        @JavascriptInterface
        fun showKeyboard(): Boolean {
            return try {
                webView.post {
                    webView.requestFocus()
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT)
                }
                true
            } catch (e: Exception) {
                false
            }
        }

        /** Версия APK (versionName) */
        @JavascriptInterface
        fun getAppVersion(): String {
            return try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
            } catch (e: Exception) { "0" }
        }

        /**
         * OTA-обновление HTML: скачивает zip по URL, распаковывает в filesDir/ota,
         * перезагружает WebView. Возвращает true при успехе.
         */
        @JavascriptInterface
        fun downloadOta(zipUrl: String): Boolean {
            return try {
                otaDir.mkdirs()
                val tmp = File(cacheDir, "ota.zip")
                val conn = (URL(zipUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                }
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { out -> input.copyTo(out) }
                }
                conn.disconnect()

                // Распаковка
                ZipInputStream(tmp.inputStream().buffered()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val outFile = File(otaDir, entry.name)
                        // Защита от path traversal
                        if (!outFile.canonicalPath.startsWith(otaDir.canonicalPath)) {
                            entry = zis.nextEntry; continue
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                        }
                        entry = zis.nextEntry
                    }
                }
                tmp.delete()

                runOnUiThread {
                    webView.loadUrl("file://${otaIndex.absolutePath}")
                }
                true
            } catch (e: Exception) {
                false
            }
        }

        /** Сброс OTA — вернуться к встроенной версии из assets */
        @JavascriptInterface
        fun resetOta() {
            try {
                otaDir.deleteRecursively()
                runOnUiThread {
                    webView.loadUrl("file:///android_asset/index.html")
                }
            } catch (_: Exception) {}
        }

        /** Есть ли OTA-версия */
        @JavascriptInterface
        fun hasOta(): Boolean = otaIndex.exists()

        /** Перезагрузить WebView */
        @JavascriptInterface
        fun reload() {
            runOnUiThread { webView.reload() }
        }

        /** Выйти из лаунчера (открыть системный выбор HOME) */
        @JavascriptInterface
        fun exitLauncher() {
            val intent = Intent(android.provider.Settings.ACTION_HOME_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        }

        /** Показать тост нативно (если JS недоступен) */
        @JavascriptInterface
        fun nativeToast(msg: String) {
            runOnUiThread {
                android.widget.Toast.makeText(this@MainActivity, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
}
