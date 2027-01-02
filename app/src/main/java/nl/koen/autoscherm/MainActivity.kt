package nl.koen.autoscherm

import android.app.Activity
import android.Manifest
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.ContactsContract
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.widget.FrameLayout
import android.speech.tts.TextToSpeech
import android.location.Location
import android.view.GestureDetector
import android.view.MotionEvent
import android.widget.LinearLayout
import android.location.LocationListener
import android.location.LocationManager
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        const val PREFS = "autoscherm"
        private const val SPOTIFY = "com.spotify.music"
        private const val MAPS = "com.google.android.apps.maps"
        const val EXTRA_LISTEN = "listen"
        const val EXTRA_CAR_START = "car_start"

        /** Staat het autoscherm nu in beeld?  */
        @Volatile
        var visible = false
        private const val REQ_SPEECH = 41
        private const val REQ_CONTACTS = 42
        private const val REQ_PERMS = 43
        private const val DEFAULT_LAT = 52.3
        private const val DEFAULT_LON = 5.3
        private const val RELEASES_URL = "https://api.github.com/repos/KoenGoed/Carplay/releases/latest"
    }

    private data class AppDef(
        val label: String,
        val packages: List<String>,
        val tileId: Int?,
        val spoken: List<String>,
    )

    private val apps = listOf(
        AppDef("Spotify", listOf(SPOTIFY), null, listOf("spotify")),
        AppDef("Maps", listOf(MAPS), R.id.tileMaps, listOf("maps", "kaart", "navigatie")),
        AppDef("Flitsmeister", listOf("com.flitsmeister.fmnew", "nl.flitsmeister.android"), R.id.tileFlits,
            listOf("flitsmeister", "flits meister", "flitser")),
        AppDef("WhatsApp", listOf("com.whatsapp", "com.whatsapp.w4b"), R.id.tileWhatsapp,
            listOf("whatsapp", "whats app", "wats app", "watsapp")),
    )

    private lateinit var prefs: SharedPreferences
    private lateinit var sessionManager: MediaSessionManager
    private val handler = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var listenerAdded = false
    private var tts: TextToSpeech? = null
    private var pendingCall: String? = null
    private var downloadId = -1L
    private var lastUpdateCheck = 0L

    // Terugknop pas weghalen als het autoscherm echt in beeld blijft.
    // (Na een spraakopdracht wordt het scherm heel even 'hervat' terwijl de andere app al opent;
    // toen werd de knop meteen weer weggehaald. Dat was de bug.)
    private val stopBubble = Runnable { stopService(Intent(this, BubbleService::class.java)) }

    private lateinit var clock: TextView
    private lateinit var battery: TextView
    private lateinit var flitsTile: View
    private lateinit var flitsIcon: ImageView
    private lateinit var flitsBig: TextView
    private lateinit var flitsSmall: TextView
    private lateinit var trackTitle: TextView
    private lateinit var trackArtist: TextView
    private lateinit var albumArt: ImageView
    private lateinit var mediaHint: TextView
    private lateinit var btnPlay: ImageButton
    private lateinit var updateBanner: TextView
    private lateinit var speedValue: TextView
    private lateinit var speedLimit: TextView
    private lateinit var destCarInfo: TextView

    // Snelheid en maximumsnelheid
    private val locationListener = LocationListener { loc: Location -> onLocation(loc) }
    private var locating = false
    private var lastSaved = 0L
    private var limitLookupBusy = false
    private var lastLimitLoc: Location? = null
    private var lastLimitTime = 0L
    private var currentLimit: Int? = null
    private var currentSpeed: Int? = null
    private var limitFailed = false

    // Scherm alleen aan houden tijdens de rit; daarna mag het gewoon uit (accu)
    private val carListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "car_connected") runOnUiThread { applyDriving() }
    }

    // Nachtstand
    private var nightOn: Boolean? = null

    // Tabbladen
    private lateinit var pages: List<View>
    private var currentTab = 0
    private lateinit var gestures: GestureDetector

    private val clockTick = object : Runnable {
        override fun run() {
            val now = Date()
            clock.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
            showBattery()
            showFlits()
            applyNight()
            handler.postDelayed(this, 10_000)
        }
    }

    private val sessionsChanged =
        MediaSessionManager.OnActiveSessionsChangedListener { list -> pickController(list) }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = updateMedia()
        override fun onPlaybackStateChanged(state: PlaybackState?) = updateMedia()
        override fun onSessionDestroyed() {
            controller = null
            updateMedia()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        sessionManager = getSystemService(MediaSessionManager::class.java)

        clock = findViewById(R.id.clock)
        battery = findViewById(R.id.battery)
        flitsTile = findViewById(R.id.flitsTile)
        flitsIcon = findViewById(R.id.flitsIcon)
        flitsBig = findViewById(R.id.flitsBig)
        flitsSmall = findViewById(R.id.flitsSmall)
        trackTitle = findViewById(R.id.trackTitle)
        trackArtist = findViewById(R.id.trackArtist)
        albumArt = findViewById(R.id.albumArt)
        mediaHint = findViewById(R.id.mediaHint)
        btnPlay = findViewById(R.id.btnPlay)
        updateBanner = findViewById(R.id.updateBanner)
        speedValue = findViewById(R.id.speedValue)
        speedLimit = findViewById(R.id.speedLimit)
        destCarInfo = findViewById(R.id.destCarInfo)
        findViewById<View>(R.id.destCar).setOnClickListener { walkToCar() }

        setupTiles()
        setupDestinations()
        setupMediaButtons()
        setupVoice()
        setupUpdates()
        setupTabs()
        setupRouteSettings()
        handleListenExtra(intent)
        handleCarStart(intent)
        findViewById<TextView>(R.id.versionInfo).text =
            try { "Golf versie " + packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "" }
        prefs.registerOnSharedPreferenceChangeListener(carListener)
        cleanupOldFiles()
        askPermissions()
    }

    /**
     * Eén keer alle toestemmingen vragen die nog ontbreken:
     * carkit herkennen, snelheid en parkeerplek (locatie), en spraak (microfoon, contacten).
     */
    private fun askPermissions() {
        val wanted = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.RECORD_AUDIO,
        )
        if (Build.VERSION.SDK_INT >= 31) wanted += Manifest.permission.BLUETOOTH_CONNECT
        val missing = wanted.filter { !hasPerm(it) }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleListenExtra(intent)
        handleCarStart(intent)
    }

    override fun onResume() {
        super.onResume()
        // Terug in het autoscherm: zwevende knop weg
        visible = true
        handler.removeCallbacks(stopBubble)
        handler.postDelayed(stopBubble, 1200)
        checkCarKit()
        applyDriving()
        startLocation()
        MediaListener.onFlitsChanged = { showFlits() }
        showFlits()
        refreshCarTile()
        refreshSettingsInfo()
        applyNight()
        handler.post(clockTick)
        connectMedia()
        hideSystemBars()
        if (System.currentTimeMillis() - lastUpdateCheck > 15 * 60_000) checkForUpdate()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(clockTick)
        handler.removeCallbacks(stopBubble)
        visible = false
        stopLocation()
        MediaListener.onFlitsChanged = null
        cancelListening()
    }

    /** Terugknop van de telefoon: eerst terug naar het hoofdscherm. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (currentTab != 0) showTab(0) else moveTaskToBack(true)
    }

    private fun inCar() = prefs.getBoolean("car_connected", false)

    /** Controleert of de carkit echt verbonden is, voor als de telefoon het (los)koppelen niet doorgaf. */
    private fun checkCarKit() {
        val out = getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val wanted = prefs.getString("car_bt_name", null) ?: CarConnectReceiver.DEFAULT_CAR_NAME
        val connected = out.any { it.productName?.toString()?.trim().equals(wanted.trim(), ignoreCase = true) }
        val justConnected = System.currentTimeMillis() - prefs.getLong("car_start_time", 0L) < 30_000
        if (connected && !inCar()) prefs.edit().putBoolean("car_connected", true).apply()
        else if (out.isEmpty() && inCar() && !justConnected) prefs.edit().putBoolean("car_connected", false).apply()
    }

    /** Tijdens de rit blijft het scherm aan. Is de carkit los, dan gaat het scherm vanzelf uit en stopt de gps. */
    private fun applyDriving() {
        if (inCar()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (visible) startLocation()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (locating) stopLocation()
        }
    }

    /** Het spraakmodel van "Hey Golf" (40 MB) is niet meer nodig. */
    private fun cleanupOldFiles() {
        Thread {
            try {
                filesDir.listFiles()?.filter { it.name.startsWith("vosk-model") }?.forEach { it.deleteRecursively() }
            } catch (ignored: Exception) { }
        }.start()
    }

    private fun showBattery() {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        val pct = level * 100 / scale
        battery.text = "Accu $pct%"
        battery.setTextColor(if (pct <= 20) 0xFFFF6B5E.toInt() else getColor(R.color.muted))
    }

    // ---------- Flitsmeister op het hoofdscherm ----------

    private fun showFlits() {
        val alert = MediaListener.flits()
        val warning = alert?.isWarning == true
        when {
            !hasNotificationAccess() -> {
                flitsBig.text = "Flitsmeister"
                flitsSmall.text = "Tik onderaan op de oranje tekst om dit aan te zetten"
            }
            alert == null -> {
                flitsBig.text = "Flitsmeister"
                flitsSmall.text = "Geen melding. Staat hij aan?"
            }
            warning -> {
                val big = alert.distance ?: alert.lines.first()
                flitsBig.text = big
                flitsSmall.text = alert.lines.filter { it != big }.distinct().take(2).joinToString(", ")
            }
            alert.justPassed -> {
                flitsBig.text = "Net gepasseerd"
                flitsSmall.text = alert.lines.first()
            }
            else -> {
                flitsBig.text = "Flitsmeister"
                flitsSmall.text = if (alert.question) "Staat aan, geen melding" else alert.lines.firstOrNull { !it.startsWith("Flitsmeister", true) } ?: "Staat aan, geen melding"
            }
        }
        val ink = getColor(if (warning) R.color.amber_ink else R.color.fg)
        flitsTile.setBackgroundResource(if (warning) R.drawable.bg_warning else R.drawable.bg_card)
        flitsIcon.setColorFilter(ink)
        flitsBig.setTextColor(ink)
        flitsBig.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, if (warning && alert?.distance != null) 48f else 26f)
        flitsSmall.setTextColor(if (warning) ink else getColor(R.color.muted))
        flitsSmall.maxLines = if (warning) 1 else 2
    }

    override fun onDestroy() {
        super.onDestroy()
        if (listenerAdded) sessionManager.removeOnActiveSessionsChangedListener(sessionsChanged)
        controller?.unregisterCallback(mediaCallback)
        tts?.shutdown()
        recognizer?.destroy()
        prefs.unregisterOnSharedPreferenceChangeListener(carListener)
        releaseFocus()
        choiceDialog?.dismiss()
        try { unregisterReceiver(downloadDone) } catch (ignored: Exception) { }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN)
    }

    // ---------- App-tegels ----------

    private fun setupTiles() {
        for (app in apps) {
            val tile = findViewById<View>(app.tileId ?: continue)
            tile.contentDescription = app.label
            val intent = launchIntentFor(app)
            val pkg = intent?.component?.packageName ?: intent?.`package`
            if (pkg != null) {
                try {
                    tile.findViewById<ImageView>(R.id.tileIcon)
                        .setImageDrawable(packageManager.getApplicationIcon(pkg))
                } catch (ignored: Exception) { }
            } else {
                tile.alpha = 0.45f
            }
            tile.setOnClickListener { openApp(app) }
        }
        flitsTile.setOnClickListener { apps.firstOrNull { it.label == "Flitsmeister" }?.let { openApp(it) } }
        albumArt.setOnClickListener { apps.firstOrNull { it.label == "Spotify" }?.let { openApp(it) } }
    }

    @Suppress("DEPRECATION")
    private fun launchIntentFor(app: AppDef): Intent? {
        for (p in app.packages) {
            packageManager.getLaunchIntentForPackage(p)?.let { return it }
        }
        // Valt terug op zoeken op naam, voor het geval de pakketnaam anders is
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val match = packageManager.queryIntentActivities(main, 0).firstOrNull {
            it.loadLabel(packageManager).toString().contains(app.label, ignoreCase = true)
        } ?: return null
        return packageManager.getLaunchIntentForPackage(match.activityInfo.packageName)
    }

    private fun openApp(app: AppDef) {
        val intent = launchIntentFor(app)
        if (intent == null) {
            Toast.makeText(this, "${app.label} is niet geïnstalleerd", Toast.LENGTH_SHORT).show()
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=" + Uri.encode(app.label))))
            } catch (ignored: Exception) { }
            return
        }
        launchWithBubble(intent)
    }

    private fun launchWithBubble(intent: Intent) {
        if (!Settings.canDrawOverlays(this) && !prefs.getBoolean("askedOverlay", false)) {
            AlertDialog.Builder(this)
                .setTitle("Terugknop aanzetten?")
                .setMessage("Dan zie je in Maps, Flitsmeister en WhatsApp een rond knopje. Eén tik en je bent terug in je autoscherm.\n\nZet bij de volgende stap 'Golf' aan en ga daarna terug.")
                .setPositiveButton("Aanzetten") { _, _ ->
                    prefs.edit().putBoolean("askedOverlay", true).apply()
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Niet nu") { _, _ ->
                    prefs.edit().putBoolean("askedOverlay", true).apply()
                    startOther(intent)
                }
                .show()
            return
        }
        startOther(intent)
    }

    private fun startOther(intent: Intent) {
        if (Settings.canDrawOverlays(this)) {
            try {
                startForegroundService(Intent(this, BubbleService::class.java))
            } catch (ignored: Exception) { }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (ignored: Exception) {
            Toast.makeText(this, "Kon de app niet openen", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- Vaste bestemmingen ----------

    private fun setupDestinations() {
        bindDestination(R.id.destHome, R.id.destHomeAddr, "dest_home", null, "Thuis")
        bindDestination(R.id.destWork, R.id.destWorkAddr, "dest_work", R.id.destWorkName, "Werk")
    }

    /** Naam van de tweede vaste plek; die kies je zelf (bijv. Werk, School, Stage). */
    private fun workName() = prefs.getString("dest_work_name", null)?.takeIf { it.isNotBlank() } ?: "Werk"

    private fun bindDestination(boxId: Int, addrId: Int, key: String, nameId: Int?, defaultName: String) {
        val box = findViewById<View>(boxId)
        val addrView = findViewById<TextView>(addrId)
        val nameView = nameId?.let { findViewById<TextView>(it) }
        fun name() = if (nameView != null) workName() else defaultName
        fun refresh() {
            nameView?.text = name()
            addrView.text = prefs.getString(key, null)?.takeIf { it.isNotBlank() } ?: "Lang indrukken om in te stellen"
        }
        refresh()
        box.setOnClickListener {
            val addr = prefs.getString(key, null)
            if (addr.isNullOrBlank()) editDestination(key, name(), nameView != null) { refresh() } else navigateTo(addr)
        }
        box.setOnLongClickListener {
            editDestination(key, name(), nameView != null) { refresh() }
            true
        }
    }

    private fun editDestination(key: String, name: String, nameEditable: Boolean, done: () -> Unit) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val form = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameInput = EditText(this).apply {
            setText(name)
            hint = "Naam, bijv. Werk of School"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val addrInput = EditText(this).apply {
            setText(prefs.getString(key, ""))
            hint = "Straat en plaats"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS
        }
        if (nameEditable) form.addView(nameInput)
        form.addView(addrInput)
        AlertDialog.Builder(this)
            .setTitle(if (nameEditable) "Plek wijzigen" else "Adres voor $name")
            .setView(form)
            .setPositiveButton("Opslaan") { _, _ ->
                val edit = prefs.edit().putString(key, addrInput.text.toString().trim())
                if (nameEditable) edit.putString("dest_work_name", nameInput.text.toString().trim())
                edit.apply()
                done()
            }
            .setNegativeButton("Annuleren", null)
            .show()
    }

    private fun navigateTo(address: String) {
        val nav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(address))).setPackage(MAPS)
        if (nav.resolveActivity(packageManager) != null) {
            launchWithBubble(nav)
        } else {
            Toast.makeText(this, "Google Maps is niet geïnstalleerd", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- Muziek (Spotify) ----------

    private fun hasNotificationAccess(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.contains(packageName)
    }

    private fun connectMedia() {
        if (!hasNotificationAccess()) {
            mediaHint.visibility = View.VISIBLE
            trackTitle.text = "Muziek"
            trackArtist.text = "Knoppen werken al, titel zie je na het aanzetten"
            return
        }
        mediaHint.visibility = View.GONE
        val component = ComponentName(this, MediaListener::class.java)
        try {
            if (!listenerAdded) {
                sessionManager.addOnActiveSessionsChangedListener(sessionsChanged, component, handler)
                listenerAdded = true
            }
            pickController(sessionManager.getActiveSessions(component))
        } catch (ignored: SecurityException) {
            mediaHint.visibility = View.VISIBLE
        }
    }

    private fun pickController(list: List<MediaController>?) {
        val chosen = list?.firstOrNull { it.packageName == SPOTIFY } ?: list?.firstOrNull()
        if (chosen?.sessionToken == controller?.sessionToken && chosen != null) {
            updateMedia()
            return
        }
        controller?.unregisterCallback(mediaCallback)
        controller = chosen
        chosen?.registerCallback(mediaCallback, handler)
        updateMedia()
    }

    private fun updateMedia() {
        val c = controller
        val meta = c?.metadata
        if (meta == null) {
            if (hasNotificationAccess()) {
                trackTitle.text = "Niets aan het spelen"
                trackArtist.text = "Druk op afspelen om Spotify te starten"
            }
            albumArt.setImageResource(R.drawable.ic_music)
            btnPlay.setImageResource(R.drawable.ic_play)
            return
        }
        trackTitle.text = meta.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "Onbekend nummer"
        trackArtist.text = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: ""
        val art = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
        if (art != null) albumArt.setImageBitmap(art) else albumArt.setImageResource(R.drawable.ic_music)
        btnPlay.setImageResource(if (isPlaying()) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun isPlaying() = controller?.playbackState?.state == PlaybackState.STATE_PLAYING

    private fun setupMediaButtons() {
        mediaHint.setOnClickListener {
            Toast.makeText(this, "Zet 'Golf' aan en ga terug", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        findViewById<ImageButton>(R.id.btnPrev).setOnClickListener {
            controller?.transportControls?.skipToPrevious() ?: sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
        findViewById<ImageButton>(R.id.btnNext).setOnClickListener {
            controller?.transportControls?.skipToNext() ?: sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        }
        btnPlay.setOnClickListener {
            val c = controller
            when {
                c == null -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                isPlaying() -> c.transportControls.pause()
                else -> c.transportControls.play()
            }
        }
    }

    private fun sendMediaKey(code: Int) {
        val audio = getSystemService(AudioManager::class.java)
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    // ---------- Spraakbesturing ----------

    private val speechAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun setupVoice() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("nl", "NL")
                tts?.setAudioAttributes(speechAttrs)
            }
        }
        tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) { handler.post { spoken(utteranceId) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { handler.post { spoken(utteranceId) } }
        })
        findViewById<ImageButton>(R.id.btnMic).setOnClickListener { if (listening) cancelListening() else { retried = false; pendingConfirm = null; startListening() } }
        setupVoicePanel()
        loadContactNames()
        // Alvast klaarzetten, dan begint het luisteren sneller
        if (SpeechRecognizer.isRecognitionAvailable(this)) recognizer = SpeechRecognizer.createSpeechRecognizer(this)
    }

    // --- Muziek even stil tijdens spraak ---

    private var focusRequest: AudioFocusRequest? = null

    /** pauseMusic = true: muziek pauzeert (tijdens luisteren). false: muziek wordt alleen zachter. */
    private fun holdFocus(pauseMusic: Boolean) {
        SpeedVolume.busy = true
        if (focusRequest != null) return
        val req = AudioFocusRequest.Builder(
            if (pauseMusic) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        ).setAudioAttributes(speechAttrs).setOnAudioFocusChangeListener { }.build()
        getSystemService(AudioManager::class.java).requestAudioFocus(req)
        focusRequest = req
    }

    /** Geeft het geluid terug, dan speelt Spotify vanzelf verder. */
    private fun releaseFocus() {
        restoreVolume()
        focusRequest?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        focusRequest = null
        SpeedVolume.busy = false
    }

    private fun spoken(id: String?) {
        when (id) {
            "say" -> if (!listening && tts?.isSpeaking != true) releaseFocus()
            "ask" -> if (pendingChoice != null || pendingConfirm != null) startListening()
            "again" -> startListening()
        }
    }

    private var savedVolume: Int? = null

    /** Spraak van de app altijd goed hoorbaar: mediavolume tijdelijk naar minstens 85%. */
    private fun boostVolume() {
        if (savedVolume != null) return
        val audio = getSystemService(AudioManager::class.java)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val loud = Math.round(max * 0.85f)
        savedVolume = now
        if (now < loud) {
            try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, loud, 0) } catch (ignored: Exception) { }
        }
    }

    /** Terug naar jouw eigen volume voordat de muziek weer begint. */
    private fun restoreVolume() {
        val v = savedVolume ?: return
        savedVolume = null
        try { getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, v, 0) } catch (ignored: Exception) { }
    }

    private fun speak(text: String, id: String) {
        boostVolume()
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f)
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, id)
    }

    private fun say(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        holdFocus(pauseMusic = false)
        speak(text, "say")
        TestLog.add(this, "GOLF zei: $text")
    }

    /** Iets vragen en daarna meteen luisteren naar het antwoord. */
    private fun ask(text: String, id: String = "ask") {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        holdFocus(pauseMusic = true)
        speak(text, id)
        TestLog.add(this, "GOLF vroeg: $text")
    }

    /** Muziekopdrachten pas uitvoeren nadat het geluid is teruggegeven. */
    private fun music(action: () -> Unit) {
        releaseFocus()
        handler.postDelayed({ action() }, 450)
    }

    // --- Luisteren in de app zelf, zonder het Google-venster dat kon blijven hangen ---

    private var recognizer: SpeechRecognizer? = null
    private var listening = false

    // Voor de microfoontest en het testlogboek
    private var testMode = false
    private var lastPartial = ""
    private var loudest = -99f
    private var listenStart = 0L

    // Bij twijfel vraagt Golf "Bedoel je ...?"
    private var pendingConfirm: Command? = null
    private var retried = false
    private var contactNames: List<String> = emptyList()
    private lateinit var voicePanel: TextView

    private val listenTimeout = Runnable {
        if (listening) {
            recognizer?.cancel()
            endListening()
            heardNothing("te lang gewacht")
        }
    }

    private fun setupVoicePanel() {
        val d = resources.displayMetrics.density
        voicePanel = TextView(this).apply {
            setBackgroundResource(R.drawable.bg_warning)
            setTextColor(getColor(R.color.amber_ink))
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding((24 * d).toInt(), (18 * d).toInt(), (24 * d).toInt(), (18 * d).toInt())
            elevation = 20 * d
            visibility = View.GONE
            setOnClickListener { cancelListening() }
        }
        val lp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            setMargins((20 * d).toInt(), 0, (20 * d).toInt(), (112 * d).toInt())
        }
        findViewById<FrameLayout>(android.R.id.content).addView(voicePanel, lp)
    }

    private var readyAfter = 0L

    /** Kort piepje: vanaf nu luistert Golf, zonder dat je naar het scherm hoeft te kijken. */
    private fun beep() {
        try {
            val tone = android.media.ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 80)
            handler.postDelayed({ tone.release() }, 300)
        } catch (ignored: Exception) { }
    }

    /** Oranje = praat nu. Grijs = nog even wachten. */
    private fun showVoice(text: String, ready: Boolean = true) {
        voicePanel.setBackgroundResource(if (ready) R.drawable.bg_warning else R.drawable.bg_tile)
        voicePanel.setTextColor(getColor(if (ready) R.color.amber_ink else R.color.muted))
        voicePanel.text = text
        voicePanel.visibility = View.VISIBLE
    }

    private fun handleListenExtra(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_LISTEN, false) == true) {
            intent.removeExtra(EXTRA_LISTEN)
            handler.postDelayed({ startListening() }, 400)
        }
    }

    private fun startListening() {
        if (listening) return
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_PERMS)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            legacyListen()
            return
        }
        tts?.stop()
        holdFocus(pauseMusic = true)
        listening = true
        showVoice("Wacht even…", ready = false)
        handler.removeCallbacks(listenTimeout)
        handler.postDelayed(listenTimeout, 12_000)
        lastPartial = ""
        loudest = -99f
        listenStart = System.currentTimeMillis()
        // Alleen wachten als er nog muziek speelt; anders meteen beginnen
        val wait = if (getSystemService(AudioManager::class.java).isMusicActive) 250L else 0L
        handler.postDelayed({ if (listening) beginRecognizer() }, wait)
    }

    private fun beginRecognizer() {
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also { recognizer = it }
        r.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                readyAfter = System.currentTimeMillis() - listenStart
                showVoice("Praat nu")
                voicePanel.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                if (inCar()) beep()
            }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) { if (rmsdB > loudest) loudest = rmsdB }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() { showVoice("Even denken…", ready = false) }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partial: Bundle?) {
                partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let { lastPartial = it; showVoice(it) }
            }
            override fun onResults(results: Bundle?) {
                if (!listening) return
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().filter { it.isNotBlank() }
                endListening()
                if (list.isEmpty()) heardNothing("leeg antwoord") else heard(list)
            }
            override fun onError(error: Int) {
                if (!listening) return
                endListening()
                when {
                    // Wel tekst gehoord maar geen eindantwoord: die tekst niet weggooien
                    lastPartial.isNotBlank() -> heard(listOf(lastPartial))
                    error == SpeechRecognizer.ERROR_CLIENT -> { testMode = false; releaseFocus() }
                    else -> heardNothing("fout $error")
                }
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "nl-NL")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        // Android 13+: namen uit je contacten krijgen voorrang (helpt bij bijv. Goedegebuure)
        if (Build.VERSION.SDK_INT >= 33 && contactNames.isNotEmpty()) {
            val hints = ArrayList(contactNames.take(300) + apps.map { it.label })
            intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, hints)
        }
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            endListening()
            say("Spraakherkenning lukte niet")
        }
    }

    private fun endListening() {
        listening = false
        handler.removeCallbacks(listenTimeout)
        voicePanel.visibility = View.GONE
    }

    private fun loudness() = "volume ${if (loudest < -90) "onbekend" else String.format(Locale.US, "%.1f", loudest)}, " +
            "klaar na $readyAfter ms, ${(System.currentTimeMillis() - listenStart) / 1000} s, ${currentSpeed ?: 0} km/u"

    private fun heard(list: List<String>) {
        TestLog.add(this, "SPRAAK gehoord: ${list.joinToString(" | ")} (${loudness()})")
        if (testMode) finishVoiceTest(list.first()) else handleCommand(list.first(), list)
    }

    private fun heardNothing(reason: String) {
        TestLog.add(this, "SPRAAK niets verstaan: $reason (${loudness()})")
        when {
            testMode -> finishVoiceTest(null)
            !retried -> { retried = true; ask("Zeg het nog eens", "again") }
            else -> { retried = false; pendingConfirm = null; say("Sorry, dat verstond ik niet") }
        }
    }

    /** Microfoontest: laat alleen zien wat Golf hoorde en voert niets uit. */
    private fun startVoiceTest() {
        if (listening) return
        testMode = true
        startListening()
        if (!listening && SpeechRecognizer.isRecognitionAvailable(this)) testMode = false
    }

    private fun finishVoiceTest(text: String?) {
        testMode = false
        releaseFocus()
        val b = AlertDialog.Builder(this).setTitle("Microfoontest")
        if (text == null) {
            b.setMessage("Ik hoorde niets. Praat iets harder of houd de telefoon dichterbij en probeer het nog eens.")
                .setPositiveButton("Oké", null)
        } else {
            b.setMessage("Ik hoorde:\n\n\"$text\"\n\nKlopt dat?")
                .setPositiveButton("Ja") { _, _ -> TestLog.add(this, "MICROFOONTEST klopte") }
                .setNegativeButton("Nee") { _, _ -> TestLog.add(this, "MICROFOONTEST klopte niet") }
        }
        b.show()
    }

    private fun showTestLog() {
        val text = TestLog.read(this)
        val pad = (18 * resources.displayMetrics.density).toInt()
        val view = TextView(this).apply {
            this.text = text.ifBlank { "Nog leeg. Rijd een keer met Flitsmeister aan en geef een paar spraakopdrachten." }
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(view) }
        val b = AlertDialog.Builder(this).setTitle("Testlogboek").setView(scroll).setNegativeButton("Sluiten", null)
        if (text.isNotBlank()) {
            b.setPositiveButton("Delen") { _, _ ->
                startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Testlogboek delen"))
            }
            b.setNeutralButton("Wissen") { _, _ -> TestLog.clear(this) }
        }
        b.show()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun cancelListening() {
        pendingConfirm = null
        testMode = false
        if (!listening) return
        try { recognizer?.cancel() } catch (ignored: Exception) { }
        endListening()
        releaseFocus()
    }

    /** Reserve als de telefoon geen losse spraakherkenning heeft: het Google-venster. */
    private fun legacyListen() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "nl-NL")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        try {
            holdFocus(pauseMusic = true)
            startActivityForResult(i, REQ_SPEECH)
        } catch (e: ActivityNotFoundException) {
            say("Spraakherkenning is niet beschikbaar. Installeer of update de Google-app.")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SPEECH) {
            val list = if (resultCode == RESULT_OK)
                data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS).orEmpty().filter { it.isNotBlank() } else emptyList()
            if (list.isNotEmpty()) heard(list) else { testMode = false; releaseFocus() }
        }
    }

    private fun cleanCommand(raw: String) = raw.lowercase(Locale("nl", "NL")).trim().trimEnd('.', '!', '?')
        .replace(Regex("^((hey|hé|he|hee)[ ,]+)?golf[ ,!.]*"), "").trim()

    /** Vertaalt wat je zegt naar een actie. */
    private fun handleCommand(raw: String, alternatives: List<String> = listOf(raw)) {
        // Antwoord op "welke Tom bedoel je?"
        pendingChoice?.let { choices ->
            if (resolveChoice(cleanCommand(raw), alternatives, choices)) return
        }

        // Antwoord op "Bedoel je ...?"
        val waiting = pendingConfirm
        pendingConfirm = null
        if (waiting != null) {
            if (alternatives.any { Understand.isYes(it) }) { retried = false; execute(waiting); return }
            if (alternatives.any { Understand.isNo(it) } && alternatives.first().split(" ").size <= 3) {
                retried = false
                say("Oké, dan niet")
                return
            }
        }

        // "Nee laat maar": niets doen
        if (Understand.isNever(raw)) {
            retried = false
            say("Oké")
            return
        }

        val result = Understand(workName()).parse(alternatives)
        when {
            result == null -> { retried = false; say("Dat ken ik nog niet: $raw") }
            result.score >= Understand.SURE -> { retried = false; execute(result.command) }
            else -> confirm(result.command)
        }
    }

    private fun confirm(command: Command) {
        pendingConfirm = command
        ask("Bedoel je ${command.vraag}?")
    }

    private fun execute(command: Command) {
        TestLog.add(this, "GOLF doet: ${command.vraag}")
        when (command) {
            Command.StopNavigation -> stopNavigation()
            Command.Pause -> music { controller?.transportControls?.pause() ?: sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE) }
            Command.Play -> music { controller?.transportControls?.play() ?: sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY) }
            Command.Next -> music { controller?.transportControls?.skipToNext() ?: sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT) }
            Command.Previous -> music { controller?.transportControls?.skipToPrevious() ?: sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS) }
            is Command.Repeat -> setRepeat(command.on)
            Command.Louder -> music { changeVolume(true) }
            Command.Softer -> music { changeVolume(false) }
            is Command.Night -> {
                prefs.edit().putString("night_mode", command.mode).apply()
                nightOn = null
                applyNight()
                say(when (command.mode) { "on" -> "Nachtstand aan"; "off" -> "Nachtstand uit"; else -> "Nachtstand automatisch" })
            }
            Command.FindCar -> walkToCar()
            is Command.Call -> callContact(command.name, command.others)
            Command.FastestHome -> fastestHome()
            Command.GoHome -> navigateSaved("dest_home", "Thuis")
            Command.GoWork -> navigateSaved("dest_work", workName())
            is Command.GoTo -> { say("Route naar ${command.place}"); navigateTo(command.place) }
            is Command.Traffic -> tellTraffic(command.road, command.place)
            is Command.Roadworks -> tellRoadworks(command.road, command.place)
            is Command.Distance -> tellDistance(command.place)
            is Command.OpenApp -> {
                say("${command.label} wordt geopend")
                apps.firstOrNull { it.label == command.label }?.let { openApp(it) }
            }
            is Command.PlaySearch -> playSearch(command.query)
        }
    }

    private fun changeVolume(up: Boolean) {
        when (SpeedVolume.nudge(this, up)) {
            SpeedVolume.Result.AT_MAX -> say("Je telefoon staat al op het hardst. Zet je radio iets hoger.")
            SpeedVolume.Result.BLOCKED -> say("Je telefoon houdt het volume tegen. Zet straks de volumelimiet uit in de instellingen van je telefoon.")
            SpeedVolume.Result.OK -> Unit
        }
    }

    /** Spotify vragen om het nummer te herhalen (of daarmee te stoppen). */
    private fun setRepeat(on: Boolean) {
        val c = controller
        if (c == null) {
            say("Er speelt nu geen muziek")
            return
        }
        val custom = c.playbackState?.customActions.orEmpty()
        TestLog.add(this, "SPOTIFY knoppen: " + custom.joinToString(" | ") { "${it.name} (${it.action})" }.ifEmpty { "geen" })
        val button = custom.firstOrNull { Regex("repeat|herhaal", RegexOption.IGNORE_CASE).containsMatchIn("${it.name} ${it.action}") }
        music {
            if (button != null) c.transportControls.sendCustomAction(button, null)
            else c.transportControls.sendCustomAction(
                "android.support.v4.media.session.action.SET_REPEAT_MODE",
                Bundle().apply { putInt("android.support.v4.media.session.action.ARGUMENT_REPEAT_MODE", if (on) 1 else 0) },
            )
        }
    }

    // --- Vragen over files en afstand (TomTom) ---

    private fun minutes(s: Int) = (s + 30) / 60
    private fun minuteText(s: Int) = minutes(s).coerceAtLeast(1).let { if (it == 1) "1 minuut" else "$it minuten" }

    /** Waar je nu bent, of je werkadres als er geen recente plek is. Netwerkaanroep. */
    private fun startPoint(key: String): TomTom.Point {
        val last = LocationStore.last(this)
        if (last != null && System.currentTimeMillis() - last.time < 15 * 60_000) return TomTom.Point(last.lat, last.lon)
        val work = prefs.getString("dest_work", null)?.takeIf { it.isNotBlank() }
        return work?.let { TomTom.geocode(this, key, it) } ?: throw IllegalStateException("Geen startpunt")
    }

    /** Vraagt iets op bij TomTom en zegt het antwoord, met een duidelijke uitleg als het mislukt. */
    private fun askTomTom(work: (String) -> String) {
        val key = TomTom.key(this)
        if (key == null) {
            say("Stel eerst bij Instellen je TomTom-sleutel in, dan kan ik dat opzoeken.")
            return
        }
        holdFocus(pauseMusic = false)
        showVoice("Even opzoeken…", ready = false)
        Thread {
            val answer = try {
                work(key)
            } catch (e: TomTom.HttpError) {
                TestLog.add(this, "TOMTOM fout ${e.code}")
                if (e.code == 403) "Je TomTom-sleutel mag dit niet opvragen. Zet op de site van TomTom ook de Traffic API aan."
                else "TomTom geeft nu geen antwoord. Probeer het zo nog eens."
            } catch (e: Exception) {
                TestLog.add(this, "TOMTOM mislukt: ${e.message}")
                "Het opzoeken lukte niet. Controleer je internet."
            }
            runOnUiThread {
                if (!listening) voicePanel.visibility = View.GONE
                say(answer)
            }
        }.start()
    }

    private fun tellTraffic(road: String?, place: String?) = askTomTom { key ->
        val center = if (place != null) TomTom.geocode(this, key, place) else startPoint(key)
        if (center == null) return@askTomTom "Ik kan $place niet vinden"
        val jams = TomTom.jams(key, center, if (road != null) 45.0 else 8.0)
            .filter { road == null || it.roads.any { r -> r.replace(" ", "").equals(road, true) } }
        val where = when {
            road != null -> "op de $road bij jou in de buurt"
            place != null -> "rond ${place.replaceFirstChar { it.uppercase() }}"
            else -> "bij jou in de buurt"
        }
        val files = jams.filter { it.delaySeconds >= 60 }
        val closed = if (road != null) jams.filter { it.closed } else emptyList()
        fun spot(j: TomTom.Jam) = listOf(j.from, j.to).filter { it.isNotEmpty() }.distinct().joinToString(" en ")
        buildString {
            if (files.isEmpty()) append("Geen files $where.")
            else {
                append(if (files.size == 1) "Er staat 1 file $where." else "Er staan ${files.size} files $where.")
                files.take(2).forEach { j ->
                    val s = spot(j)
                    append(if (s.isEmpty()) " Vertraging ${minuteText(j.delaySeconds)}." else " Tussen $s, ${minuteText(j.delaySeconds)} vertraging.")
                }
            }
            closed.firstOrNull()?.let { append(" Let op, er is een afsluiting" + (spot(it).takeIf { s -> s.isNotEmpty() }?.let { s -> " tussen $s" } ?: "") + ".") }
        }
    }

    private fun tellRoadworks(road: String?, place: String?) = askTomTom { key ->
        val center = (if (place != null) TomTom.geocode(this, key, place) else startPoint(key)) ?: return@askTomTom "Ik kan $place niet vinden"
        val works = TomTom.jams(key, center, if (road != null) 45.0 else 8.0)
            .filter { it.works && (road == null || it.roads.any { r -> r.replace(" ", "").equals(road, true) }) }
        val where = road?.let { "op de $it bij jou in de buurt" } ?: place?.let { "rond ${it.replaceFirstChar { c -> c.uppercase() }}" } ?: "bij jou in de buurt"
        if (works.isEmpty()) return@askTomTom "Ik zie geen wegwerkzaamheden $where."
        val spots = works.map { listOf(it.from, it.to).filter { t -> t.isNotEmpty() }.distinct().joinToString(" en ") }.filter { it.isNotEmpty() }.distinct().take(2)
        (if (works.size == 1) "Er is op 1 plek wegwerk $where." else "Er is op ${works.size} plekken wegwerk $where.") +
                if (spots.isEmpty()) "" else " Onder andere tussen " + spots.joinToString(", en tussen ") + "."
    }

    private fun tellDistance(place: String) = askTomTom { key ->
        val name = place.replaceFirstChar { it.uppercase() }
        val dest = TomTom.geocode(this, key, place) ?: return@askTomTom "Ik kan $name niet vinden"
        val r = TomTom.route(key, listOf(startPoint(key), dest)) ?: return@askTomTom "Ik vind geen route naar $name"
        val km = if (r.meters < 10_000) String.format(Locale("nl", "NL"), "%.1f", r.meters / 1000.0) else "${(r.meters + 500) / 1000}"
        "$name is $km kilometer rijden, ongeveer ${minuteText(r.seconds)}." +
                if (r.delaySeconds >= 120) " Daar zit ${minuteText(r.delaySeconds)} file in." else ""
    }

    private fun stopNavigation() {
        if (MediaListener.stopNavigation()) {
            say("Navigatie gestopt")
        } else {
            say("Ik kon de navigatie niet zelf stoppen. Ik open Maps, tik daar op het kruisje.")
            apps.firstOrNull { it.label == "Maps" }?.let { app -> handler.postDelayed({ openApp(app) }, 2500) }
        }
    }

    private fun navigateSaved(key: String, name: String) {
        val addr = prefs.getString(key, null)
        if (addr.isNullOrBlank()) {
            say("Er is nog geen adres voor $name. Houd die knop lang ingedrukt om het in te stellen.")
        } else {
            say("Route naar ${name.lowercase()}")
            navigateTo(addr)
        }
    }

    private fun playSearch(query: String) {
        val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .setPackage(SPOTIFY)
            .putExtra(SearchManager.QUERY, query)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        if (i.resolveActivity(packageManager) == null) {
            say("Spotify is niet geïnstalleerd")
            return
        }
        music {
            startOther(i)
            // Spotify springt naar voren; na een paar seconden terug naar het autoscherm
            handler.postDelayed({ bringToFront() }, 3500)
        }
    }

    private fun hasPerm(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun callContact(spokenName: String, alternatives: List<String> = emptyList()) {
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) {
            pendingCall = spokenName
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE), REQ_CONTACTS)
            return
        }
        val found = findContacts((listOf(spokenName) + alternatives).distinct())
        if (found.isEmpty()) {
            say("Ik kan $spokenName niet vinden in je contacten")
            return
        }
        // Meerdere mensen die even goed passen (bijv. drie keer Tom): zelf laten kiezen
        val top = found.first().third
        val close = found.filter { it.third >= top - 0.04 }.take(6)
        if (close.size > 1) {
            askWhichContact(spokenName, close.map { it.first to it.second })
            return
        }
        val best = found.first()
        if (best.third < 0.8) {
            confirm(Command.Call(best.first))
            return
        }
        dial(best.first, best.second)
    }

    private fun dial(name: String, number: String) {
        say("Ik bel $name")
        val uri = Uri.parse("tel:" + Uri.encode(number))
        val call = if (hasPerm(Manifest.permission.CALL_PHONE)) Intent(Intent.ACTION_CALL, uri) else Intent(Intent.ACTION_DIAL, uri)
        handler.postDelayed({ startOther(call) }, 1200)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            startLocation()
            loadContactNames()
            return
        }
        if (requestCode != REQ_CONTACTS) return
        val name = pendingCall ?: return
        pendingCall = null
        if (hasPerm(Manifest.permission.READ_CONTACTS)) callContact(name)
        else say("Zonder toegang tot je contacten kan ik niet bellen")
    }

    /** Namen uit je contacten, zodat de spraakherkenning ze beter herkent. */
    private fun loadContactNames() {
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) return
        Thread {
            val names = mutableSetOf<String>()
            try {
                contentResolver.query(
                    ContactsContract.Contacts.CONTENT_URI,
                    arrayOf(ContactsContract.Contacts.DISPLAY_NAME),
                    "${ContactsContract.Contacts.HAS_PHONE_NUMBER} = 1", null, null
                )?.use { c -> while (c.moveToNext()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { names += it } }
            } catch (ignored: Exception) { }
            runOnUiThread { contactNames = names.toList() }
        }.start()
    }

    // --- Namen vergelijken, ook als de spraakherkenning ze net iets anders verstaat ---

    private fun plain(s: String) = java.text.Normalizer.normalize(s.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ").trim()

    /** Hoe het klinkt: Nederlandse klanken gelijkgetrokken en zonder spaties. */
    private fun sound(s: String): String {
        var x = plain(s).replace(" ", "")
        listOf("sch" to "s", "ch" to "g", "ij" to "ei", "y" to "ei", "uu" to "u", "ee" to "e", "oo" to "o",
            "aa" to "a", "dt" to "t", "ph" to "f", "c" to "k", "z" to "s", "v" to "f", "ou" to "au", "th" to "t")
            .forEach { (a, b) -> x = x.replace(a, b) }
        return x.replace(Regex("(.)\\1+"), "$1")
    }

    private fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return 1.0 - prev[b.length].toDouble() / maxOf(a.length, b.length)
    }

    private fun nameScore(contact: String, spoken: String): Double {
        val c = plain(contact)
        val s = plain(spoken)
        if (c.isEmpty() || s.isEmpty()) return 0.0
        if (c == s) return 1.0
        val cWords = c.split(" ")
        val sWords = s.split(" ")
        if (cWords.first() == s) return 0.97            // alleen voornaam gezegd
        val whole = similarity(sound(c), sound(s))
        val perWord = sWords.map { w -> cWords.maxOf { similarity(sound(it), sound(w)) } }.average()
        val prefix = if (s.length >= 3 && sound(c).startsWith(sound(s))) 0.9 else 0.0
        return maxOf(whole, perWord * 0.97, prefix)
    }

    /** Zoekt het contact dat het best past bij wat je zei. Kent ook mama/papa-varianten. */
    private fun findContacts(spokenNames: List<String>): List<Triple<String, String, Double>> {
        val aliases = mapOf(
            "mama" to listOf("mama", "mam", "moeder", "mams", "ma"),
            "mam" to listOf("mam", "mama", "moeder", "mams", "ma"),
            "moeder" to listOf("moeder", "mama", "mam"),
            "papa" to listOf("papa", "pap", "vader", "paps", "pa"),
            "pap" to listOf("pap", "papa", "vader", "paps", "pa"),
            "vader" to listOf("vader", "papa", "pap"),
        )
        val wanted = spokenNames.flatMap { n -> aliases[plain(n)] ?: listOf(n) }.filter { it.isNotBlank() }.distinct()
        if (wanted.isEmpty()) return emptyList()

        val byName = linkedMapOf<String, Triple<String, String, Double>>()
        val cursor = contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            null, null, null
        ) ?: return emptyList()
        try {
            while (cursor.moveToNext()) {
                val display: String = cursor.getString(0) ?: ""
                val number: String = cursor.getString(1) ?: ""
                if (display.isBlank() || number.isBlank()) continue
                // Wat je eerst zei telt iets zwaarder dan de andere varianten
                val score = wanted.mapIndexed { i, w -> nameScore(display, w) - i * 0.01 }.max()
                // Eén regel per persoon, ook als iemand meerdere nummers heeft
                val known = byName[display]
                if (score >= 0.62 && (known == null || score > known.third)) byName[display] = Triple(display, number, score)
            }
        } finally {
            cursor.close()
        }
        return byName.values.sortedByDescending { it.third }
    }

    // --- Kiezen als meerdere contacten passen ---

    private var pendingChoice: List<Pair<String, String>>? = null
    private var choiceDialog: AlertDialog? = null

    private fun askWhichContact(spoken: String, choices: List<Pair<String, String>>) {
        pendingChoice = choices
        val d = resources.displayMetrics.density
        val adapter = object : android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, choices.mapIndexed { i, c -> "${i + 1}.  ${c.first}" }) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    textSize = 24f
                    minHeight = (64 * d).toInt()
                    setPadding((24 * d).toInt(), 0, (24 * d).toInt(), 0)
                }
        }
        choiceDialog?.dismiss()
        choiceDialog = AlertDialog.Builder(this)
            .setTitle("Wie wil je bellen?")
            .setAdapter(adapter) { _, which -> chooseContact(which) }
            .setNegativeButton("Annuleren") { _, _ -> clearChoice(); cancelListening(); releaseFocus() }
            .setOnCancelListener { clearChoice(); cancelListening(); releaseFocus() }
            .show()
        val name = spoken.replaceFirstChar { it.uppercase() }
        Toast.makeText(this, "Tik op een naam of zeg welke", Toast.LENGTH_SHORT).show()
        holdFocus(pauseMusic = true)
        speak("Ik heb ${choices.size} keer $name gevonden. Welke bedoel je? Zeg de achternaam, of de eerste, de tweede.", "ask")
    }

    private fun clearChoice() {
        pendingChoice = null
        choiceDialog = null
    }

    private fun chooseContact(index: Int) {
        val choices = pendingChoice ?: return
        val pick = choices.getOrNull(index) ?: return
        cancelListening()
        choiceDialog?.dismiss()
        clearChoice()
        dial(pick.first, pick.second)
    }

    /** Begrijpt "de tweede", "nummer 3", of (een deel van) de naam. */
    private fun resolveChoice(t: String, alternatives: List<String>, choices: List<Pair<String, String>>): Boolean {
        if (Regex("\\b(annuleer|annuleren|laat maar|stop|niemand)\\b").containsMatchIn(t)) {
            choiceDialog?.dismiss(); clearChoice()
            say("Oké, ik bel niet")
            return true
        }
        val ordinals = listOf(
            Regex("\\b(eerste|een|één|1)\\b"), Regex("\\b(tweede|twee|2)\\b"), Regex("\\b(derde|drie|3)\\b"),
            Regex("\\b(vierde|vier|4)\\b"), Regex("\\b(vijfde|vijf|5)\\b"), Regex("\\b(zesde|zes|6)\\b"),
        )
        ordinals.forEachIndexed { i, r ->
            if (i < choices.size && r.containsMatchIn(t)) { chooseContact(i); return true }
        }
        val heard = (listOf(t) + alternatives.map { cleanCommand(it) }).distinct()
        val scored = choices.mapIndexed { i, c ->
            i to heard.maxOf { h -> maxOf(nameScore(c.first, h), plain(c.first).split(" ").drop(1).joinToString(" ").let { last -> if (last.isEmpty()) 0.0 else similarity(sound(last), sound(h)) }) }
        }.sortedByDescending { it.second }
        val best = scored.first()
        if (best.second >= 0.6 && (scored.size == 1 || best.second - scored[1].second > 0.05)) {
            chooseContact(best.first); return true
        }
        say("Dat verstond ik niet. Tik op de naam die je wilt bellen.")
        return true
    }

    // ---------- Updates ----------

    private val downloadDone = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            if (id == downloadId) installDownloaded(id)
        }
    }

    private fun setupUpdates() {
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(downloadDone, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(downloadDone, filter)
        }
        updateBanner.visibility = View.GONE
    }

    private fun currentVersion(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun checkForUpdate() {
        lastUpdateCheck = System.currentTimeMillis()
        Thread {
            try {
                val conn = URL(RELEASES_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                if (conn.responseCode != 200) return@Thread
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val latest = json.optString("tag_name").trimStart('v', 'V').toLongOrNull() ?: return@Thread
                val assets = json.optJSONArray("assets") ?: return@Thread
                var apkUrl: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) apkUrl = a.optString("browser_download_url")
                }
                val url = apkUrl ?: return@Thread
                val notes = json.optString("body").ifBlank { "Verbeteringen" }
                if (latest > currentVersion()) {
                    runOnUiThread { showUpdate(latest, url, notes) }
                }
            } catch (ignored: Exception) { }
        }.start()
    }

    private fun showUpdate(version: Long, url: String, notes: String) {
        updateBanner.text = "Update 1.$version"
        updateBanner.visibility = View.VISIBLE
        updateBanner.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Nieuwe versie 1.$version")
                .setMessage(notes)
                .setPositiveButton("Installeren") { _, _ -> downloadUpdate(url) }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun downloadUpdate(url: String) {
        if (!packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("Eenmalige toestemming")
                .setMessage("Zet bij de volgende stap 'Toestaan uit deze bron' aan, ga terug en tik nog een keer op Update.")
                .setPositiveButton("Oké") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .show()
            return
        }
        val fileName = "autoscherm-update.apk"
        File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fileName).delete()
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("Golf update")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, fileName)
        val dm = getSystemService(DownloadManager::class.java)
        downloadId = dm.enqueue(request)
        updateBanner.text = "Downloaden…"
        Toast.makeText(this, "Update wordt gedownload", Toast.LENGTH_SHORT).show()
    }

    private fun installDownloaded(id: Long) {
        val dm = getSystemService(DownloadManager::class.java)
        val uri = dm.getUriForDownloadedFile(id)
        if (uri == null) {
            updateBanner.text = "Download mislukt, tik opnieuw"
            return
        }
        val install = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(install)
        } catch (e: Exception) {
            Toast.makeText(this, "Installeren lukte niet: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- Snelheid en maximumsnelheid ----------

    @android.annotation.SuppressLint("MissingPermission")
    private fun startLocation() {
        if (locating || !hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) return
        try {
            getSystemService(LocationManager::class.java)
                .requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 0f, locationListener, Looper.getMainLooper())
            locating = true
        } catch (ignored: Exception) { }
    }

    private fun stopLocation() {
        if (!locating) return
        try { getSystemService(LocationManager::class.java).removeUpdates(locationListener) } catch (ignored: Exception) { }
        locating = false
        currentSpeed = null
        speedValue.text = "–"
        colorSpeed()
    }

    private fun onLocation(loc: Location) {
        if (loc.time - lastSaved > 10_000) {
            LocationStore.saveLast(this, loc)
            lastSaved = loc.time
        }
        val kmh = if (loc.hasSpeed()) Math.round(loc.speed * 3.6f) else null
        currentSpeed = if (kmh != null && kmh < 3) 0 else kmh
        speedValue.text = currentSpeed?.toString() ?: "–"
        if (loc.hasSpeed()) SpeedVolume.onSpeed(this, loc.speed * 3.6f)
        maybeLookupLimit(loc)
        colorSpeed()
    }

    private fun maybeLookupLimit(loc: Location) {
        if (limitLookupBusy) return
        val prev = lastLimitLoc
        val now = System.currentTimeMillis()
        val moved = prev == null || prev.distanceTo(loc) > 250
        val stale = now - lastLimitTime > 45_000
        if (!moved && !stale) return
        if (prev != null && (currentSpeed ?: 0) < 5 && !stale) return
        limitLookupBusy = true
        lastLimitLoc = loc
        lastLimitTime = now
        val lat = loc.latitude
        val lon = loc.longitude
        val heading = if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 2) loc.bearing else null
        val key = TomTom.key(this)
        Thread {
            var result: Int? = null
            var ok = false
            // 1. TomTom (betrouwbaar, als er een sleutel is ingesteld)
            if (key != null) {
                try {
                    result = TomTom.speedLimit(key, lat, lon, heading)
                    ok = true
                } catch (ignored: Exception) { }
            }
            // 2. Gratis OpenStreetMap-servers als reserve
            if (result == null) {
                try {
                    result = SpeedLimit.lookup(lat, lon)
                    ok = true
                } catch (ignored: Exception) { }
            }
            runOnUiThread {
                limitLookupBusy = false
                limitFailed = !ok
                if (ok) currentLimit = result
                showLimit()
            }
        }.start()
    }

    private fun showLimit() {
        val limit = currentLimit
        if (limit == null && limitFailed) {
            // Even geen verbinding met de dienst: laat zien dat de app het probeert
            speedLimit.text = "?"
            speedLimit.visibility = View.VISIBLE
        } else if (limit == null) {
            speedLimit.visibility = View.INVISIBLE
        } else {
            speedLimit.text = limit.toString()
            speedLimit.visibility = View.VISIBLE
        }
        colorSpeed()
    }

    private fun colorSpeed() {
        val limit = currentLimit
        val speed = currentSpeed
        val tooFast = limit != null && speed != null && speed > limit + 3
        speedValue.setTextColor(if (tooFast) 0xFFFF4D4D.toInt() else getColor(R.color.fg))
    }

    // ---------- Parkeerplek ----------

    private fun refreshCarTile() {
        val p = LocationStore.parked(this)
        destCarInfo.text = if (p == null) {
            "Onthoud ik als je uitstapt"
        } else {
            val sameDay = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).let { it.format(Date(p.time)) == it.format(Date()) }
            val fmt = if (sameDay) "'Geparkeerd om' HH:mm" else "'Geparkeerd' d MMM HH:mm"
            SimpleDateFormat(fmt, Locale("nl", "NL")).format(Date(p.time))
        }
    }

    private fun walkToCar() {
        val p = LocationStore.parked(this)
        if (p == null) {
            say("Ik weet nog niet waar je auto staat. Dat onthoud ik zodra je de carkit loskoppelt.")
            return
        }
        say("Ik loop met je mee naar je auto")
        val walk = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${p.lat},${p.lon}&mode=w")).setPackage(MAPS)
        val map = Intent(Intent.ACTION_VIEW, Uri.parse("geo:${p.lat},${p.lon}?q=${p.lat},${p.lon}(Mijn auto)"))
        try {
            startActivity(if (walk.resolveActivity(packageManager) != null) walk else map)
        } catch (e: Exception) {
            Toast.makeText(this, "Kon de kaart niet openen", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- Nachtstand ----------

    private fun applyNight() {
        val dark = when (prefs.getString("night_mode", "auto")) {
            "on" -> true
            "off" -> false
            else -> {
                val spot = LocationStore.last(this)
                Sun.isDark(spot?.lat ?: DEFAULT_LAT, spot?.lon ?: DEFAULT_LON)
            }
        }
        if (dark == nightOn) return
        nightOn = dark
        val lp = window.attributes
        lp.screenBrightness = if (dark) 0.06f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        findViewById<View>(android.R.id.content).alpha = if (dark) 0.75f else 1f
    }

    // ---------- Tabbladen ----------

    private fun setupTabs() {
        pages = listOf(
            findViewById(R.id.pageDrive),
            findViewById(R.id.pagePlaces),
            findViewById(R.id.pageSettings),
        )
        findViewById<View>(R.id.btnPlaces).setOnClickListener { showTab(if (currentTab == 1) 0 else 1) }
        findViewById<View>(R.id.btnSettings).setOnClickListener { showTab(if (currentTab == 2) 0 else 2) }
        findViewById<View>(R.id.backToDrive).setOnClickListener { showTab(0) }

        // Vegen naar links of rechts wisselt van tabblad
        gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                val dy = e2.y - start.y
                if (kotlin.math.abs(dx) < 120 || kotlin.math.abs(dx) < kotlin.math.abs(dy) * 1.5f) return false
                if (dx < 0 && currentTab < pages.size - 1) showTab(currentTab + 1)
                else if (dx > 0 && currentTab > 0) showTab(currentTab - 1)
                return true
            }
        })
        showTab(0, animate = false)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (::gestures.isInitialized) gestures.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun showTab(index: Int, animate: Boolean = true) {
        val from = currentTab
        currentTab = index
        pages.forEachIndexed { i, page ->
            if (i == index) {
                page.visibility = View.VISIBLE
                if (animate && i != from) {
                    val dir = if (index > from) 1 else -1
                    page.translationX = dir * page.width * 0.25f
                    page.alpha = 0f
                    page.animate().translationX(0f).alpha(1f).setDuration(180).start()
                }
            } else {
                page.animate().cancel()
                page.translationX = 0f
                page.alpha = 1f
                page.visibility = View.GONE
            }
        }
        val active = getColor(R.color.amber)
        val idle = getColor(R.color.muted)
        findViewById<ImageView>(R.id.btnPlaces).setColorFilter(if (index == 1) active else idle)
        findViewById<ImageView>(R.id.btnSettings).setColorFilter(if (index == 2) active else idle)
        findViewById<View>(R.id.backToDrive).visibility = if (index == 0) View.GONE else View.VISIBLE
        battery.visibility = if (index == 0) View.VISIBLE else View.GONE
    }

    // ---------- Instappen: Flitsmeister op de achtergrond en muziek aan ----------

    /** Keuzes bij instappen: sleutel, tekst in de lijst, korte naam. */
    private val START_OPTIONS = listOf(
        Triple("flits", "Flitsmeister op de achtergrond", "Flitsmeister"),
        Triple("music", "Muziek afspelen (Spotify)", "muziek"),
        Triple("whatsapp", "WhatsApp op de achtergrond", "WhatsApp"),
        Triple("maps", "Google Maps openen", "Maps"),
    )

    private fun startApps(): Set<String> = prefs.getStringSet("start_apps", null) ?: setOf("flits", "music")

    private fun chooseStartApps() {
        val chosen = startApps().toMutableSet()
        val checked = START_OPTIONS.map { it.first in chosen }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Wat moet er gebeuren bij instappen?")
            .setMultiChoiceItems(START_OPTIONS.map { it.second }.toTypedArray(), checked) { _, which, isChecked ->
                if (isChecked) chosen += START_OPTIONS[which].first else chosen -= START_OPTIONS[which].first
            }
            .setPositiveButton("Opslaan") { _, _ ->
                prefs.edit().putStringSet("start_apps", chosen.toSet()).apply()
                refreshSettingsInfo()
            }
            .setNegativeButton("Annuleren", null)
            .show()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun chooseCarBluetooth() {
        if (Build.VERSION.SDK_INT >= 31 && !hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) {
            Toast.makeText(this, "Sta 'Apparaten in de buurt' toe en tik nog een keer", Toast.LENGTH_LONG).show()
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_PERMS)
            return
        }
        val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
        val devices = try { adapter?.bondedDevices?.toList() } catch (e: SecurityException) { null }.orEmpty()
            .sortedBy { (it.name ?: it.address).lowercase() }
        if (devices.isEmpty()) {
            Toast.makeText(this, "Geen gekoppelde Bluetooth-apparaten. Koppel je carkit eerst in de Bluetooth-instellingen.", Toast.LENGTH_LONG).show()
            return
        }
        val names = devices.map { it.name ?: it.address }
        val current = prefs.getString("car_bt_address", null)
        val currentName = prefs.getString("car_bt_name", CarConnectReceiver.DEFAULT_CAR_NAME)
        val checked = devices.indexOfFirst { d -> if (current != null) d.address == current else d.name.equals(currentName, true) }
        AlertDialog.Builder(this)
            .setTitle("Bluetooth van je auto")
            .setSingleChoiceItems(names.toTypedArray(), checked) { dialog, which ->
                val d = devices[which]
                prefs.edit().putString("car_bt_address", d.address).putString("car_bt_name", d.name ?: d.address).apply()
                refreshSettingsInfo()
                Toast.makeText(this, "Golf start voortaan bij ${d.name ?: d.address}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("Annuleren", null)
            .show()
    }

    private fun handleCarStart(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_CAR_START, false) != true) return
        intent.removeExtra(EXTRA_CAR_START)
        val chosen = startApps()
        var at = 0L

        // Apps die op de achtergrond moeten draaien: openen en het autoscherm weer naar voren
        for ((key, label) in listOf("flits" to "Flitsmeister", "whatsapp" to "WhatsApp")) {
            if (key !in chosen) continue
            val launch = apps.firstOrNull { it.label == label }?.let { launchIntentFor(it) } ?: continue
            handler.postDelayed({
                try { startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (ignored: Exception) { }
            }, at)
            handler.postDelayed({ bringToFront() }, at + 2500)
            at += 3000
        }
        // Muziek: even wachten tot het geluid via de carkit loopt
        if ("music" in chosen) {
            at = maxOf(at + 1500, 3000)
            handler.postDelayed({ startMusic() }, at)
            at += 5500
        }
        // Maps als laatste, en die blijft in beeld
        if ("maps" in chosen) {
            apps.firstOrNull { it.label == "Maps" }?.let { app -> handler.postDelayed({ openApp(app) }, at + 500) }
        }
    }

    private fun bringToFront() {
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            )
        } catch (ignored: Exception) { }
    }

    private fun startMusic() {
        val audio = getSystemService(AudioManager::class.java)
        if (audio.isMusicActive) return
        val c = controller
        if (c != null && c.packageName == SPOTIFY) c.transportControls.play()
        else sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)

        // Speelt er na 2 seconden nog niets? Dan Spotify zelf laten starten met je muziek
        handler.postDelayed({
            if (!audio.isMusicActive) {
                val play = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                    .setPackage(SPOTIFY)
                    .putExtra(SearchManager.QUERY, "")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (play.resolveActivity(packageManager) != null) {
                    try { startActivity(play) } catch (ignored: Exception) { }
                    handler.postDelayed({ bringToFront() }, 3000)
                }
            }
        }, 2000)
    }

    // ---------- Snelste route naar huis ----------

    private fun routeName(slot: String) =
        prefs.getString("route_${slot}_name", null)?.takeIf { it.isNotBlank() }
            ?: if (slot == "a") "Via het kanaal" else "Via OK"

    private fun routeVia(slot: String) = prefs.getString("route_${slot}_via", null)?.trim().orEmpty()

    private fun setupRouteSettings() {
        findViewById<View>(R.id.routeHome).setOnClickListener { fastestHome() }
        findViewById<View>(R.id.routeSettings).setOnClickListener { editRoutes() }
        findViewById<View>(R.id.tomtomSettings).setOnClickListener { editTomTomKey() }
        findViewById<View>(R.id.carBtSettings).setOnClickListener { chooseCarBluetooth() }
        findViewById<View>(R.id.startAppsSettings).setOnClickListener { chooseStartApps() }
        findViewById<View>(R.id.speedVolume).setOnClickListener { chooseSpeedVolume() }
        findViewById<View>(R.id.voiceTest).setOnClickListener { startVoiceTest() }
        findViewById<View>(R.id.testLog).setOnClickListener { showTestLog() }
        refreshSettingsInfo()
    }

    private fun chooseSpeedVolume() {
        AlertDialog.Builder(this)
            .setTitle("Volume met snelheid")
            .setMessage("Zet je radio vast op 13. Golf regelt het volume van je telefoon: in de stad zachter, op de snelweg voluit.\n\n" +
                    "Zet je zelf harder of zachter, dan onthoudt Golf dat.")
            .setPositiveButton(if (SpeedVolume.enabled(this)) "Uitzetten" else "Aanzetten") { _, _ ->
                SpeedVolume.setEnabled(this, !SpeedVolume.enabled(this))
                refreshSettingsInfo()
            }
            .setNeutralButton("Mijn bijstelling wissen") { _, _ -> SpeedVolume.clearOffset(this) }
            .setNegativeButton("Sluiten", null)
            .show()
    }

    private fun refreshSettingsInfo() {
        findViewById<TextView>(R.id.speedVolumeInfo).text =
            if (SpeedVolume.enabled(this)) "Aan. Zet je radio vast op 13" else "Uit"
        val names = listOf("a", "b").filter { routeVia(it).isNotEmpty() }.map { routeName(it) }
        findViewById<TextView>(R.id.routeSettingsInfo).text =
            if (names.isEmpty()) "Nog niet ingesteld" else names.joinToString("  •  ")
        findViewById<TextView>(R.id.carBtInfo).text =
            prefs.getString("car_bt_name", null) ?: CarConnectReceiver.DEFAULT_CAR_NAME
        val chosen = startApps()
        findViewById<TextView>(R.id.startAppsInfo).text =
            START_OPTIONS.filter { it.first in chosen }.joinToString(", ") { it.third }.ifEmpty { "Niets, alleen dit scherm" }
        findViewById<TextView>(R.id.tomtomInfo).text =
            if (TomTom.key(this) == null) "Nog niet ingesteld — nodig voor files en maximumsnelheid" else "Ingesteld"
    }

    private fun formField(hint: String, value: String): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
    }

    private fun formLayout(vararg views: View): LinearLayout {
        val pad = (20 * resources.displayMetrics.density).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            views.forEach { addView(it) }
        }
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(getColor(R.color.muted))
        textSize = 13f
        setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
    }

    private fun editRoutes() {
        val aName = formField("Naam, bijv. Via het kanaal", routeName("a"))
        val aVia = formField("Punt op die route, bijv. een straat en plaats", routeVia("a"))
        val bName = formField("Naam, bijv. Via OK", routeName("b"))
        val bVia = formField("Punt op die route, bijv. OK tankstation + straat + plaats", routeVia("b"))
        AlertDialog.Builder(this)
            .setTitle("Routes naar huis")
            .setView(formLayout(
                label("Route 1"), aName, aVia,
                label("Route 2"), bName, bVia,
                label("Vul bij elke route een plek in waar alleen die route langs komt. De app vergelijkt dan de reistijd met de files van nu."),
            ))
            .setPositiveButton("Opslaan") { _, _ ->
                prefs.edit()
                    .putString("route_a_name", aName.text.toString().trim())
                    .putString("route_a_via", aVia.text.toString().trim())
                    .putString("route_b_name", bName.text.toString().trim())
                    .putString("route_b_via", bVia.text.toString().trim())
                    .apply()
                refreshSettingsInfo()
            }
            .setNegativeButton("Annuleren", null)
            .show()
    }

    private fun editTomTomKey() {
        val keyField = formField("Plak hier je sleutel", TomTom.key(this) ?: "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val help = label(
            "Maak gratis een account op developer.tomtom.com, ga naar Keys en kopieer je API-sleutel. " +
                    "Daarmee ziet de app de files van nu en de maximumsnelheid."
        ).apply { setTextIsSelectable(true) }
        AlertDialog.Builder(this)
            .setTitle("Verkeersinfo (TomTom)")
            .setView(formLayout(help, keyField))
            .setPositiveButton("Opslaan") { _, _ ->
                prefs.edit().putString("tomtom_key", keyField.text.toString().trim()).apply()
                refreshSettingsInfo()
            }
            .setNegativeButton("Annuleren", null)
            .show()
    }

    private fun fastestHome() {
        val home = prefs.getString("dest_home", null)
        if (home.isNullOrBlank()) {
            say("Ik weet je thuisadres nog niet. Stel het in bij Plekken.")
            return
        }
        val routes = listOf("a", "b").filter { routeVia(it).isNotEmpty() }.map { routeName(it) to routeVia(it) }
        askTomTom { key ->
            val origin = startPoint(key)
            val dest = TomTom.geocode(this, key, home) ?: return@askTomTom "Ik kan je thuisadres niet vinden. Controleer het bij Plekken."
            val direct = TomTom.route(key, listOf(origin, dest)) ?: return@askTomTom "Ik vind geen route naar huis"
            // Al (bijna) thuis: niets te vergelijken
            if (direct.meters < 1500 || direct.seconds < 180) return@askTomTom "Je bent al bijna thuis"
            val options = routes.mapNotNull { (name, via) ->
                val p = TomTom.geocode(this, key, via) ?: return@mapNotNull null
                TomTom.route(key, listOf(origin, p, dest))?.let { name to it }
            }
            routeAdvice(direct, options, home)
        }
    }

    private fun routeAdvice(direct: TomTom.Route, options: List<Pair<String, TomTom.Route>>, home: String): String {
        fun via(name: String) = name.replaceFirst(Regex("^Via", RegexOption.IGNORE_CASE), "via")
        fun delayText(s: Int) = if (s >= 120) " Er staat ongeveer ${minuteText(s)} file." else ""
        val plain = "Naar huis is het ${minuteText(direct.seconds)}.${delayText(direct.delaySeconds)}"

        if (options.isEmpty()) return "$plain Stel bij Instellen je vaste routes in om ze te vergelijken."
        // Vaste routes die vanaf hier al een omweg zijn als er geen file staat, tellen niet mee
        val logical = options.filter { it.second.usualSeconds <= direct.usualSeconds + 600 }
        if (logical.isEmpty()) return "$plain Je vaste routes zijn vanaf hier een omweg."

        val sorted = logical.sortedBy { it.second.seconds }
        val best = sorted.first()

        // Alleen Maps aanzetten als er echt vertraging is op je vaste routes en een andere weg veel sneller is
        if (best.second.delaySeconds >= 180 && direct.seconds < best.second.seconds - 180) {
            handler.postDelayed({ navigateTo(home) }, 6000)
            return "Er staat file op je vaste routes. Via een andere weg ben je in ${minuteText(direct.seconds)} thuis. Ik zet Maps aan."
        }

        val overview = sorted.joinToString(", ") { (name, r) -> "${via(name)} ${minuteText(r.seconds)}" }
        val advice = when {
            sorted.size > 1 && sorted[1].second.seconds - best.second.seconds < 60 -> " Ze zijn ongeveer even snel, dus kies wat je fijn vindt."
            sorted.size > 1 -> " Rij ${via(best.first)}."
            else -> ""
        }
        return overview.replaceFirstChar { it.uppercase() } + "." + advice + delayText(best.second.delaySeconds)
    }
}
