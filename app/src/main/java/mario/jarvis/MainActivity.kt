package mario.jarvis

import android.Manifest.permission.*
import android.annotation.SuppressLint
import android.app.Activity
import android.content.*
import android.media.*
import android.media.audiofx.PresetReverb
import android.net.Uri
import android.os.*
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.telephony.*
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.*
import java.io.File

class MainActivity : Activity(), TextToSpeech.OnInitListener {
    lateinit var web: WebView
    lateinit var tts: TextToSpeech
    var sr: SpeechRecognizer? = null
    val h = Handler(Looper.getMainLooper())
    var voiceIdx = 0; var pitch = 0.8f; var echo = true

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "Android")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(web)
        tts = TextToSpeech(this, this)
        requestAll()
        val rc = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getStringExtra(TelephonyManager.EXTRA_STATE) == TelephonyManager.EXTRA_STATE_RINGING) {
                    val n = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: ""
                    js("incoming", JSONObject().put("num", n).put("name", nameOf(n)).toString())
                }
            }
        }
        val f = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rc, f, Context.RECEIVER_EXPORTED) else registerReceiver(rc, f)
    }

    fun requestAll() = requestPermissions(arrayOf(RECORD_AUDIO, CALL_PHONE, ANSWER_PHONE_CALLS, READ_PHONE_STATE,
        READ_PHONE_NUMBERS, READ_CALL_LOG, SEND_SMS, READ_SMS, READ_CONTACTS), 1)

    override fun onInit(s: Int) { tts.language = java.util.Locale.FRANCE }

        fun js(ev: String, data: String) {
        web.post { web.evaluateJavascript("onNative('$ev',${JSONObject.quote(data)})", null) }
        }

    fun nameOf(n: String): String {
        if (n.isEmpty()) return ""
        try {
            val u = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(n))
            contentResolver.query(u, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) return it.getString(0)
            }
        } catch (e: Exception) {}
        return n
    }

    // Voix + écho + réverbération
    fun say(t: String) {
        val f = File(cacheDir, "s${System.nanoTime()}.wav")
        tts.setPitch(pitch); tts.setSpeechRate(0.95f)
        val v = tts.voices.filter { it.locale.language == "fr" }.sortedBy { it.name }
        if (v.isNotEmpty()) tts.voice = v[voiceIdx % v.size]
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String?) {}
            override fun onError(u: String?) { js("state", "idle") }
            override fun onDone(u: String?) { h.post { play(f) } }
        })
        tts.synthesizeToFile(t, null, f, "u")
    }

    fun play(f: File) {
        try {
            js("state", "speaking")
            val m = MediaPlayer().apply { setDataSource(f.path); prepare() }
            val r = PresetReverb(0, 0).apply { preset = PresetReverb.PRESET_LARGEHALL; enabled = true }
            m.attachAuxEffect(r.id); m.setAuxEffectSendLevel(1f)
            m.setOnCompletionListener { it.release(); r.release(); js("state", "idle") }
            m.start()
            if (echo) {
                val e = MediaPlayer().apply { setDataSource(f.path); prepare(); setVolume(0.3f, 0.3f) }
                e.setOnCompletionListener { it.release() }
                h.postDelayed({ e.start() }, 220)
            }
        } catch (e: Exception) { js("state", "idle") }
    }

    fun listen(lang: String) = h.post {
        sr?.destroy(); sr = SpeechRecognizer.createSpeechRecognizer(this)
        sr!!.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle?) = js("heard",
                b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: "")
            override fun onError(e: Int) = js("heard", "")
            override fun onReadyForSpeech(p: Bundle?) = js("state", "listening")
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
        })
        sr!!.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true))
    }

    inner class Bridge {
        @JavascriptInterface fun speak(t: String) = say(t)
        @JavascriptInterface fun listen(lang: String) = this@MainActivity.listen(lang)
        @JavascriptInterface fun perms() = requestAll()
        @JavascriptInterface fun cfg(v: Int, p: Float, e: Boolean) { voiceIdx = v; pitch = p; echo = e }

        @JavascriptInterface fun status(): String {
            val o = JSONObject(); val arr = JSONArray()
            o.put("battery", getSystemService(BatteryManager::class.java)
                .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            try {
                getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList?.forEach { i ->
                    val t = getSystemService(TelephonyManager::class.java).createForSubscriptionId(i.subscriptionId)
                    val net = when (t.dataNetworkType) {
                        TelephonyManager.NETWORK_TYPE_NR -> "5G"; TelephonyManager.NETWORK_TYPE_LTE -> "4G"
                        TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSPA,
                        TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
                        TelephonyManager.NETWORK_TYPE_HSPAP -> "3G"
                        TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
                        else -> "--" }
                    arr.put(JSONObject().put("slot", i.simSlotIndex).put("op", i.carrierName.toString())
                        .put("num", i.number ?: "").put("net", net)
                        .put("sig", if (Build.VERSION.SDK_INT >= 29) t.signalStrength?.level ?: 0 else 0))
                }
            } catch (e: SecurityException) {}
            return o.put("sims", arr).toString()
        }

        @JavascriptInterface fun find(name: String): String {
            try {
                contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$name%"), null)?.use {
                    if (it.moveToFirst()) return it.getString(0)
                }
            } catch (e: Exception) {}
            return ""
        }

        @JavascriptInterface fun call(n: String, slot: Int) {
            val tm = getSystemService(TelecomManager::class.java); val b = Bundle()
            tm.callCapablePhoneAccounts.getOrNull(slot)?.let { b.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
            tm.placeCall(Uri.fromParts("tel", n, null), b)
        }
        @JavascriptInterface fun hangup() { getSystemService(TelecomManager::class.java).endCall() }
        @JavascriptInterface fun answer() { getSystemService(TelecomManager::class.java).acceptRingingCall() }

        @JavascriptInterface fun sms(n: String, text: String, slot: Int): Boolean = try {
            val id = getSystemService(SubscriptionManager::class.java)
                .getActiveSubscriptionInfoForSimSlotIndex(slot)?.subscriptionId ?: SubscriptionManager.getDefaultSmsSubscriptionId()
            val sm = (if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java) else SmsManager.getDefault())
                .createForSubscriptionId(id)
            sm.sendMultipartTextMessage(n, null, sm.divideMessage(text), null, null); true
        } catch (e: Exception) { false }

        @JavascriptInterface fun readSms(): String {
            val a = JSONArray()
            try {
                contentResolver.query(Uri.parse("content://sms/inbox"), arrayOf("address", "body"), null, null, "date DESC")?.use {
                    var k = 0
                    while (it.moveToNext() && k++ < 3) a.put(JSONObject().put("num", it.getString(0))
                        .put("name", nameOf(it.getString(0))).put("body", it.getString(1)))
                }
            } catch (e: Exception) {}
            return a.toString()
        }

        @JavascriptInterface fun openApp(name: String): Boolean {
            val pk = mapOf("whatsapp" to "com.whatsapp", "facebook" to "com.facebook.katana",
                "youtube" to "com.google.android.youtube", "messenger" to "com.facebook.orca",
                "telegram" to "org.telegram.messenger", "instagram" to "com.instagram.android",
                "camera" to "com.android.camera", "chrome" to "com.android.chrome")[name] ?: return false
            val i = packageManager.getLaunchIntentForPackage(pk) ?: return false
            startActivity(i); return true
        }

        @JavascriptInterface fun volume(d: Int) = getSystemService(AudioManager::class.java).adjustStreamVolume(
            AudioManager.STREAM_MUSIC, if (d > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)

        @JavascriptInterface fun brightness(d: Int): Boolean {
            if (!Settings.System.canWrite(this@MainActivity)) {
                startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))); return false
            }
            val c = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, (c + d * 40).coerceIn(10, 255)); return true
        }

        // Android 10+ interdit l'activation directe du Wi-Fi : on ouvre le panneau système.
        @JavascriptInterface fun wifi() { startActivity(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)) }
    }
}

