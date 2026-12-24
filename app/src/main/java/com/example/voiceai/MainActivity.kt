package com.example.voiceai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

   private val model = "gemini-3.5-flash-lite"
    private val langs = listOf("en-IN", "hi-IN", "kn-IN")
    private var langIdx = 0

    private lateinit var log: TextView
    private lateinit var scroll: ScrollView
    private lateinit var keyBox: EditText
    private lateinit var micBtn: Button
    private lateinit var langBtn: Button
    private lateinit var tts: TextToSpeech
    private var recognizer: SpeechRecognizer? = null
    private val prefs by lazy { getSharedPreferences("p", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
        }
        keyBox = EditText(this).apply {
            hint = "Gemini API key"
            setText(prefs.getString("key", ""))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val saveBtn = Button(this).apply {
            text = "Save key"
            setOnClickListener {
                prefs.edit().putString("key", keyBox.text.toString().trim()).apply()
                append("Key saved.")
            }
        }
        langBtn = Button(this).apply {
            text = "Language: ${langs[0]}"
            setOnClickListener {
                langIdx = (langIdx + 1) % langs.size
                text = "Language: ${langs[langIdx]}"
                tts.language = Locale.forLanguageTag(langs[langIdx])
            }
        }
        log = TextView(this).apply { textSize = 16f }
        scroll = ScrollView(this).apply { addView(log) }
        micBtn = Button(this).apply {
            text = "🎤 Tap to speak"
            textSize = 20f
            setOnClickListener { listen() }
        }

        root.addView(keyBox)
        root.addView(saveBtn)
        root.addView(langBtn)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(micBtn, LinearLayout.LayoutParams(-1, 220))
        setContentView(root)

        tts = TextToSpeech(this, this)
        ActivityCompat.requestPermissions(
            this,
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.CALL_PHONE
            ),
            1
        )
        append("Try: \"open WhatsApp\", \"call Amma\", \"set alarm for 6:30\", \"timer 5 minutes\", \"flashlight on\", \"open Wi-Fi\".")
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) tts.language = Locale.forLanguageTag(langs[langIdx])
    }

    private fun has(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun append(t: String) {
        log.append(t + "\n\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun say(t: String) {
        if (t.isBlank()) return
        append("AI: $t")
        tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, "u")
    }

    // ---------- Listening ----------

    private fun listen() {
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            append("Please allow the microphone permission.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            append("Speech recognition is not available on this phone.")
            return
        }
        tts.stop()
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) { micBtn.text = "Listening…" }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(b: Bundle?) {}
                override fun onEvent(t: Int, b: Bundle?) {}
                override fun onError(e: Int) {
                    micBtn.text = "🎤 Tap to speak"
                    append("Didn't catch that (error $e). Try again.")
                }
                override fun onResults(b: Bundle?) {
                    micBtn.text = "🎤 Tap to speak"
                    val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (t != null) handle(t)
                }
            })
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langs[langIdx])
        }
        recognizer!!.startListening(i)
    }

    // ---------- AI: turn speech into an action ----------

    private fun handle(text: String) {
        append("You: $text")
        if (prefs.getString("key", "").isNullOrEmpty()) {
            append("Add your free Gemini API key first.")
            return
        }
        thread {
            try {
                val j = askGemini(text)
                runOnUiThread { execute(j) }
            } catch (e: Exception) {
                runOnUiThread { append("Error: ${e.message}") }
            }
        }
    }

    private fun askGemini(text: String): JSONObject {
        val key = prefs.getString("key", "") ?: ""
        val prompt = """You control an Android phone. Convert the user's spoken request into JSON with these fields:
action: one of open_app, call, alarm, timer, flashlight, wifi, web, chat
arg: app name, contact name or phone number, search text or URL, "on" or "off" for flashlight, otherwise empty
hour, minute: integers (24-hour clock) for alarm, otherwise 0
seconds: integer for timer, otherwise 0
reply: one short friendly sentence to say back, in the same language as the user.
For general questions use action chat and put the full short answer in reply.
Request: $text"""

        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))

        val conn = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key")
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        conn.outputStream.use { it.write(body.toString().toByteArray()) }

        val ok = conn.responseCode in 200..299
        val resp = (if (ok) conn.inputStream else conn.errorStream).bufferedReader().readText()
        if (!ok) {
            throw Exception(JSONObject(resp).optJSONObject("error")?.optString("message") ?: "HTTP ${conn.responseCode}")
        }
        val out = JSONObject(resp).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
        return JSONObject(out)
    }

    // ---------- Doing the action ----------

    private fun execute(j: JSONObject) {
        val arg = j.optString("arg")
        say(j.optString("reply"))
        when (j.optString("action")) {
            "open_app" -> openApp(arg)
            "call" -> callPerson(arg)
            "alarm" -> start(Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, j.optInt("hour"))
                .putExtra(AlarmClock.EXTRA_MINUTES, j.optInt("minute"))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true))
            "timer" -> start(Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, j.optInt("seconds"))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true))
            "flashlight" -> torch(arg.equals("on", true))
            "wifi" -> start(Intent(Settings.ACTION_WIFI_SETTINGS))
            "web" -> start(Intent(Intent.ACTION_VIEW, Uri.parse(
                if (arg.startsWith("http")) arg
                else "https://www.google.com/search?q=" + Uri.encode(arg))))
        }
    }

    private fun start(i: Intent) {
        try { startActivity(i) } catch (e: Exception) { append("Couldn't do that: ${e.message}") }
    }

    private fun openApp(name: String) {
        val pm = packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val match = pm.queryIntentActivities(main, 0)
            .firstOrNull { it.loadLabel(pm).toString().contains(name, ignoreCase = true) }
        val launch = match?.let { pm.getLaunchIntentForPackage(it.activityInfo.packageName) }
        if (launch == null) append("I couldn't find an app called \"$name\".") else start(launch)
    }

    private fun callPerson(who: String) {
        var number = who.filter { it.isDigit() || it == '+' }
        if (number.length < 5) {
            if (!has(Manifest.permission.READ_CONTACTS)) {
                append("Please allow the contacts permission.")
                return
            }
            val c = contentResolver.query(
                Phone.CONTENT_URI, arrayOf(Phone.NUMBER),
                "${Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$who%"), null
            )
            number = c?.use { if (it.moveToFirst()) it.getString(0) else "" } ?: ""
            if (number.isEmpty()) {
                append("No contact found for \"$who\".")
                return
            }
        }
        val action = if (has(Manifest.permission.CALL_PHONE)) Intent.ACTION_CALL else Intent.ACTION_DIAL
        start(Intent(action, Uri.parse("tel:" + Uri.encode(number))))
    }

    private fun torch(on: Boolean) {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: run { append("No flashlight found."); return }
            cm.setTorchMode(id, on)
        } catch (e: Exception) {
            append("Flashlight error: ${e.message}")
        }
    }

    override fun onDestroy() {
        recognizer?.destroy()
        tts.shutdown()
        super.onDestroy()
    }
}
