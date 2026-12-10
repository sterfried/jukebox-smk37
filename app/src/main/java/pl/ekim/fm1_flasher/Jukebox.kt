package pl.ekim.fm1_flasher

import android.app.*
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ForegroundColorSpan
import android.text.style.URLSpan
import android.text.TextWatcher
import android.view.*
import android.widget.*
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

class Jukebox : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val catalogReader = Executors.newSingleThreadExecutor()
    private var catalogRoot: Uri? = null
    private var catalogRows: List<Release>? = null
    private var catalogStatus = ""
    private var catalogLoading = false
    private var catalogRequest = 0
    private var onCatalogUpdated: (() -> Unit)? = null
    private val catalogHistory = mutableMapOf<String, Pair<List<Release>, Int?>>()
    private val reader = Executors.newSingleThreadExecutor()
    private val profileReader = Executors.newSingleThreadExecutor()
    private data class DeviceRow(val profile: Profile, val name: String, val icon: Int, val uid: String?)
    private data class DeviceListSnapshot(val root: String, val store: Shelf, val rows: List<DeviceRow>)
    private var deviceListSnapshot: DeviceListSnapshot? = null
    private var deviceListRequest = 0
    private var checkingProfiles = false
    private var copyingProfile = false
    private var onProfilesUpdated: (() -> Unit)? = null
    private var pendingProfileError: Pair<String, String>? = null
    private val recordSelectionReader = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("jukebox", 0) }
    private val instrument by lazy { Instrument(applicationContext) }
    private lateinit var body: LinearLayout
    private var page = ""
    private var pageBack: (() -> Unit)? = null
    /** The SMK-37 download-mode session, kept open after a read: its RAM loader does not take a second connection. */
    private var smk37Session: UsbBootConnection? = null
    private var libraryPickerOpen = false
    private var preparingLibrary = false
    private var librarySetupDialog: AlertDialog? = null
    private var librarySetupError: String? = null
    private val needsLibrary get() = prefs.getString("root", null) == null
    private var pickerEpoch: Int? = null
    private var epoch = 0
    private var lastWaiting = ""
    private var waitingLibraryButton: View? = null
    private val firmwareFavorites by lazy { getSharedPreferences("firmware-favorites", 0) }
    private var failedAttachment: Int? = null
    private var recoveryUnit: RecoveryUnit? = null
    private var backupDialog: AlertDialog? = null
    private var installerPrompt: AlertDialog? = null
    private var shownManualMessage: String? = null
    private var progressPhase: RecoveryPhase? = null
    private var returningProfile: Profile? = null
    private var returningProduct: String? = null
    private var reconnectUntil = 0L
    private var reconnectProgress: TransferProgress? = null
    private var bootloaderReconnect: BootloaderReconnect? = null
    private var probing = false
    private var lastProbe = 0L
    private var port: UsbMidi? = null
    private var identity: FirmwareIdentity? = null
    private var profile: Profile? = null
    private var shelf: Shelf? = null
    private var progressChecklist: LinearLayout? = null
    private var shownProgress: Pair<TransferProgress, String>? = null
    private var refreshRecordRows: (() -> Unit)? = null
    private data class RecordSession(
        val key: String,
        val entries: Map<String, Record>,
        val rows: List<RecordListRow>,
    )
    private var recordSession: RecordSession? = null
    private var refreshRecordSessionOnEntry = false
    private var nightMode = false
    private var nightShutdown: CabinetMotion? = null
    private val colors get() = if (nightMode) JukeboxColors.Espresso else JukeboxColors.Light
    private val nightContext by lazy { ContextThemeWrapper(this, R.style.JukeboxNightTheme) }
    private val uiContext get() = if (nightMode) nightContext else this
    private val white get() = colors.text
    private val grey get() = colors.secondary
    private val ink get() = colors.keyText
    private val paper get() = colors.key
    private val darkWood get() = colors.shadow
    private val art by lazy { LibraryArt(this) }
    private val recordListCache by lazy { RecordListCache(applicationContext) }
    private val recordMetadataCache = RecordMetadataCache()
    private var cabinet: CabinetView? = null
    private var resumed = false
    private var transferNotice: (() -> Unit)? = null

    private fun needsConnectionChecks() =
        resumed || Transfer.running || Transfer.result != null || reconnectUntil != 0L

    private val ticker =
        object : Runnable {
            override fun run() {
                if (!needsConnectionChecks()) return
                try {
                    poll()
                } catch (e: Exception) {
                    ErrorLog.record(this@Jukebox, "USB", "checking the connection", e)
                    if (reconnectProgress == null) waiting(e.message ?: "Connection unavailable.")
                }
                if (resumed && !nightMode) cabinet?.invalidate()
                if (needsConnectionChecks()) handler.postDelayed(this, 650)
            }
        }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        nightMode = prefs.getBoolean("nightMode", false)
        window.setDecorFitsSystemWindows(false)
        applySystemBarPalette()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        libraryPickerOpen = state?.getBoolean("libraryPickerOpen") == true
        waiting(keepCabinet = Transfer.running || Transfer.result != null)
        prefs.getString("root", null)?.let { root ->
            refreshCatalog(Uri.parse(root))
            if (art.hasLegacyChoices()) {
                reader.execute {
                    runCatching { art.migrate(Shelf(applicationContext, Uri.parse(root))) }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        val pendingNotice = transferNotice
        transferNotice = null
        pendingNotice?.invoke()
        showProfileError()
        if (page == "devices" && !checkingProfiles && !copyingProfile) {
            prefs.getString("root", null)?.let(::refreshProfiles)
        }
        if (!Transfer.running && recordSession != null) {
            refreshRecordSessionOnEntry = true
            refreshRecordRows?.invoke()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("libraryPickerOpen", libraryPickerOpen)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        resumed = false
        if (!needsConnectionChecks()) handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        transferNotice = null
        installerPrompt?.dismiss()
        backupDialog?.dismiss()
        librarySetupDialog?.dismiss()
        recoveryUnit?.close()
        // A write in progress keeps its connection: its worker closes it when the write is done.
        if (!smk37Writing) smk37Session?.close()
        catalogReader.shutdownNow()
        reader.shutdownNow()
        profileReader.shutdownNow()
        recordSelectionReader.shutdownNow()
        super.onDestroy()
    }

    private fun dp(v: Int) = (resources.displayMetrics.density * v).toInt()

    @Suppress("DEPRECATION")
    private fun applySystemBarPalette() {
        // On edge-to-edge displays, the system bars also show the root background.
        window.statusBarColor = colors.footer
        // Gesture navigation shows the root's footer color through its transparent bar.
        // Three-button navigation can still draw an opaque window bar.
        window.navigationBarColor = colors.footer
        window.navigationBarDividerColor = colors.footer
    }

    private fun text(s: String, size: Int = 16, tint: Int = white) =
        TextView(this).apply {
            text = s
            textSize = size.toFloat()
            setTextColor(tint)
            setPadding(0, dp(7), 0, dp(7))
        }

    private fun base(id: String, title: String, back: (() -> Unit)? = null) {
        pageBack = back
        page = id
        epoch++
        progressChecklist = null
        shownProgress = null
        waitingLibraryButton = null
        refreshRecordRows = null
        onCatalogUpdated = null
        onProfilesUpdated = null
        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(colors.footer)
            }
        root.setPadding(0,0,0,0)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars =
                insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
            val ime = insets.getInsets(WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsets.CONSUMED
        }
        cabinet = null
        setContentView(root)
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(this).apply { setImageResource(R.drawable.record) },
            LinearLayout.LayoutParams(dp(33),dp(33)).apply { marginEnd = dp(7) })
        head.addView(
            text("jukebox", 24).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        if (back != null) head.addView(button("back", back))
        if (!needsLibrary && reconnectProgress == null && id !in listOf("settings", "progress", "busy"))
            head.addView(button("settings") { settings() })
        head.setBackgroundColor(colors.footer)
        head.setPadding(dp(16),dp(3),dp(16),dp(3))
        cabinet = CabinetView(
            this,
            motion = nightShutdown ?: CabinetSession.motion,
            lightsOff = nightMode && nightShutdown == null,
        )
            .also { root.addView(it, LinearLayout.LayoutParams(-1, -2)) }
        root.addView(View(this).apply { setBackgroundColor(darkWood) }, LinearLayout.LayoutParams(-1, dp(6)))
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val radius = dp(34).toFloat()
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(this@Jukebox.colors.panel)
                cornerRadii = floatArrayOf(0f,0f,0f,0f,radius,radius,radius,radius)
            }
            clipToOutline = true
        }
        val scroll = ScrollView(this)
        body =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(34))
            }
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        if (id == "waiting" && !needsLibrary && reconnectProgress == null) {
            val library = LinearLayout(this).apply {
                setPadding(dp(16), 0, dp(16), dp(6))
                addView(button("firmware library") {
                    if (loadShelf() != null) catalog(null, CatalogViewState(libraryOnly = true))
                }, LinearLayout.LayoutParams(-1, -2))
                visibility = View.GONE
            }
            waitingLibraryButton = library
            content.addView(library, LinearLayout.LayoutParams(-1, -2))
        }
        root.addView(head)
        scroll.addView(body)
        body.addView(text(title, 27))
    }

    private fun addHeadingAction(control: View, size: Int = dp(48)) {
        val heading = body.getChildAt(0)
        body.removeViewAt(0)
        body.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
            addView(control, LinearLayout.LayoutParams(size, size))
        }, 0)
    }

    private fun refreshIndicator() = text("refreshing…", 14, grey).apply {
        visibility = View.GONE
        setPadding(dp(8), paddingTop, 0, paddingBottom)
        addHeadingAction(this, -2)
    }

    private fun keyFace(color: Int, radius: Int) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun raisedFace(color: Int, radius: Int): android.graphics.drawable.LayerDrawable =
        android.graphics.drawable.LayerDrawable(arrayOf(keyFace(darkWood,radius), keyFace(color,radius))).apply {
            setLayerInset(1,0,0,0,dp(4))
        }

    private fun raisedCircle(): android.graphics.drawable.LayerDrawable {
        fun circle(color: Int) = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(color)
        }
        val inset = dp(2)
        return android.graphics.drawable.LayerDrawable(arrayOf(circle(darkWood), circle(paper))).apply {
            setLayerInset(0, inset, 2 * inset, inset, 0)
            setLayerInset(1, inset, 0, inset, 2 * inset)
        }
    }

    private fun View.keyBackground(color: Int) {
        backgroundTintList = null
        stateListAnimator = null
        background = android.graphics.drawable.InsetDrawable(
            android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(colors.keyPressed),
                raisedFace(color,7), null), dp(2),dp(3),dp(2),dp(3))
        setPadding(dp(10),dp(7),dp(10),dp(8))
    }

    private fun button(label: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 16f
            minHeight = dp(48)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minWidth = dp(48)
            minimumWidth = dp(48)
            setTextColor(android.content.res.ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(colors.keyDisabled, ink)))
            keyBackground(paper)
            setOnClickListener { guarded(action) }
        }

    private fun libraryCard(row: LinearLayout, detail: String? = null, parent: LinearLayout = body) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = raisedFace(paper,9)
            setPadding(0,0,0,dp(4))
            clipToOutline = true
        }
        for (i in 0 until row.childCount) {
            (row.getChildAt(i) as? Button)?.apply {
                backgroundTintList = null
                stateListAnimator = null
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(colors.keyPressed), null, null)
            }
        }
        card.addView(row)
        detail?.let {
            card.addView(text(it, 13, colors.keyDetail).apply {
                setPadding(dp(14), 0, dp(12), dp(8))
            })
        }
        parent.addView(card, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(6) })
    }

    private fun Button.withArt(res: Int, w: Int, h: Int): Button = apply {
        val drawable = getDrawable(res)!!.mutate()
        (drawable as? android.graphics.drawable.BitmapDrawable)?.setFilterBitmap(res in LibraryArt.sleeves)
        drawable.setBounds(0, 0, dp(w), dp(h))
        setCompoundDrawablesRelative(drawable, null, null, null)
        compoundDrawablePadding = dp(10)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(6), dp(8), dp(6))
        minHeight = dp(58)
    }

    private fun pickArt(title: String, names: List<String>, icons: IntArray, selected: Int, save: (Int) -> Unit) {
        val token = epoch
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(rows) }
        val dialog = AlertDialog.Builder(uiContext).setTitle(title).setView(scroll)
            .setNegativeButton("cancel", null).create()
        val columns = if (icons.size > 8 && resources.configuration.screenWidthDp >= 350) 3 else 2
        names.indices.chunked(columns).forEach { chunk ->
            val row = LinearLayout(this)
            rows.addView(row)
            chunk.forEach { index ->
                val tile = button(names[index]) {
                    dialog.dismiss()
                    if (epoch == token) save(index)
                }
                val icon = getDrawable(icons[index])!!.mutate()
                (icon as? android.graphics.drawable.BitmapDrawable)?.setFilterBitmap(icons === LibraryArt.sleeves)
                icon.setBounds(0,0,dp(62),dp(if (icons.size > 8) 50 else 42))
                tile.setCompoundDrawables(null,icon,null,null)
                tile.contentDescription = names[index]
                tile.isSelected = index == selected
                if (tile.isSelected) tile.keyBackground(colors.keySelected)
                row.addView(tile, LinearLayout.LayoutParams(0,-2,1f))
            }
            repeat(columns - chunk.size) { row.addView(View(this), LinearLayout.LayoutParams(0,1,1f)) }
        }
        dialog.show()
    }

    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            notice(e.message ?: "Operation failed.")
        }
    }

    private fun action(label: String, run: () -> Unit) {
        body.addView(button(label, run))
    }

    private fun showShrubPresetNotice() {
        val url = "https://shrub.audio/editor/"
        val message = SpannableString("FjordLead 1 presets installed. Visit $url for additional presets.")
        val start = message.indexOf(url)
        message.setSpan(URLSpan(url), start, start + url.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val dialog = AlertDialog.Builder(uiContext).setMessage(message).setPositiveButton("ok", null).show()
        dialog.findViewById<TextView>(android.R.id.message)?.movementMethod = LinkMovementMethod.getInstance()
    }

    private fun notice(message: String) {
        if (!isFinishing && !isDestroyed)
            AlertDialog.Builder(uiContext).setMessage(message).setPositiveButton("ok", null).show()
    }

    private fun waiting(message: String = "Connect an FM-1 or SMK-37 with a USB data cable.", keepCabinet: Boolean = false) {
        if (!keepCabinet) {
            reconnectUntil = 0
            reconnectProgress = null
            returningProfile = null
            returningProduct = null
            CabinetSession.disconnected()
        }
        if (page == "waiting" && message == lastWaiting && port == null &&
            shownProgress?.first == reconnectProgress) return
        recoveryUnit?.close()
        recoveryUnit = null
        lastWaiting = message
        port = null
        identity = null
        profile = null
        recordSession = null
        val checklist = reconnectProgress
        base("waiting", if (checklist == null) "waiting for connection" else Transfer.action.title)
        if (checklist == null) body.addView(text(message, 17, grey))
        else {
            progressChecklist = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            body.addView(progressChecklist)
            renderProgress(checklist, "waiting for the FM-1 to reconnect…")
        }
    }

    private fun showBackupDestination(wait: RecoveryWait) {
        val prompt = wait.backupPrompt ?: return
        val records = prompt.records
        if (records.isEmpty()) {
            showBackupName(wait, prompt, wait::cancel)
            return
        }
        val builder = AlertDialog.Builder(uiContext)
        val rows = listOf("+ new record") + records.map { "${it.dir.name}\n${prompt.title}" }
        val list = ListView(builder.context).apply {
            id = android.R.id.list
            divider = null
            val message = TextView(context).apply {
                text = "Your FM-1 is running ${prompt.title}."
                textSize = 16f
                setPadding(dp(24), dp(8), dp(24), dp(12))
            }
            addHeaderView(message, null, false)
            adapter = ArrayAdapter(context, android.R.layout.select_dialog_item, rows)
        }
        val dialog = builder
            .setTitle("Choose a record for this backup")
            .setView(list)
            .setNegativeButton("cancel") { _, _ -> wait.cancel() }
            .setOnCancelListener { wait.cancel() }
            .create()
        list.setOnItemClickListener { _, _, position, _ ->
            val index = position - list.headerViewsCount
            if (index >= 0) {
                dialog.dismiss()
                if (index == 0) showBackupName(wait, prompt) { showBackupDestination(wait) }
                else wait.chooseBackup(BackupDestination(record = records[index - 1]))
            }
        }
        backupDialog = dialog
        dialog.show()
    }

    private fun showBackupName(wait: RecoveryWait, prompt: BackupPrompt, cancel: () -> Unit) {
        val input = EditText(uiContext).apply {
            setSingleLine()
            setText(prompt.suggestedName)
            selectAll()
        }
        val dialog = AlertDialog.Builder(uiContext)
            .setTitle("Name a new record for this backup")
            .setMessage("Your FM-1 is running ${prompt.title}.")
            .setView(input)
            .setNegativeButton("cancel") { _, _ -> cancel() }
            .setPositiveButton("proceed", null)
            .setOnCancelListener { cancel() }
            .create()
        backupDialog = dialog
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                val name = validName(input.text.toString())
                check(!name.equals(prompt.reservedName, true) &&
                    prompt.existingNames.none { it.equals(name, true) }) {
                    "A record with this name already exists."
                }
                wait.chooseBackup(BackupDestination(newName = name))
                dialog.dismiss()
            } catch (e: Exception) { input.error = e.message }
        }
    }

    private fun manualDownloadDialog(wait: RecoveryWait, message: String): AlertDialog {
        val dialog = AlertDialog.Builder(uiContext)
            .setTitle("Enter download mode")
            .setMessage(message)
            .setNegativeButton("cancel") { _, _ -> wait.cancel() }
            .setOnCancelListener { wait.cancel() }
            .setPositiveButton("proceed", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { wait.proceed() }
        return dialog
    }

    private fun bootloaderOfferDialog(wait: RecoveryWait): AlertDialog {
        val choices = listOf(
            "install" to BootloaderChoice.INSTALL,
            "ignore" to BootloaderChoice.IGNORE,
            "ignore always" to BootloaderChoice.IGNORE_ALWAYS,
        )
        return AlertDialog.Builder(uiContext)
            .setTitle("Install m-bootloader 2.4?")
            .setItems(choices.map { it.first }.toTypedArray()) { _, index ->
                wait.chooseBootloader(choices[index].second)
            }
            .setNegativeButton("cancel") { _, _ -> wait.cancel() }
            .setOnCancelListener { wait.cancel() }
            .show()
    }

    private fun renderProgress(progress: TransferProgress, message: String) {
        val panel = progressChecklist ?: return
        val snapshot = progress to message
        if (shownProgress == snapshot) return
        shownProgress = snapshot
        panel.removeAllViews()
        val current = progress.steps.indexOf(progress.active)
        for ((index, step) in progress.steps.withIndex()) {
            val complete = index < current
            val active = index == current
            val color = if (active) colors.progressActive else if (complete) colors.progressCompleted else grey
            val label = when {
                complete -> progress.completedLabels[step] ?: step.complete
                active -> message.ifBlank { step.upcoming }
                else -> step.upcoming
            }
            val marker = if (complete) "✓" else if (active) "→" else ""
            panel.addView(LinearLayout(this).apply {
                addView(text(marker, 16, color), LinearLayout.LayoutParams(dp(26), -2))
                addView(text(label, 16, color).apply {
                    if (active) typeface = Typeface.create("sans-serif", Typeface.BOLD)
                }, LinearLayout.LayoutParams(0, -2, 1f))
            })
        }
    }

    private fun poll() {
        val running = Transfer.running
        val screenOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val keepScreenOn = if (running) screenOn else 0
        if ((window.attributes.flags and screenOn) != keepScreenOn) {
            window.setFlags(keepScreenOn, screenOn)
        }
        // The transfer worker handles USB access. Only show its interactive prompts in the foreground.
        if (!resumed && running) return
        val wait = Transfer.recovery
        val phase = wait.phase
        if (!running || progressPhase != phase) {
            installerPrompt?.dismiss()
            installerPrompt = null
            shownManualMessage = null
        }
        if (!running || phase != RecoveryPhase.BACKUP_DESTINATION) {
            backupDialog?.dismiss()
            backupDialog = null
        }
        if (running) {
            if (page != "progress" || progressPhase != phase) {
                progressPhase = phase
                base("progress", Transfer.action.title)
                progressChecklist = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                body.addView(progressChecklist)
                when (phase) {
                    RecoveryPhase.MANUAL -> {
                        val message = wait.manualMessage
                        shownManualMessage = message
                        installerPrompt = manualDownloadDialog(wait, message)
                    }
                    RecoveryPhase.BOOTLOADER -> installerPrompt = bootloaderOfferDialog(wait)
                    RecoveryPhase.BACKUP_DESTINATION -> showBackupDestination(wait)
                    RecoveryPhase.PAIR -> {
                        action("pair and continue") { wait.paired = true }
                        action("cancel") { wait.cancel() }
                    }
                    else -> Unit
                }
            }
            if (phase == RecoveryPhase.MANUAL) {
                val message = wait.manualMessage
                if (message != shownManualMessage) {
                    shownManualMessage = message
                    installerPrompt?.setMessage(message)
                }
            }
            renderProgress(Transfer.progress, Transfer.message)
            return
        }
        Transfer.result?.let { result ->
            Transfer.result = null
            shelf?.takeIf { it.root.uri == catalogRoot }?.let { store ->
                catalogReader.execute {
                    val rows = CatalogSnapshot(store).read()
                    runOnUiThread {
                        if (!isDestroyed && catalogRoot == store.root.uri && rows != null) {
                            catalogRows = rows
                            onCatalogUpdated?.invoke()
                        }
                    }
                }
            }
            val milestone = Transfer.milestone
            bootloaderReconnect = (milestone as? TransferMilestone.BootloaderOnlyVerified)
                ?.attachmentId?.let(::BootloaderReconnect)
            returningProfile = profile
            returningProduct = when (milestone) {
                is TransferMilestone.FlashVerified -> milestone.product
                is TransferMilestone.BackupVerified -> null
                is TransferMilestone.BackupOnlySaved -> milestone.product
                is TransferMilestone.BootloaderOnlyVerified -> milestone.product
                null -> identity?.toString()
            }
            val reconnectWindow = if ((milestone as? TransferMilestone.FlashVerified)?.usedMidi == true)
                PACKAGE_MIDI_RECONNECT_MS else 20_000L
            reconnectUntil = SystemClock.elapsedRealtime() + reconnectWindow
            lastProbe = 0
            reconnectProgress = when (milestone) {
                is TransferMilestone.FlashVerified,
                is TransferMilestone.BackupOnlySaved,
                is TransferMilestone.BootloaderOnlyVerified -> Transfer.progress.at(TransferStep.RECONNECT)
                else -> null
            }
            waiting(keepCabinet = true)
            if (result != Transfer.action.completion) {
                transferNotice = { notice(result) }
            } else if (Transfer.shrubPresetsInstalled) {
                Transfer.shrubPresetsInstalled = false
                transferNotice = ::showShrubPresetNotice
            }
            if (resumed) {
                val pendingNotice = transferNotice
                transferNotice = null
                pendingNotice?.invoke()
            }
            return
        }
        if (!resumed && reconnectUntil == 0L) return
        if (needsLibrary) {
            if (!resumed) return
            waiting()
            showLibrarySetup()
            return
        }
        if (reconnectUntil != 0L && SystemClock.elapsedRealtime() >= reconnectUntil) {
            if (page == "waiting") waiting()
            else {
                reconnectUntil = 0
                reconnectProgress = null
                returningProfile = null
                returningProduct = null
                CabinetSession.disconnected()
            }
            if (!resumed) return
        }
        if (recoveryUnit != null && instrument.recoveryDevice()?.deviceId != recoveryUnit?.attachment) {
            waiting()
        }
        smk37Session?.let { held ->
            if (instrument.recoveryDevice()?.deviceId != held.attachmentId) {
                held.close()
                smk37Session = null
                if (page == "smk37" || page == "smk37Done") waiting()
            }
        }
        val current = instrument.single()
        val midiReady = bootloaderReconnect?.let { pending ->
            pending.ready(current?.endpoint, instrument.recoveryStillAttached(pending.attachmentId),
                SystemClock.elapsedRealtime())
        } ?: true
        if (port != null && current?.endpoint != port?.endpoint) {
            port = null
            identity = null
            profile = null
            recordSession = null
            if (page != "settings") waiting()
            else CabinetSession.disconnected()
        }
        val recoveryDevice = instrument.recoveryDevice()
        waitingLibraryButton?.visibility = if (current == null && recoveryDevice == null &&
            reconnectUntil == 0L && instrument.midi.devices().isEmpty()) View.VISIBLE else View.GONE
        if (page == "recoveryError" && recoveryDevice?.deviceId != failedAttachment) waiting()
        if (resumed && page == "waiting" && recoveryDevice != null && smk37Session == null &&
            reconnectProgress == null &&
            (reconnectUntil == 0L || (returningProduct == null && bootloaderReconnect == null))) {
            openRecovery()
            return
        }
        if (page == "waiting" && instrument.midi.devices().size > 1) {
            if (reconnectProgress != null) return
            returningProfile = null
            waiting("Connect one FM-1 at a time to choose its profile.")
            return
        }
        val checkingSettingsConnection = page == "settings" && port == null && recoveryUnit == null
        if (
            (page != "waiting" && !checkingSettingsConnection) ||
                probing ||
                !midiReady ||
                current == null ||
                SystemClock.elapsedRealtime() - lastProbe < 4000
        )
            return
        val token = epoch
        probing = true
        lastProbe = SystemClock.elapsedRealtime()
        if (reconnectUntil == 0L && !checkingSettingsConnection) CabinetSession.connecting()
        reader.execute {
            val reply = runCatching { instrument.midi.open(current).use(instrument::identify) }
            runOnUiThread {
                probing = false
                if (
                    !isDestroyed &&
                        (epoch == token || checkingSettingsConnection && page == "settings") &&
                        instrument.single()?.endpoint == current.endpoint
                ) {
                    reply
                        .onSuccess {
                            port = current
                            identity = it
                            if (checkingSettingsConnection) {
                                CabinetSession.connected()
                                return@onSuccess
                            }
                            val returning = returningProfile?.takeIf { _ ->
                                SystemClock.elapsedRealtime() < reconnectUntil && it.matchesProduct(returningProduct)
                            }
                            returningProfile = null
                            returningProduct = null
                            reconnectUntil = 0
                            reconnectProgress = null
                            bootloaderReconnect = null
                            CabinetSession.connected()
                            guarded {
                                if (returning != null) {
                                    profile = returning
                                    records()
                                } else deviceList()
                            }
                        }
                        .onFailure {
                            if (checkingSettingsConnection || reconnectProgress != null) return@onFailure
                            if (returningProfile == null) ErrorLog.record(this, "USB MIDI", "identifying the FM-1", it,
                                "USB %04x:%04x".format(current.usb.vendorId, current.usb.productId))
                            waiting((it.message ?: "FM-1 identity unavailable.") +
                                "\n\nIf this is your FM-1 and it has m-bootloader, hold REC while powering on to open it in recovery mode. On an SMK-37, ${Smk37.DOWNLOAD_MODE_HINT}.",
                                keepCabinet = reconnectUntil != 0L)
                        }
                }
            }
        }
    }

    private fun openRecovery() {
        val device = instrument.recoveryDevice() ?: return waiting()
        if (loadShelf() == null) return waiting()
        base("busy", "device profiles")
        CabinetSession.connecting()
        readPage({
            val flash = instrument.openRecovery(device) {}
            try {
                val info = requireNotNull(flash.diagnostics)
                require(info.capacity == FlashLayout.SIZE) { "Unexpected flash size ${info.capacity}" }
                if (Smk37.readOnlyByChip(info.flashId, info.chipKey)) return@readPage smk37Dump(flash, info)
                val image = Recovery.readAll(ReadOnlyFlash(flash)) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                }
                // SMK-37s also carry the FM-1's flash parts: what is on the flash decides. Anything that is
                // not an FM-1 gets the read-only dump and report, never the records.
                if (!FlashLayout.analyze(image, info.chipKey).fm1Evidence || Smk37.isSmk37Hardware(image))
                    return@readPage smk37Dump(flash, info, image)
                RecoveryUnit(flash, platformSha256(image))
            } catch (e: Exception) {
                flash.close()
                throw e
            }
        }, "Identifying the connected device…", discard = { (it as? RecoveryUnit)?.close(); (it as? Smk37Dump)?.connection?.close() }, failed = { failure ->
            if (instrument.recoveryDevice()?.deviceId != device.deviceId) {
                waiting()
                return@readPage
            }
            ErrorLog.record(this, "USB", "identifying the device in download mode", failure,
                "USB %04x:%04x".format(device.vendorId, device.productId))
            failedAttachment = device.deviceId
            CabinetSession.disconnected()
            base("recoveryError", "device profiles")
            body.addView(text(failure.message ?: "Couldn’t identify the connected device.", 16, grey))
            action("retry") { openRecovery() }
        }) { loaded ->
            if (loaded is Smk37Dump) return@readPage smk37Page(loaded)
            val unit = loaded as RecoveryUnit
            if (instrument.recoveryDevice()?.deviceId != unit.attachment) {
                unit.close()
                waiting()
                return@readPage
            }
            recoveryUnit = unit
            returningProfile = null
            returningProduct = null
            reconnectUntil = 0
            bootloaderReconnect = null
            CabinetSession.connected(unit.info.uid?.let { OutgoingBackup(it, unit.imageHash) })
            deviceList()
        }
    }

    private class Smk37Dump(val report: Smk37.Report, val text: String, val saved: String, val connection: UsbBootConnection,
                            val image: ByteArray)

    /**
     * SMK-37 read-only spike: read the whole flash twice through [ReadOnlyFlash], keep it only if
     * both reads agree, save the image and its report under smk37/ in the library, close the
     * connection. Never reaches FlashWritePlan, records or profiles.
     */
    private fun smk37Dump(flash: UsbBootConnection, info: DeviceDiagnostics, first: ByteArray? = null): Smk37Dump {
        try {
            require(info.capacity == FlashLayout.SIZE) { "Unexpected flash size ${info.capacity}" }
            val readOnly = ReadOnlyFlash(flash)
            fun read() = Recovery.readAll(readOnly) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
            }
            val image = first ?: read()
            check(read().contentEquals(image)) { "Two reads of the flash differ. Reconnect and try again." }
            val report = Smk37.describe(image, info.chipKey, info.flashId)
            val text = Smk37.text(report) + "unit id     ${info.uid ?: "unknown"}\nloader      ${info.loader ?: "?"}\n"
            val store = requireNotNull(shelf) { "Choose a library folder first." }
            val dir = store.folder(store.root, "smk37")
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(Date())
            val name = "smk37-$stamp-${report.sha256.take(8)}"
            store.put(dir, "$name.bin", image)
            store.put(dir, "$name.txt", text.toByteArray())
            return Smk37Dump(report, text, "smk37/$name.bin", flash, image)
        } catch (e: Exception) {
            flash.close()
            throw e
        }
    }

    private fun smk37Page(dump: Smk37Dump) {
        dump.report.identity?.substringBeforeLast('_')?.let { smk37Model = it }
        if (smk37Session !== dump.connection) smk37Session?.close()
        smk37Session = dump.connection
        CabinetSession.disconnected()
        base("smk37", "SMK-37", back = { smk37Done() })
        body.addView(text(if (dump.report.looksLikeSmk37) "SMK-37 read (nothing was written)"
            else "Read a device that is not a recognised FM-1 or SMK-37 (nothing was written)", 18))
        body.addView(text("Saved ${dump.saved} and its report in your library.", 15, grey))
        body.addView(text(dump.text, 12, grey).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) })
        action("read again") { smk37ReadAgain() }
        if (dump.report.looksLikeSmk37 && dump.report.layout.bootValid) {
            smk37Current = dump
            action("records") { smk37RecordsPage(dump) }
            action("install firmware") { smk37InstallList(dump) }
            action("restore a dump") { smk37RestoreList(dump) }
        }
        action("SMK-37 firmware") { smk37Catalog(dump.report.identity?.substringBeforeLast('_')) }
    }

    /** The SMK-37 read last (its image is what a write plan starts from). */
    private var smk37Current: Smk37Dump? = null
    @Volatile private var smk37Writing = false

    private fun smk37Back() = smk37Current?.let { smk37Page(it) } ?: smk37Done()

    private fun smk37Records() = Smk37Records(requireNotNull(shelf ?: loadShelf()) { "Choose a library folder first." })

    /** This keyboard's profile and records; pairing first if it has none. */
    private fun smk37RecordsPage(dump: Smk37Dump) {
        val info = requireNotNull(dump.connection.diagnostics)
        smk37Current = dump
        base("smk37Records", "SMK-37 records", back = { smk37Page(dump) })
        readPage({ smk37Records().let { r -> r.profile(info)?.let { r.listing(it, info, dump.image) } } }, "Reading records…") { listing ->
            val records = smk37Records()
            val label = records.label(dump.image)
            if (listing == null) {
                body.addView(text("This SMK-37 (unit ${info.uid}) has no profile yet. Pairing it keeps its current setup " +
                    "($label) as the first record; later records switch between setups.", 16, grey))
                action("pair this SMK-37") {
                    nameDialog("profile name", "SMK-37 Elite", "next") { name ->
                        nameDialog("name of the current setup", label, "pair") { first ->
                            base("busy", "SMK-37 records")
                            readPage({ records.pair(name, info, dump.image, first) }, "Pairing and saving the current setup…",
                                failed = { smk37RecordsPage(dump); notice(it.message ?: "Pairing failed.") }) { smk37RecordsPage(dump) }
                        }
                    }
                }
                return@readPage
            }
            val current = listing.current
            body.addView(text("${listing.profile.dir.name} · on the keyboard: ${current?.dir?.name ?: "a setup not saved in a record"}", 16, grey))
            if (current == null) action("save the current setup as a record") {
                nameDialog("record name", label, "save") { name ->
                    readPage({ val r = requireNotNull(shelf).create(listing.profile, name); records.backup(listing.profile, r, dump.image, info) },
                        "Saving…", failed = { notice(it.message ?: "Saving failed.") }) { smk37RecordsPage(dump) }
                }
            } else action("back up ${current.dir.name}") {
                readPage({ records.backup(listing.profile, current, dump.image, info) }, "Saving…",
                    failed = { notice(it.message ?: "Saving failed.") }) { notice("Saved ${current.dir.name}."); smk37RecordsPage(dump) }
            }
            for ((r, save) in listing.records) {
                val here = r.id == current?.id
                val what = save?.let { "${it.info.optString("firmware").ifBlank { "?" }} · ${date(it.time)}" } ?: "no backups"
                action("${r.dir.name}${if (here) " · on keyboard" else ""}") { smk37RecordMenu(dump, listing, r, here) }
                body.addView(text(what, 13, grey))
            }
            action("+ new record") { smk37NewRecord(dump, listing) }
        }
    }

    private fun smk37RecordMenu(dump: Smk37Dump, listing: Smk37Records.Listing, r: Record, here: Boolean) {
        val opts = mutableListOf<String>()
        if (!here) opts += "switch to this record"
        opts += "earlier backups"
        if (!here) opts += "delete record"
        AlertDialog.Builder(this).setTitle(r.dir.name).setItems(opts.toTypedArray()) { _, i ->
            guarded {
                when (opts[i]) {
                    "switch to this record" -> {
                        val save = requireNotNull(shelf).history(r).firstOrNull() ?: error("This record has no backups.")
                        smk37Switch(dump, listing, r, save)
                    }
                    "earlier backups" -> {
                        val saves = requireNotNull(shelf).history(r)
                        if (saves.isEmpty()) notice("This record has no backups.")
                        else AlertDialog.Builder(this).setTitle("${r.dir.name}: restore which backup?")
                            .setItems(saves.map { "${date(it.time)} · ${it.info.optString("firmware")}" }.toTypedArray()) { _, j ->
                                guarded { smk37Switch(dump, listing, r, saves[j]) }
                            }.setNegativeButton("cancel", null).show()
                    }
                    "delete record" -> AlertDialog.Builder(this).setTitle("Delete “${r.dir.name}”?")
                        .setMessage("This deletes the record and all its backups from your phone. It leaves the SMK-37 untouched.")
                        .setNegativeButton("cancel", null).setPositiveButton("delete") { _, _ ->
                            guarded { check(r.dir.delete()) { "The folder could not be deleted." }; smk37RecordsPage(dump) }
                        }.show()
                }
            }
        }.setNegativeButton("close", null).show()
    }

    /** The record the current setup is saved into before a switch: its own, or a new one named after it. */
    private fun smk37From(listing: Smk37Records.Listing, label: String): () -> Record = {
        listing.current ?: run {
            val store = requireNotNull(shelf)
            var name = validName(label)
            var n = 2
            while (listing.profile.dir.findFile(name) != null) name = validName("$label $n").also { n++ }
            store.create(listing.profile, name)
        }
    }

    private fun smk37Switch(dump: Smk37Dump, listing: Smk37Records.Listing, r: Record, save: Save) {
        val info = requireNotNull(dump.connection.diagnostics)
        val records = smk37Records()
        base("busy", "SMK-37 records")
        readPage({ records.restorePlan(dump.image, info, r, save) }, "Checking ${r.dir.name}…",
            failed = { smk37RecordsPage(dump); notice(it.message ?: "This backup can't be restored.") }) { plan ->
            if (plan.changedSectors.isEmpty()) { smk37RecordsPage(dump); notice("The keyboard already holds this backup."); return@readPage }
            val from = smk37From(listing, records.label(dump.image))
            smk37Confirm(dump, plan, "Switch to ${r.dir.name}?",
                "Saves the current setup into ${listing.current?.dir?.name ?: "a new record"} first, then writes " +
                    "${plan.changedSectors.size} sectors: firmware, settings and presets as saved on ${date(save.time)}.",
                wrap = { write ->
                    var after: ByteArray? = null
                    records.switch(listing.profile, info, dump.image, from(), { r }) { write().also { after = it } }
                    requireNotNull(after)
                },
                done = { smk37RecordsPage(it) })
        }
    }

    private fun smk37NewRecord(dump: Smk37Dump, listing: Smk37Records.Listing) {
        val info = requireNotNull(dump.connection.diagnostics)
        val model = dump.report.identity?.substringBeforeLast('_')
            ?: return notice("This SMK-37's model is unknown: restore one of its records instead.")
        base("smk37Install", "new record", back = { smk37RecordsPage(dump) })
        body.addView(text("A new record starts from a package for the $model (from smk37/firmware). The current setup is saved first.", 15, grey))
        readPage({
            smk37FirmwareDir().listFiles().filter { it.name?.endsWith(".fwsc", true) == true }.sortedByDescending { it.lastModified() }
                .mapNotNull { f -> runCatching { FirmwarePackage.inspectSmk37(requireNotNull(shelf).bytes(f)).identity }.getOrNull()
                    ?.takeIf { it.model == model }?.let { f to it } }
        }, "Reading smk37/firmware…") { files ->
            if (files.isEmpty()) body.addView(text("None yet for the $model.", 15, grey))
            for ((f, id) in files) action("${f.name}  ($id)") {
                nameDialog("record name", f.name!!.removeSuffix(".fwsc").substringBeforeLast('-'), "next") { name ->
                    if (listing.profile.dir.findFile(name) != null) return@nameDialog notice("A record with this name already exists.")
                    val records = smk37Records()
                    base("busy", "new record")
                    readPage({ Smk37WritePlan.install(dump.image, info, requireNotNull(shelf).bytes(f)) }, "Checking ${f.name}…",
                        failed = { smk37RecordsPage(dump); notice(it.message ?: "This package can't be installed.") }) { plan ->
                        val from = smk37From(listing, records.label(dump.image))
                        smk37Confirm(dump, plan, "New record “$name” with ${plan.label}?",
                            "Saves the current setup into ${listing.current?.dir?.name ?: "a new record"} first, then writes " +
                                "${plan.changedSectors.size} sectors of the firmware area. Settings and presets carry over.",
                            wrap = { write ->
                                var after: ByteArray? = null
                                records.switch(listing.profile, info, dump.image, from(), { requireNotNull(shelf).create(listing.profile, name) }) {
                                    write().also { after = it }
                                }
                                requireNotNull(after)
                            },
                            done = { smk37RecordsPage(it) })
                    }
                }
            }
            action("SMK-37 firmware") { smk37Catalog(model) }
        }
    }

    /** Downloaded packages for this keyboard's model, newest first. */
    private fun smk37InstallList(dump: Smk37Dump) {
        val model = dump.report.identity?.substringBeforeLast('_')
        base("smk37Install", "install firmware", back = ::smk37Back)
        if (model == null) {
            body.addView(text("This SMK-37 has no SMK-37 firmware on it, so its model is unknown: restore one of its dumps instead.", 16, grey))
            return
        }
        body.addView(text("Packages for the $model in smk37/firmware. Download more from the SMK-37 firmware list.", 15, grey))
        readPage({
            smk37FirmwareDir().listFiles().filter { it.name?.endsWith(".fwsc", true) == true }
                .sortedByDescending { it.lastModified() }
                .mapNotNull { f ->
                    runCatching { FirmwarePackage.inspectSmk37(requireNotNull(shelf).bytes(f)).identity }.getOrNull()
                        ?.takeIf { it.model == model }?.let { f to it }
                }
        }, "Reading smk37/firmware…") { files ->
            if (files.isEmpty()) body.addView(text("None yet for the $model.", 15, grey))
            for ((f, id) in files) action("${f.name}  ($id)") { smk37PlanInstall(dump, f) }
            action("SMK-37 firmware") { smk37Catalog(model) }
        }
    }

    private fun smk37PlanInstall(dump: Smk37Dump, file: androidx.documentfile.provider.DocumentFile) {
        val info = requireNotNull(dump.connection.diagnostics)
        base("busy", "install firmware")
        readPage({ Smk37WritePlan.install(dump.image, info, requireNotNull(shelf).bytes(file)) }, "Checking ${file.name}…",
            failed = { smk37InstallList(dump); notice(it.message ?: "This package can't be installed.") }) { plan ->
            smk37Confirm(dump, plan, "Install ${plan.label} (${file.name})?",
                "Writes ${plan.changedSectors.size} sectors of the firmware area. Settings and presets stay as they are.")
        }
    }

    /** This keyboard's own dumps in smk37/: those whose report names its unit ID. */
    private fun smk37RestoreList(dump: Smk37Dump) {
        val info = requireNotNull(dump.connection.diagnostics)
        base("smk37Restore", "restore a dump", back = ::smk37Back)
        body.addView(text("This keyboard's dumps in smk37/ (matched by its unit ID ${info.uid}).", 15, grey))
        readPage({
            val store = requireNotNull(shelf)
            val dir = store.folder(store.root, "smk37")
            val files = dir.listFiles().toList()
            val reports = files.filter { it.name?.endsWith(".txt") == true }
                .associateBy({ it.name!!.removeSuffix(".txt").substringAfterLast('-') }, { String(store.bytes(it, 65536)) })
            files.filter { it.name?.endsWith(".bin") == true && it.length() == FlashLayout.SIZE.toLong() }
                .sortedByDescending { it.lastModified() }
                .mapNotNull { f ->
                    val text = reports[f.name!!.removeSuffix(".bin").substringAfterLast('-')] ?: return@mapNotNull null
                    fun field(name: String) = text.lineSequence().firstOrNull { it.startsWith(name) }?.substring(12)?.trim()
                    if (field("unit id") != info.uid) return@mapNotNull null
                    val part = field("flash part")?.substringBefore(' ')?.removePrefix("0x")?.toLongOrNull(16) ?: return@mapNotNull null
                    val key = field("chip key")?.removePrefix("0x")?.toIntOrNull(16) ?: return@mapNotNull null
                    Triple(f, DeviceDiagnostics(part, key, FlashLayout.SIZE, info.uid), field("identity"))
                }
        }, "Reading smk37/…") { dumps ->
            if (dumps.isEmpty()) body.addView(text("No dumps of this keyboard yet.", 15, grey))
            for ((f, backupInfo, identity) in dumps) action("${f.name}  (${identity ?: "?"})") {
                base("busy", "restore a dump")
                readPage({ Smk37WritePlan.restore(dump.image, info, requireNotNull(shelf).bytes(f, FlashLayout.SIZE), backupInfo, f.name!!) },
                    "Checking ${f.name}…", failed = { smk37RestoreList(dump); notice(it.message ?: "This dump can't be restored.") }) { plan ->
                    if (plan.changedSectors.isEmpty()) { smk37RestoreList(dump); notice("The keyboard already holds this dump."); return@readPage }
                    smk37Confirm(dump, plan, "Restore ${f.name}?",
                        "Writes ${plan.changedSectors.size} sectors: firmware, settings and presets as they were in this dump.")
                }
            }
        }
    }

    private fun smk37Confirm(dump: Smk37Dump, plan: Smk37WritePlan, title: String, what: String,
                             wrap: ((() -> ByteArray) -> ByteArray)? = null, done: ((Smk37Dump) -> Unit)? = null) {
        if (done == null) smk37Page(dump) else smk37RecordsPage(dump)
        AlertDialog.Builder(this).setTitle(title).setMessage(
            "$what\n\nNever written: the boot area (m-bootloader), key calibration, pairings, factory sounds, the calibration " +
                "copy and Bluetooth address.\n\njukebox checks the flash is unchanged since it was read (that read is saved as " +
                "${dump.saved}), writes, then reads back every sector. Keep the keyboard connected until it says done.\n\n" +
                "If a write ever fails: ${Smk37.DOWNLOAD_MODE_HINT} and restore a dump."
        ).setNegativeButton("cancel", null).setPositiveButton(if (plan.kind == Smk37WritePlan.Kind.INSTALL) "install" else "restore") { _, _ ->
            guarded { smk37Write(dump, plan, wrap, done) }
        }.show()
    }

    private fun smk37Write(dump: Smk37Dump, plan: Smk37WritePlan,
                           wrap: ((() -> ByteArray) -> ByteArray)? = null, done: ((Smk37Dump) -> Unit)? = null) {
        val flash = dump.connection
        check(smk37Session === flash) { "The SMK-37 session ended. Read it again." }
        smk37Writing = true
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        base("smk37Writing", "writing")
        val status = text("Writing ${plan.label}… keep the keyboard connected.", 17, grey)
        body.addView(status)
        reader.execute {
            val result = runCatching {
                val write = {
                    Smk37Writer.apply(flash, dump.image, plan) { pct -> runOnUiThread { status.text = "Writing ${plan.label}… $pct%" } }
                }
                wrap?.invoke(write) ?: write()
            }
            // The verified image as a new dump, so the next plan starts from it and the history keeps it.
            val saved = result.mapCatching { after ->
                val store = requireNotNull(shelf)
                val dir = store.folder(store.root, "smk37")
                val info = requireNotNull(flash.diagnostics)
                val report = Smk37.describe(after, info.chipKey, info.flashId)
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(Date())
                val name = "smk37-$stamp-${report.sha256.take(8)}"
                val text = Smk37.text(report) + "unit id     ${info.uid ?: "unknown"}\nloader      ${info.loader ?: "?"}\n" +
                    "written     ${plan.kind.name.lowercase()} ${plan.label}\n"
                store.put(dir, "$name.bin", after)
                store.put(dir, "$name.txt", text.toByteArray())
                Smk37Dump(report, text, "smk37/$name.bin", flash, after)
            }
            runOnUiThread {
                smk37Writing = false
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (isDestroyed) { flash.close(); return@runOnUiThread }
                saved.onSuccess { next ->
                    if (done != null) done(next) else smk37Page(next)
                    notice("Done: ${plan.label} written and every sector verified. Switch the SMK-37 off and on to start it.")
                }.onFailure { e ->
                    ErrorLog.record(this, "USB", "writing the SMK-37", e, plan.label)
                    base("smk37Done", "SMK-37", back = { smk37Done() })
                    body.addView(text("The write stopped: ${e.message}\n\nThe boot area was not touched. " +
                        "${Smk37.DOWNLOAD_MODE_HINT.replaceFirstChar { it.uppercase() }} to reach download mode again, then restore a dump " +
                        "(the read before this write is ${dump.saved}).", 16, grey))
                }
            }
        }
    }

    /** Reads again over the session that is still open: a new connection would find the loader silent. */
    private fun smk37ReadAgain() {
        val held = smk37Session ?: return waiting()
        val info = requireNotNull(held.diagnostics)
        smk37Session = null // the read owns it now: smk37Page takes it back, a failure closes it
        base("busy", "SMK-37")
        readPage({ smk37Dump(held, info) }, "Reading the SMK-37 again…",
            discard = { it.connection.close() },
            failed = { failure ->
                base("smk37Done", "SMK-37", back = { smk37Done() })
                body.addView(text((failure.message ?: "Reading failed.") +
                    "\n\nUnplug the SMK-37, then plug it back in download mode to read it again.", 16, grey))
            }) { smk37Page(it) }
    }

    private fun smk37Done() {
        base("smk37Done", "SMK-37")
        body.addView(text("Done. Unplug the SMK-37 (nothing was written to it).\n\nTo read it again, plug it back in download mode: ${Smk37.DOWNLOAD_MODE_HINT}.", 17, grey))
        action("SMK-37 firmware") { smk37Catalog(smk37Model) }
    }

    /** The model of the SMK-37 last read (its firmware's identity), for the firmware list. */
    private var smk37Model: String? = null

    /**
     * mutant.cloud's and genkigenki's lists, merged; each from the copy kept the last time it loaded when it can't
     * be fetched. The flag: at least one list is such a copy (or missing).
     */
    private fun smk37Releases(refresh: Boolean): Pair<List<Smk37Catalog.Release>, Boolean> {
        fun <T> load(file: String, url: String, parse: (String) -> List<T>): Pair<List<T>?, Boolean> {
            val cache = java.io.File(filesDir, file)
            val stale = refresh || !cache.exists() || System.currentTimeMillis() - cache.lastModified() > 6 * 3600_000L
            val online = if (stale) runCatching { String(Smk37Catalog.fetch(url), Charsets.UTF_8) }
                .getOrNull()?.takeIf { runCatching { parse(it) }.isSuccess }?.also { cache.writeText(it) } else null
            val text = online ?: cache.takeIf { it.exists() }?.readText()
            return text?.let { runCatching { parse(it) }.getOrNull() } to (stale && online == null)
        }
        val (mutant, mutantOld) = load("smk37-mutant.json", Smk37Catalog.MUTANT, Smk37Catalog::parseMutant)
        val (genki, genkiOld) = load("smk37-catalog.html", Smk37Catalog.SITE, Smk37Catalog::parse)
        if (mutant == null && genki == null) error("Couldn't load the SMK-37 firmware lists. Check the connection and try again.")
        return Smk37Catalog.merge(mutant.orEmpty(), genki.orEmpty()) to (mutantOld || genkiOld)
    }

    private fun smk37FirmwareDir(): androidx.documentfile.provider.DocumentFile {
        val store = requireNotNull(shelf ?: loadShelf()) { "Choose a library folder first." }
        return store.folder(store.folder(store.root, "smk37"), "firmware")
    }

    private fun smk37Catalog(model: String?, refresh: Boolean = false) {
        val chosen = model?.takeIf { it in Smk37Catalog.modelKeys } ?: "SMK-37 Elite"
        smk37Model = chosen
        base("smk37Catalog", "SMK-37 firmware", back = { if (smk37Session != null) smk37Done() else waiting() })
        body.addView(text("Packages for the $chosen. Installing on an SMK-37 isn't enabled yet: jukebox downloads, " +
            "checks and keeps them in smk37/firmware in your library.", 15, grey))
        val models = Smk37Catalog.modelKeys.keys.toList()
        action("show ${models[(models.indexOf(chosen) + 1) % models.size]} packages") {
            smk37Catalog(models[(models.indexOf(chosen) + 1) % models.size])
        }
        readPage({
            val (releases, offline) = smk37Releases(refresh)
            val dir = runCatching { smk37FirmwareDir() }.getOrNull()
            val have = dir?.listFiles()?.associate { it.name to it.length() }.orEmpty()
            Triple(releases, offline, have)
        }, "Reading the SMK-37 firmware list…") { (releases, offline, have) ->
            if (offline) body.addView(text("Offline: showing the lists from the last time they loaded.", 14, grey))
            for (r in releases) {
                val pkg = r.packages[chosen] ?: continue
                val saved = have[pkg.fileName] == pkg.size.toLong()
                action("${r.name} ${r.version}${if (r.prerelease) " (prerelease)" else ""}${if (saved) " ✓" else ""}") {
                    smk37Release(r, pkg, saved)
                }
                if (r.credit.isNotBlank()) body.addView(text(r.credit, 13, grey))
            }
            action("refresh list") { smk37Catalog(chosen, refresh = true) }
            body.addView(text(Smk37Catalog.CREDIT, 12, grey))
        }
    }

    private fun smk37Release(r: Smk37Catalog.Release, pkg: Smk37Catalog.Package, saved: Boolean) {
        val details = buildString {
            if (r.about.isNotBlank()) append(r.about).append("\n\n")
            if (r.credit.isNotBlank()) append(r.credit).append("\n")
            r.source?.let { append("source: ").append(it).append("\n") }
            append("listed on ${r.listedOn}${if (r.prerelease) " (a prerelease)" else ""}\n")
            append("package: ${pkg.fileName} (${pkg.product})\n")
            append("SHA-256: ${pkg.sha256.take(16)}…\n\n")
            append(if (saved) "Saved in smk37/firmware." else "Installing on an SMK-37 isn't enabled yet; download keeps it in smk37/firmware.")
        }
        val dialog = AlertDialog.Builder(this).setTitle("${r.name} ${r.version}").setMessage(details)
            .setNegativeButton("close", null)
        r.source?.takeIf { it.startsWith("https://") }?.let { url ->
            dialog.setNeutralButton("source") { _, _ -> guarded { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
        }
        if (!saved) dialog.setPositiveButton("download") { _, _ -> guarded { smk37Download(r, pkg) } }
        dialog.show()
    }

    private fun smk37Download(r: Smk37Catalog.Release, pkg: Smk37Catalog.Package) {
        base("busy", "SMK-37 firmware")
        readPage({
            val bytes = Smk37Catalog.fetch(pkg.url, FirmwarePackage.MAX_SIZE)
            Smk37Catalog.verify(pkg, bytes)
            val dir = smk37FirmwareDir()
            dir.findFile(pkg.fileName)?.delete()
            requireNotNull(shelf).put(dir, pkg.fileName, bytes)
        }, "Downloading ${r.name} ${r.version}…", failed = { failure ->
            smk37Catalog(pkg.model)
            notice(failure.message ?: "Download failed.")
        }) {
            smk37Catalog(pkg.model)
            notice("Saved ${pkg.fileName} in smk37/firmware (checked: size, SHA-256, ${pkg.product}).")
        }
    }

    private fun selectRecoveryProfile(p: Profile) {
        val unit = requireNotNull(recoveryUnit)
        AlertDialog.Builder(uiContext).setTitle("Pair this unit with ${p.dir.name}?")
            .setMessage("Physical unit ID: ${unit.info.uid}")
            .setNegativeButton("cancel", null)
            .setPositiveButton("pair") { _, _ -> guarded {
                check(instrument.recoveryDevice()?.deviceId == unit.attachment) { "Device disconnected." }
                shelf!!.bind(p, unit.info)
                shelf!!.selectProfile(p)
                profile = p
                records()
            } }.show()
    }

    private fun loadShelf(): Shelf? {
        val uri = prefs.getString("root", null) ?: return null
        return Shelf(applicationContext, Uri.parse(uri)).also { shelf = it }
    }

    private fun showLibrarySetup() {
        if (libraryPickerOpen || preparingLibrary || librarySetupDialog?.isShowing == true) return
        val prepared = prefs.getString("libraryGuide", null) != null
        if (!prepared && librarySetupError == null) {
            preparingLibrary = true
            val context = applicationContext
            catalogReader.execute {
                val result = runCatching {
                    prepareLibrary(context.contentResolver).also {
                        prefs.edit().putString("libraryGuide", it.toString()).commit()
                    }
                }
                runOnUiThread {
                    preparingLibrary = false
                    librarySetupError = result.exceptionOrNull()?.let {
                        "Couldn't prepare $LIBRARY_PATH. Check that storage is available and try again."
                    }
                }
            }
            return
        }
        librarySetupDialog = AlertDialog.Builder(uiContext)
            .setTitle("Set up your jukebox library")
            .setMessage(librarySetupError ?: (
                "Backups and firmware downloads are saved in $LIBRARY_PATH for safekeeping and restoring elsewhere. " +
                    "Setup leaves existing files untouched.\n\nTap Use this folder, then Allow."
            ))
            .setCancelable(false)
            .setPositiveButton(if (prepared) "proceed" else "retry") { _, _ ->
                librarySetupError = null
                if (prepared) {
                    try {
                        chooseFolder(setup = true)
                    } catch (e: Exception) {
                        librarySetupError = "Couldn't open the Android folder picker. Please try again."
                    }
                }
            }.show()
    }

    private fun chooseFolder(setup: Boolean = false) {
        val uri = prefs.getString("root", null)?.let(Uri::parse) ?: libraryStartUri
        val i =
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri)
        i.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        startActivityForResult(i, if (setup) 53 else 51)
        libraryPickerOpen = setup
    }

    @Deprecated("Platform folder picker")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == 52) {
            val samePage = pickerEpoch == epoch
            pickerEpoch = null
            if (!samePage) return
            val uri = data?.data
            if (result != RESULT_OK || uri == null) catalog(null)
            else inspectFile(uri)
            return
        }
        val setup = request == 53
        if (setup) libraryPickerOpen = false
        if ((!setup && request != 51) || result != RESULT_OK) return
        val uri = data?.data ?: return
        val acceptFolder = {
            check(!setup || isDefaultLibrary(uri)) {
                "Open Downloads → jukebox, then tap Use this folder."
            }
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            val next = Shelf(applicationContext, uri)
            val guideFailure = runCatching { next.refreshGuide() }.exceptionOrNull()
            prefs.edit().putString("root", uri.toString()).remove("libraryGuide").commit()
            returningProfile = null
            shelf = next
            deviceListSnapshot = null
            pendingProfileError = null
            refreshCatalog(uri)
            profile = null
            recordSession = null
            if (recoveryUnit != null) deviceList()
            else if (setup) {
                lastWaiting = ""
                waiting()
            }
            else if (port != null) deviceList() else settings()
            if (guideFailure != null) notice(guideFailure.message ?: "Could not refresh the library guide.")
        }
        if (setup) {
            runCatching(acceptFolder).onFailure {
                librarySetupError = it.message ?: "Couldn't open $LIBRARY_PATH. Please try again."
            }
        } else guarded(acceptFolder)
    }

    private fun settings() {
        base(
            "settings",
            "settings",
            { if (port == null && recoveryUnit == null) waiting() else if (profile != null) records() else deviceList() },
        )
        addHeadingAction(ImageButton(uiContext).apply {
            setImageResource(if (nightMode) R.drawable.theme_sun else R.drawable.theme_moon)
            setColorFilter(colors.themeIcon)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = if (nightMode) "Switch to light mode" else "Switch to dark mode"
            tooltipText = contentDescription
            background = android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(colors.keyPressed),
                    raisedCircle(),
                    null,
                ),
                dp(2),
            )
            setPadding(0, 0, 0, dp(3))
            setOnClickListener { guarded(::toggleNightMode) }
        })
        body.addView(text("jukebox v${BuildConfig.VERSION_NAME}", 14, grey))
        settingsSpace()
        val path = prefs.getString("root", null)?.let { libraryLocation(Uri.parse(it)) } ?: LIBRARY_PATH
        body.addView(text("library folder: $path", 15, grey).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        })
        action("choose folder") { chooseFolder() }
        settingsSpace()
        action("install m-bootloader", ::confirmBootloaderInstall)
        settingsSpace()
        action("error log") {
            val report = ErrorLog.latest(this)
            if (report == null) notice("No errors recorded yet.")
            else AlertDialog.Builder(uiContext).setTitle("most recent error").setMessage(report)
                .setNegativeButton("close",null).setPositiveButton("copy"){ _,_ ->
                    getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(
                        android.content.ClipData.newPlainText("jukebox error log",report))
                }.show()
        }
        settingsSpace()
        action("jukebox GitHub") { link(JUKEBOX_GITHUB) }
        settingsSpace()
        body.addView(
            text(
                "Firmware list from The Firmware Hub (CC BY 4.0), filtered by chip. Packages belong to their makers.",
                14,
                grey,
            )
        )
        action("the firmware hub") { link("https://thefirmwarehub.com") }
        action("open-source notices") {
            notice(assets.open("notices.txt").bufferedReader().use { it.readText() })
        }
        settingsSpace()
        action("SMK-37 firmware") { smk37Catalog(smk37Model) }
        body.addView(text(Smk37Catalog.CREDIT, 14, grey))
    }

    private fun toggleNightMode() {
        val scrollY = (body.parent as ScrollView).scrollY
        val now = SystemClock.uptimeMillis()
        nightMode = !nightMode
        prefs.edit().putBoolean("nightMode", nightMode).apply()
        applySystemBarPalette()
        if (nightMode) {
            nightShutdown = CabinetSession.motion.standbyTransition(now)
        } else {
            nightShutdown = null
            val midiAttached = port?.let { instrument.single()?.endpoint == it.endpoint } == true
            val recoveryAttached = recoveryUnit?.let { instrument.recoveryStillAttached(it.attachment) } == true
            CabinetSession.motion.resumeFromStandby(now, midiAttached || recoveryAttached)
        }
        settings()
        val scroll = body.parent as ScrollView
        scroll.post { scroll.scrollTo(0, scrollY) }
    }

    private fun settingsSpace() {
        body.addView(Space(this), LinearLayout.LayoutParams(-1, dp(12)))
    }

    private fun confirmBootloaderInstall() {
        val selected = profile
        val connected = instrument.single() != null || instrument.recoveryDevice() != null
        when {
            !connected -> notice("Connect an FM-1 and select a device profile, then try again.")
            selected == null -> notice("Select a device profile, then try again.")
            else -> {
                val token = epoch
                AlertDialog.Builder(uiContext)
                    .setTitle("Install m-bootloader 2.4 on ${selected.dir.name}?")
                    .setNegativeButton("cancel", null)
                    .setPositiveButton("proceed") { _, _ ->
                        guarded {
                            check(epoch == token && profile == selected) {
                                "The connection changed. Select a device profile, then try again."
                            }
                            launchTransfer(TransferAction.BOOTLOADER)
                        }
                    }
                    .show()
            }
        }
    }

    private fun link(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun deviceList() {
        profile = null
        base("devices", "device profiles")
        val root = prefs.getString("root", null)
        if (root == null) {
            body.addView(
                text(
                    "Choose or create Downloads/jukebox to store your records and firmware.",
                    16,
                    grey,
                )
            )
            action("choose library folder") { chooseFolder() }
            return
        }
        val indicator = refreshIndicator()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(list)
        val scroll = body.parent as ScrollView
        var displayed: DeviceListSnapshot? = null
        onProfilesUpdated = {
            indicator.visibility = if (checkingProfiles || copyingProfile) View.VISIBLE else View.GONE
            val snapshot = deviceListSnapshot?.takeIf { it.root == root }
            if (snapshot != null && snapshot !== displayed) {
                val offset = scroll.scrollY
                displayed = snapshot
                shelf = snapshot.store
                list.removeAllViews()
                guarded { profileRows(snapshot.store, recoveryUnit?.info, snapshot.rows, list) }
                if (offset > 0) list.post { scroll.scrollTo(0, offset) }
            } else if (snapshot == null && !checkingProfiles && !copyingProfile && list.childCount == 0) {
                list.addView(button("choose library folder") { chooseFolder() })
            }
            showProfileError()
        }
        if (copyingProfile) onProfilesUpdated?.invoke() else refreshProfiles(root)
    }

    private fun readDeviceList(root: String, store: Shelf = Shelf(applicationContext, Uri.parse(root))) =
        DeviceListSnapshot(root, store, store.profiles().map { profile ->
            DeviceRow(profile, profile.dir.name ?: "profile", art.device(store, profile), store.boundUid(profile))
        })

    private fun updateCachedProfile(oldUri: Uri?, updated: DeviceRow? = null) {
        val snapshot = deviceListSnapshot ?: return
        if (snapshot.root != prefs.getString("root", null)) return
        val index = snapshot.rows.indexOfFirst {
            it.profile.dir.uri == oldUri || it.profile.dir.uri == updated?.profile?.dir?.uri
        }
        val rows = snapshot.rows.toMutableList()
        if (index >= 0) {
            if (updated == null) rows.removeAt(index) else rows[index] = updated
        } else if (updated != null) rows.add(updated)
        deviceListSnapshot = snapshot.copy(rows = rows)
    }

    private fun refreshProfiles(root: String) {
        val request = ++deviceListRequest
        checkingProfiles = true
        onProfilesUpdated?.invoke()
        profileReader.execute {
            val result = runCatching { readDeviceList(root) }
            runOnUiThread {
                if (isDestroyed || request != deviceListRequest || prefs.getString("root", null) != root) return@runOnUiThread
                checkingProfiles = false
                result.onSuccess { deviceListSnapshot = it }
                    .onFailure { pendingProfileError = "Couldn’t load profiles" to (it.message ?: "Library unavailable.") }
                onProfilesUpdated?.invoke()
            }
        }
    }

    private fun showProfileError() {
        if (!resumed || page != "devices") return
        val (title, message) = pendingProfileError ?: return
        pendingProfileError = null
        AlertDialog.Builder(uiContext).setTitle(title).setMessage(message).setPositiveButton("OK", null).show()
    }

    private fun copyProfile(store: Shelf, source: Profile, name: String, chip: String, icon: Int) {
        if (copyingProfile) error("A profile copy is already in progress.")
        val root = requireNotNull(prefs.getString("root", null))
        val sourceName = source.dir.name ?: "profile"
        copyingProfile = true
        checkingProfiles = false
        deviceListRequest++
        deviceList()
        profileReader.execute {
            val copy = runCatching { store.duplicateProfile(source, name, chip, LibraryArt.deviceNames[icon]) }
            val refreshed = copy.getOrNull()?.let { runCatching { readDeviceList(root, store) } }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                copyingProfile = false
                val currentRoot = prefs.getString("root", null)
                if (currentRoot != root) {
                    if (page == "devices" && currentRoot != null) refreshProfiles(currentRoot)
                    return@runOnUiThread
                }
                copy.onFailure {
                    pendingProfileError = "Couldn’t duplicate $sourceName" to
                        (it.message ?: "Could not finish copying the profile.")
                }
                refreshed?.onSuccess { deviceListSnapshot = it }?.onFailure {
                    val created = copy.getOrThrow()
                    val row = DeviceRow(created, created.dir.name ?: name, icon, null)
                    val previous = deviceListSnapshot?.takeIf { it.root == root }
                    deviceListSnapshot = DeviceListSnapshot(root, store, previous?.rows.orEmpty() + row)
                    pendingProfileError = "Couldn’t refresh profiles" to (it.message ?: "Library unavailable.")
                }
                onProfilesUpdated?.invoke()
            }
        }
    }

    private fun profileRows(store: Shelf, info: DeviceDiagnostics?, allProfiles: List<DeviceRow>, host: LinearLayout) {
        // (SMK-37 profiles have their own list, from download mode)
        val profiles = allProfiles.filter { it.profile.board == "fm1" }
        val matches = if (info == null) emptyList() else profiles.filter { it.uid == requireNotNull(info.uid) }
        check(matches.size <= 1) { "Multiple profiles are paired with this unit." }
        val known = matches.singleOrNull()
        val chip = info?.let { ChipDetector.classify(it.flashId).name.lowercase() }
        host.addView(button("+ new profile") { newDevice(null) }.apply { isEnabled = known == null })
        profiles.forEach { entry ->
            val p = entry.profile
            val matched = known === entry
            val selectable = info == null || matched ||
                (known == null && entry.uid == null && (p.chip == "unknown" || p.chip == chip))
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val label = entry.name + if (matched) "  ·  connected" else ""
            row.addView(button(label) {
                when {
                    p.chip == "unknown" -> newDevice(p)
                    info != null && !matched -> selectRecoveryProfile(p)
                    else -> { store.selectProfile(p); profile = p; records() }
                }
            }.withArt(LibraryArt.devices[entry.icon], 58, 39).apply {
                isEnabled = selectable
                if (!selectable) alpha = 0.45f
            }, LinearLayout.LayoutParams(0,-2,1f))
            row.addView(button("⋯") { deviceMenu(p) }.apply { contentDescription = "Device options for ${entry.name}" })
            libraryCard(row, parent = host)
        }
    }

    private fun deviceMenu(p: Profile) {
        AlertDialog.Builder(uiContext).setTitle(p.dir.name)
            .setItems(arrayOf("edit", "device icon", "duplicate", "delete")) { _, option ->
            if (option == 0) newDevice(p)
            else if (option == 1) {
                val store = shelf!!
                pickArt("device icon", LibraryArt.deviceNames, LibraryArt.devices, art.device(store, p)) {
                    guarded {
                        store.saveDeviceArt(p, LibraryArt.deviceNames[it])
                        updateCachedProfile(p.dir.uri, DeviceRow(p, p.dir.name ?: "profile", it, store.boundUid(p)))
                        deviceList()
                    }
                }
            }
            else if (option == 2) newDevice(p, duplicate = true)
            else AlertDialog.Builder(uiContext).setTitle("Delete ${p.dir.name}?")
                .setMessage("This permanently deletes this device profile, its records, and every backup and file in its folder. Offline firmware installers are kept.")
                .setNegativeButton("cancel",null).setPositiveButton("delete") { _,_ ->
                    guarded {
                        val store = shelf!!
                        val key = p.dir.uri.toString()
                        val listKey = recordListKey(store, p)
                        store.deleteProfile(p)
                        updateCachedProfile(Uri.parse(key))
                        if (recordSession?.key == listKey) recordSession = null
                        recordListCache.forget(listKey)
                        art.removeDevice(key)
                        deviceList()
                    }
                }.show()
        }.show()
    }

    private fun newDevice(existing: Profile?, duplicate: Boolean = false) {
        val title = when {
            duplicate -> "duplicate profile"
            existing != null -> "edit profile"
            else -> "new profile"
        }
        base("newdevice", title, ::deviceList)
        val name =
            EditText(uiContext).apply {
                hint = "profile name"
                setSingleLine()
                setText(existing?.dir?.name)
            }
        body.addView(name)
        body.addView(text("flash chip", 17))
        val choices = RadioGroup(this)
        for (label in listOf("old", "new")) choices.addView(
            RadioButton(uiContext).apply {
                id = View.generateViewId()
                text = label
            }
        )
        for (i in 0 until choices.childCount) {
            val radio = choices.getChildAt(i) as RadioButton
            if (recoveryUnit != null && existing == null) radio.isEnabled = radio.text == ChipDetector.classify(recoveryUnit!!.info.flashId).name.lowercase()
            if (radio.text == (existing?.chip ?: recoveryUnit?.let { ChipDetector.classify(it.info.flashId).name.lowercase() })) choices.check(radio.id)
        }
        body.addView(choices)
        body.addView(text("device icon", 17))
        var selectedIcon = existing?.let { art.device(shelf!!, it) } ?: 0
        lateinit var iconPicker: Button
        fun updateIconPreview() {
            iconPicker.text = "${LibraryArt.deviceNames[selectedIcon]}  ·  change icon"
            iconPicker.withArt(LibraryArt.devices[selectedIcon], 58, 39)
        }
        iconPicker = button("") {
            pickArt("device icon", LibraryArt.deviceNames, LibraryArt.devices, selectedIcon) { index ->
                selectedIcon = index
                updateIconPreview()
            }
        }
        updateIconPreview()
        body.addView(iconPicker, LinearLayout.LayoutParams(-1, -2))
        val label = when {
            duplicate -> "create profile"
            existing != null -> "save changes"
            recoveryUnit != null -> "create and pair"
            else -> "create profile"
        }
        action(label) {
            val chip =
                choices.findViewById<RadioButton>(choices.checkedRadioButtonId)?.text?.toString()
                    ?: error("Choose old or new.")
            if (duplicate) {
                copyProfile(requireNotNull(shelf), requireNotNull(existing), validName(name.text.toString()),
                    chip, selectedIcon)
            } else if (existing == null) {
                val unit = recoveryUnit
                if (unit != null) check(instrument.recoveryDevice()?.deviceId == unit.attachment) { "Device disconnected." }
                val created = shelf!!.profile(name.text.toString(), chip, LibraryArt.deviceNames[selectedIcon])
                if (unit != null) shelf!!.bind(created, unit.info)
                shelf!!.selectProfile(created)
                updateCachedProfile(null, DeviceRow(created, created.dir.name ?: "profile", selectedIcon, unit?.info?.uid))
                profile = created
                records()
            } else {
                val store = shelf!!
                val oldKey = existing.dir.uri.toString()
                val oldListKey = recordListKey(store, existing)
                val edited = store.editProfile(existing, name.text.toString(), chip, LibraryArt.deviceNames[selectedIcon])
                updateCachedProfile(Uri.parse(oldKey), DeviceRow(edited, edited.dir.name ?: "profile", selectedIcon,
                    store.boundUid(edited)))
                if (recordSession?.key == oldListKey) recordSession = null
                if (edited.dir.uri.toString() != oldKey) recordListCache.forget(oldListKey)
                art.moveDevice(oldKey, edited.dir.uri.toString())
                deviceList()
            }
        }
    }

    private fun recordListKey(store: Shelf, p: Profile): String {
        val library = store.root.uri.toString()
        return "${library.length}:$library${p.dir.uri}"
    }

    private fun records(revealId: String? = null, changed: Boolean = false) {
        val p = profile ?: return deviceList()
        base("records", p.dir.name ?: "records", ::deviceList)
        val indicator = refreshIndicator()
        val store = shelf!!
        val inspected = recoveryUnit
        if (inspected != null) body.addView(text("recovery mode", 14, grey))
        action("+ new record") { catalog(null) }
        val scroll = body.parent as ScrollView
        val cards = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(cards)
        val cacheKey = recordListKey(store, p)
        val session = recordSession?.takeIf { it.key == cacheKey && !changed }
        recordSession = session
        val cached = session?.rows ?: recordListCache.read(cacheKey)
        val connected = identity
        var displayed: List<RecordListRow>? = null
        var ready = session?.entries
        var requested: Pair<String, Boolean>? = null
        var opening = false
        var refreshed = false

        fun showRecord(record: Record, active: Boolean, options: Boolean) {
            if (options) menu(record, active)
            else confirmRecordAction(record, active) {
                if (active) start(Target(record = record), backupOnly = true)
                else launchTransfer(TransferAction.SWITCH, Target(record = record), loadLatest = true)
            }
        }

        fun openRow(id: String, options: Boolean) {
            if (opening) return
            val entries = ready
            if (entries == null) {
                val cachedRow = displayed.orEmpty().firstOrNull { it.id == id }
                if (cachedRow == null || inspected != null) {
                    requested = id to options
                    return
                }
                opening = true
                readPage({
                    val record = store.findCachedRecord(p, id, cachedRow.name)
                    record to (record != null && store.activeMidiRecord(p, connected) == id)
                }, statusText = null, executor = recordSelectionReader, failed = {
                    opening = false
                    notice(it.message ?: "Could not open this record.")
                }) { (record, active) ->
                    opening = false
                    val latest = ready
                    if (latest != null) {
                        openRow(id, options)
                    } else if (record != null) {
                        showRecord(record, active, options)
                    } else {
                        requested = id to options
                    }
                }
                return
            }
            val record = entries[id] ?: return notice("That record is no longer available.")
            val active = displayed.orEmpty().any { it.id == id && it.onDevice }
            showRecord(record, active, options)
        }

        fun render(rows: List<RecordListRow>, reveal: String? = null) {
            if (displayed == rows && reveal == null) return
            displayed = rows
            val previousScroll = scroll.scrollY
            cards.removeAllViews()
            var revealRow: View? = null
            for (item in rows) {
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                val label = item.name + if (item.onDevice) "  ·  on device" else ""
                val sleeve = LibraryArt.sleeveNames.indexOf(item.sleeve).coerceAtLeast(0)
                row.addView(
                    button(label) { openRow(item.id, false) }
                        .withArt(LibraryArt.sleeves[sleeve], 55, 44).apply {
                            if (nightMode && item.onDevice) text = SpannableString(label).apply {
                                setSpan(ForegroundColorSpan(colors.accent), item.name.length, length,
                                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                row.addView(button("⋯") { openRow(item.id, true) }
                    .apply { contentDescription = "Options for ${item.name}" })
                val detail = item.firmware?.let { title -> item.time?.let { "$title   ·   ${date(it)}" } ?: title }
                libraryCard(row, detail, cards)
                if (item.id == reveal) revealRow = row
            }
            val revealed = revealRow
            if (revealed != null) {
                revealed.post { revealed.requestRectangleOnScreen(Rect(0, 0, revealed.width, revealed.height)) }
            } else if (previousScroll > 0) {
                cards.post { scroll.scrollTo(0, previousScroll) }
            }
        }

        if (cached != null) {
            render(cached)
            if (session == null && inspected == null && connected != null) {
                readPage({ store.activeMidiRecord(p, connected) }, statusText = null,
                    executor = recordSelectionReader, failed = {}) { active ->
                    if (!refreshed && active != null && cached.any { it.id == active }) {
                        render(cached.map { it.copy(onDevice = it.id == active) }.sortedByDescending { it.onDevice })
                    }
                }
            }
        }
        var refreshing = false
        var firstLoad = true
        refreshRecordRows = refresh@{
            if (refreshing) return@refresh
            refreshing = true
            indicator.visibility = View.VISIBLE
            val reveal = revealId.takeIf { firstLoad }
            firstLoad = false
            readPage({
                val scan = RecordLibraryScan(store, recordMetadataCache)
                val (activeId, entries) = store.recordListing(p, connected, inspected?.imageHash, scan)
                val sleeves = art.sleeves(store, entries.map { it.first }, scan)
                val active = entries.firstOrNull { it.first.id == activeId }?.first
                val currentDetail = active?.let { store.activeRecordDetail(p, it, inspected?.imageHash, scan) }
                val rows = entries.map { (record, latest) ->
                    val onDevice = record.id == activeId
                    val detail = currentDetail?.takeIf { onDevice } ?: latest?.let { it.label to it.time }
                    RecordListRow(record.id, scan.name(record), LibraryArt.sleeveNames[sleeves.getValue(record.id)],
                        detail?.first, detail?.second, onDevice)
                }
                entries.associate { it.first.id to it.first } to rows
            }, statusText = null, failed = {
                refreshing = false
                indicator.visibility = View.GONE
                if (ready == null) ready = emptyMap()
                requested = null
                notice(it.message ?: "Library unavailable.")
            }) { (entries, rows) ->
                refreshed = true
                refreshing = false
                indicator.visibility = View.GONE
                refreshRecordSessionOnEntry = false
                ready = entries
                recordListCache.save(cacheKey, rows)
                recordSession = RecordSession(cacheKey, entries, rows)
                render(rows, reveal)
                val tap = requested
                requested = null
                tap?.let { (id, options) -> openRow(id, options) }
            }
        }
        if (session == null || refreshRecordSessionOnEntry) refreshRecordRows?.invoke()
    }

    private fun confirmRecordAction(record: Record, backupOnly: Boolean, proceed: () -> Unit) {
        val token = epoch
        val action = if (backupOnly) "Backup" else "Load"
        AlertDialog.Builder(uiContext)
            .setTitle("$action ${record.dir.name}?")
            .setNegativeButton("cancel", null)
            .setPositiveButton("proceed") { _, _ ->
                guarded {
                    check(epoch == token) { "The connection changed. Choose a record again." }
                    proceed()
                }
            }
            .show()
    }

    private fun <T> readPage(
        load: () -> T,
        statusText: String? = "Reading library…",
        executor: java.util.concurrent.Executor = reader,
        discard: (T) -> Unit = {},
        failed: (Throwable) -> Unit = { notice(it.message ?: "Library unavailable.") },
        show: (T) -> Unit,
    ) {
        val token = epoch
        val progress = statusText?.let { text(it, 15, grey).also(body::addView) }
        executor.execute {
            val result = runCatching(load)
            runOnUiThread {
                if (!isDestroyed && epoch == token) {
                    if (progress != null) body.removeView(progress)
                    result
                        .onSuccess { guarded { show(it) } }
                        .onFailure(failed)
                } else result.onSuccess(discard)
            }
        }
    }

    private fun date(t: Long) =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(t))

    private fun menu(r: Record, current: Boolean) {
        val opts = mutableListOf("rename", "duplicate", "copy to device", "backup history")
        if (current) opts += "update firmware"
        opts += "record art"
        opts += "delete record"
        AlertDialog.Builder(uiContext)
            .setTitle(r.dir.name)
            .setItems(opts.toTypedArray()) { dialog, i ->
                guarded {
                    when (opts[i]) {
                        "rename" ->
                            nameDialog("rename record", r.dir.name.orEmpty(), "rename") { n ->
                                require(profile!!.dir.findFile(n) == null || n == r.dir.name) {
                                    "A record with this name exists."
                                }
                                if (n != r.dir.name) check(r.dir.renameTo(n)) { "Rename failed." }
                                records(changed = true)
                            }
                        "duplicate" -> {
                            val store = requireNotNull(shelf)
                            val selected = requireNotNull(profile)
                            dialog.dismiss()
                            nameDialog(
                                "duplicate record", store.duplicateName(selected, r), "duplicate",
                                onDismissWithoutSubmit = { menu(r, current) },
                            ) { name ->
                                readPage({ store.duplicate(selected, r, name) }, "Duplicating record…") { copy ->
                                    records(revealId = copy.id, changed = true)
                                }
                            }
                        }
                        "copy to device" -> copyRecordToDevice(r)
                        "record art" -> pickArt("record art", LibraryArt.sleeveNames, LibraryArt.sleeves,
                            art.sleeves(shelf!!, listOf(r)).getValue(r.id)) {
                            guarded {
                                shelf!!.saveRecordArt(r, LibraryArt.sleeveNames[it])
                                r.dir.findFile("record.json")?.let { file -> recordMetadataCache.invalidate(file.uri) }
                                records(changed = true)
                            }
                        }
                        "backup history" -> history(r)
                        "update firmware" -> catalog(r)
                        else ->
                            AlertDialog.Builder(uiContext)
                                .setTitle("Delete “${r.dir.name}”?")
                                .setMessage(
                                    "This deletes the record and all its backups from your phone. It leaves the firmware on your FM-1 and your offline firmware installers untouched."
                                )
                                .setNegativeButton("cancel", null)
                                .setPositiveButton("delete") { _, _ ->
                                    guarded {
                                        check(r.dir.delete()) { "The folder could not be deleted." }
                                        records(changed = true)
                                    }
                                }
                                .show()
                    }
                }
            }
            .show()
    }

    private fun copyRecordToDevice(record: Record) {
        val store = requireNotNull(shelf)
        val source = requireNotNull(profile)
        val chooser = AlertDialog.Builder(uiContext).setTitle("Copy ${record.dir.name} to device")
        val rows = LinearLayout(chooser.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        val dialog = chooser
            .setView(ScrollView(chooser.context).apply { addView(rows) })
            .setNegativeButton("cancel", null)
            .create()
        // A record only goes to a profile of the same board (FM-1 to FM-1, SMK-37 to SMK-37).
        val devices = store.profiles().filter { it.dir.uri != source.dir.uri && it.board == source.board }
        if (devices.isEmpty()) rows.addView(text("Create another device profile first.", 16))
        for (destination in devices) {
            rows.addView(button(destination.dir.name ?: "device") {
                dialog.dismiss()
                readPage({
                    store.requireRecord(record)
                    store.copyToDevice(destination, record)
                }, "Copying record…") { copy ->
                    notice("Copied ${copy.dir.name} to ${destination.dir.name}.")
                }
            }.withArt(LibraryArt.devices[art.device(store, destination)], 58, 39))
        }
        dialog.show()
    }

    private fun history(r: Record) {
        base("history", r.dir.name.orEmpty(), { records() })
        val store = shelf!!
        readPage({ store.history(r).map(store.PackageLabels()::recognize) }) { saves ->
            if (saves.isEmpty()) body.addView(text("No complete backups yet.", 16, grey))
            saves.forEach { save ->
                action("${save.label}\n${date(save.time)}") {
                    confirmRecordAction(r, backupOnly = false) { start(Target(r, save)) }
                }
            }
        }
    }

    private fun nameDialog(
        title: String,
        initial: String,
        positive: String,
        onDismissWithoutSubmit: (() -> Unit)? = null,
        done: (String) -> Unit,
    ) {
        val token = epoch
        var submitted = false
        val dialog = AlertDialog.Builder(uiContext)
        val input =
            EditText(dialog.context).apply {
                setSingleLine()
                setText(initial)
                selectAll()
            }
        dialog.setTitle(title)
            .setView(input)
            .setNegativeButton("cancel", null)
            .setPositiveButton(positive) { _, _ ->
                submitted = true
                guarded {
                    check(epoch == token) { "Connection changed. Choose the device again." }
                    done(validName(input.text.toString()))
                }
            }
            .setOnDismissListener {
                if (!submitted && epoch == token && !isFinishing && !isDestroyed) {
                    onDismissWithoutSubmit?.invoke()
                }
            }
            .show()
    }

    private class CatalogViewState(val libraryOnly: Boolean = false) {
        var query = ""
        var filters = FirmwareFilters()
        var list: List<Release>? = null
        var libraryList: List<Release>? = null
        var status = ""
        var scrollAnchor: FirmwareScrollAnchor? = null
    }

    private data class FirmwareScrollAnchor(val key: String, val index: Int, val offset: Int)

    private fun isFavorite(release: Release) = firmwareFavorites.getBoolean(release.projectKey, false)

    private fun refreshCatalog(uri: Uri, force: Boolean = false) {
        val root = if (DocumentsContract.isTreeUri(uri))
            DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)) else uri
        if (root == catalogRoot && (!force || catalogLoading)) return
        if (root != catalogRoot) {
            catalogRoot = root
            catalogRows = null
            catalogStatus = ""
        }
        catalogHistory.clear()
        catalogLoading = true
        val request = ++catalogRequest
        onCatalogUpdated?.invoke()
        catalogReader.execute {
            val result = runCatching {
                val store = Shelf(applicationContext, root)
                val catalog = Catalog(store)
                val snapshot = CatalogSnapshot(store)
                val before = snapshot.read()
                val saved = before ?: (catalog.cachedHub().orEmpty() + listOfNotNull(catalog.cachedShrub()))
                if (saved.isNotEmpty()) runOnUiThread {
                    if (!isDestroyed && catalogRequest == request && catalogRows == null) {
                        catalogRows = saved
                        onCatalogUpdated?.invoke()
                    }
                }
                val fresh = catalog.list(null, refresh = force)
                val oldByHash = before.orEmpty().associateBy { it.hash }
                val freshByHash = fresh.associateBy { it.hash }
                val updated = snapshot.update { current ->
                    val concurrent = current.filter { it.local != null && oldByHash[it.hash] != it }
                    val replacements = concurrent.associateBy { it.hash }
                    fresh.map { row ->
                        replacements[row.hash]?.let { row.copy(local = it.local, offlineReady = it.offlineReady) } ?: row
                    } + concurrent.filter { it.hash !in freshByHash }
                }
                updated to catalog.status.trim()
            }
            runOnUiThread {
                if (isDestroyed || catalogRequest != request) return@runOnUiThread
                catalogLoading = false
                result.onSuccess { (rows, status) ->
                    catalogRows = rows
                    catalogStatus = status
                }.onFailure { catalogStatus = it.message ?: "Catalog unavailable." }
                onCatalogUpdated?.invoke()
            }
        }
    }

    private fun visibleReleases(all: List<Release>, update: Record?, libraryOnly: Boolean, store: Shelf, p: Profile?): List<Release> {
        val family = update?.let {
            val id = p?.let(store::boundUid)
            getSharedPreferences("sessions", 0).getString("$id.family", "").orEmpty()
        }
        return all.filter {
            (p == null || libraryOnly || it.chip != "old" || p.chip == "old") &&
                (family == null || firmwareNameKey(it.name) == firmwareNameKey(family))
        }
    }

    private fun catalog(update: Record?, state: CatalogViewState = CatalogViewState()) {
        val store = shelf ?: return waiting()
        val p = profile
        if (!state.libraryOnly && p == null) return deviceList()
        browse(update, state, store, p)
    }

    private fun firmwareFilterDialog(filters: FirmwareFilters, apply: (FirmwareFilters) -> Unit) {
        val builder = AlertDialog.Builder(uiContext)
        val options = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(8))
        }
        fun check(label: String, selected: Boolean) = CheckBox(builder.context).apply {
            text = label
            isChecked = selected
            minHeight = dp(44)
            options.addView(this)
        }
        val offline = check("offline", filters.offline)
        val favorites = check("favorites", filters.favorites)
        val categories = listOf(null to "all categories") + firmwareCategories.toList()
        val group = RadioGroup(builder.context).apply {
            orientation = RadioGroup.VERTICAL
            for ((category, label) in categories) addView(RadioButton(context).apply {
                id = View.generateViewId()
                text = label
                tag = category
                minHeight = dp(44)
            })
            val selected = categories.indexOfFirst { it.first == filters.category }.coerceAtLeast(0)
            check(getChildAt(selected).id)
        }
        options.addView(group)
        builder.setTitle("filter firmware")
            .setView(ScrollView(builder.context).apply { addView(options) })
            .setNegativeButton("cancel", null)
            .setPositiveButton("apply") { _, _ ->
                val category = group.findViewById<RadioButton>(group.checkedRadioButtonId)?.tag as? String
                apply(FirmwareFilters(offline.isChecked, favorites.isChecked, category))
            }.show()
    }

    private fun browse(update: Record?, state: CatalogViewState, store: Shelf, p: Profile?) {
        val libraryOnly = state.libraryOnly
        val title = if (libraryOnly) "firmware library" else if (update == null) "new record" else "update firmware"
        base("catalog", title) { if (libraryOnly) waiting() else records() }
        val indicator = refreshIndicator()
        if (!libraryOnly && update == null) action("from file", ::pickFile)
        val toolbar = LinearLayout(this)
        val search = EditText(uiContext).apply {
            hint = "search firmware"
            setSingleLine()
            setText(state.query)
        }
        body.addView(toolbar)
        body.addView(search)
        val status = text("", 14, grey)
        body.addView(status)
        val host = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(host)
        val scroll = body.parent as ScrollView
        var displayed: Map<String, List<Release>>? = null

        fun render() {
            val all = state.list
            indicator.visibility = if (catalogLoading && catalogRoot == store.root.uri) View.VISIBLE else View.GONE
            status.text = state.status
            status.visibility = if (status.text.isBlank()) View.GONE else View.VISIBLE
            val groups = all.orEmpty().groupBy { it.groupKey }.values
                .map { it.sortedWith(newestFirmwareFirst) }
                .filter { versions ->
                    versions.any { it.name.contains(state.query, true) } &&
                        state.filters.accepts(versions, versions.any(::isFavorite))
                }
                .sortedBy { it.first().name.lowercase(java.util.Locale.ROOT) }
                .associateBy { it.first().groupKey }
            if (displayed == groups) return
            displayed = groups
            val previousScroll = scroll.scrollY
            host.removeAllViews()
            if (groups.isEmpty() && all != null) {
                state.scrollAnchor = null
                host.addView(text("No matching firmware.", 15, grey))
            }
            for ((index, entry) in groups.entries.withIndex()) {
                val (key, values) = entry
                val name = values.first().name
                val row = LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    keyBackground(paper)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    minimumHeight = dp(48)
                    isFocusable = true
                }
                row.setOnClickListener {
                    state.scrollAnchor = FirmwareScrollAnchor(key, index, scroll.scrollY - host.top - row.top)
                    guarded { versions(name, values, update, state) }
                }
                val label = if (values.any { it.offlineReady }) "$name · offline" else name
                row.contentDescription = label + if (isFavorite(values.first())) ", favorite" else ""
                row.addView(text(label, 16, ink), LinearLayout.LayoutParams(0, -2, 1f))
                if (isFavorite(values.first())) row.addView(ImageView(this).apply {
                    setImageResource(R.drawable.favorite_star_filled)
                    setColorFilter(ink)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(10) })
                host.addView(row)
            }
            val anchor = state.scrollAnchor
            if (anchor != null && groups.isNotEmpty()) {
                val index = groups.keys.indexOf(anchor.key).takeIf { it >= 0 }
                    ?: anchor.index.coerceAtMost(groups.size - 1)
                val row = host.getChildAt(index)
                val tree = host.viewTreeObserver
                tree.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (tree.isAlive) tree.removeOnPreDrawListener(this)
                        else host.viewTreeObserver.removeOnPreDrawListener(this)
                        if (displayed === groups && row.isAttachedToWindow && state.scrollAnchor === anchor) {
                            scroll.scrollTo(0, host.top + row.top + anchor.offset)
                            state.scrollAnchor = null
                        }
                        return true
                    }
                })
            } else if (previousScroll > 0) host.post { scroll.scrollTo(0, previousScroll) }
        }

        onCatalogUpdated = {
            if (catalogRoot == store.root.uri) {
                state.libraryList = catalogRows
                state.list = catalogRows?.let { visibleReleases(it, update, libraryOnly, store, p) }
                state.status = catalogStatus
            }
            render()
        }

        val filter = button("filter") {}
        fun labelFilter() {
            filter.text = if (state.filters.count == 0) "filter" else "filter · ${state.filters.count}"
        }
        filter.setOnClickListener {
            firmwareFilterDialog(state.filters) {
                state.filters = it
                labelFilter()
                render()
            }
        }
        toolbar.addView(button("refresh list") { refreshCatalog(store.root.uri, force = true) }, LinearLayout.LayoutParams(0, -2, 1f))
        toolbar.addView(filter, LinearLayout.LayoutParams(0, -2, 1f))
        labelFilter()
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, f: Int) {}
            override fun afterTextChanged(s: Editable?) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                state.query = s.toString()
                render()
            }
        })
        onCatalogUpdated?.invoke()
    }

    private fun pickFile() {
        base("fileImport", "from file") { catalog(null) }
        action("choose file", ::pickFile)
        pickerEpoch = epoch
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }, 52)
    }

    private fun inspectFile(uri: Uri) {
        val store = requireNotNull(shelf)
        val chip = requireNotNull(profile).chip
        val file = requireNotNull(androidx.documentfile.provider.DocumentFile.fromSingleUri(this, uri))
        base("fileImport", "from file") { catalog(null) }
        action("choose another file", ::pickFile)
        readPage({
            val name = file.name.orEmpty()
            when (name.substringAfterLast('.').lowercase()) {
                "fwsc" -> Target(release = Catalog(store).pickedPackage(file, chip))
                "bin" -> Target(newName = name.substringBeforeLast('.'),
                    imported = ImportedImage.inspect(store, store.bytes(file, FlashLayout.SIZE)))
                else -> error("Choose an FM-1 .fwsc package or a full .bin backup.")
            }
        }, "Checking selected file…") { target ->
            if (target.release != null) chooseRelease(target.release, null)
            else {
                val image = requireNotNull(target.imported)
                newRecordName(target.newName, image.title) { name -> start(target.copy(newName = name)) }
            }
        }
    }

    private fun newRecordName(name: String, detail: String, done: (String) -> Unit) {
        val suggested = suggestRecordName(name) { profile!!.dir.findFile(it) != null }
        nameDialog("new record · $detail", suggested, "create and load", done = done)
    }

    private fun chooseRelease(v: Release, update: Record?) {
        check(v.chip != "old" || profile?.chip == "old") { "This firmware requires an old-chip FM-1." }
        when {
            !v.canInstall -> notice("Get this build from its maker and place its .fwsc in the firmware folder.")
            update != null -> start(Target(record = update, release = v, update = true))
            else -> newRecordName(v.name, v.version) { name ->
                start(Target(release = v, newName = name))
            }
        }
    }

    private fun downloadOffline(release: Release, state: CatalogViewState, control: Button, saved: (Release) -> Unit) {
        val store = requireNotNull(shelf)
        val token = epoch
        val label = control.text
        control.isEnabled = false
        control.text = "downloading…"
        catalogReader.execute {
            val result = runCatching { Catalog(store).saveOffline(release) }
            runOnUiThread {
                if (isDestroyed || shelf?.root?.uri != store.root.uri) return@runOnUiThread
                result.onSuccess { rows ->
                    val downloaded = rows.single { it.hash == release.hash }
                    if (catalogRoot == store.root.uri) {
                        catalogRows = rows
                        catalogHistory.replaceAll { _, (versions, next) ->
                            versions.map { if (it.hash == downloaded.hash) downloaded else it } to next
                        }
                    }
                    state.libraryList = rows
                    state.list = rows
                    if (epoch == token) saved(downloaded) else onCatalogUpdated?.invoke()
                }.onFailure {
                    if (epoch == token) {
                        control.text = label
                        control.isEnabled = true
                        notice(it.message ?: "Could not download the firmware.")
                    }
                }
            }
        }
    }

    private fun versions(name: String, values: List<Release>, update: Record?, state: CatalogViewState) {
        base("versions", name) { catalog(update, state) }
        val releases = values.displayVersions()
        val selected = releases.first()
        val star = ImageButton(this).apply {
            val padding = dp(8)
            setPadding(padding, padding, padding, padding)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x30ffefd1),
                null,
                keyFace(Color.WHITE, 24),
            )
        }
        fun labelStar() {
            val saved = isFavorite(selected)
            star.setImageResource(if (saved) R.drawable.favorite_star_filled else R.drawable.favorite_star)
            star.setColorFilter(white)
            star.contentDescription = if (saved) "Remove $name from favorites" else "Add $name to favorites"
        }
        labelStar()
        star.setOnClickListener {
            firmwareFavorites.edit().putBoolean(selected.projectKey, !isFavorite(selected)).apply()
            labelStar()
        }
        addHeadingAction(star)
        body.addView(text(selected.offlineVersionLabel(), 16, grey))
        val categories = values.flatMap { it.categories }.distinct().mapNotNull(firmwareCategories::get)
        if (categories.isNotEmpty()) body.addView(text(categories.joinToString(" · "), 14, grey).apply {
            setPadding(0, 0, 0, dp(7))
        })
        val details = selected.takeIf { it.description.isNotBlank() }
            ?: values.firstOrNull { it.description.isNotBlank() }
        if (details != null) {
            body.addView(text(details.description, 16).apply { setLineSpacing(dp(2).toFloat(), 1f) })
            val repository = details.repo.takeIf { it.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) }
            val author = details.author.ifBlank { repository?.substringBefore('/').orEmpty() }
            if (author.isNotBlank()) body.addView(text("by $author", 14, grey).apply {
                setPadding(0, 0, 0, dp(10))
                if (repository != null) {
                    paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
                    isFocusable = true
                    setOnClickListener { guarded { link("https://github.com/$repository") } }
                }
            })
        }
        if (!state.libraryOnly) action(if (update == null) "create record" else "update") {
            chooseRelease(selected, update)
        } else if (selected.canInstall && !selected.offlineReady) {
            body.addView(button("download") {}.apply {
                setOnClickListener {
                    downloadOffline(selected, state, this) { saved ->
                        versions(name, values.map { if (it.hash == saved.hash) saved else it }, update, state)
                    }
                }
            })
        }
        values.firstOrNull { it.website.isNotBlank() }?.website?.let { website ->
            action("visit website") { link(website) }
        }
        val source = values.firstOrNull { it.url.startsWith("https://api.github.com/repos/") }
        val previous = button("") { previousVersions(name, values, update, state) }
        fun showPrevious() {
            val older = (releases + source?.let { catalogHistory[it.hash]?.first }.orEmpty())
                .filter { it.canInstall && it.isEarlierThan(selected) &&
                    (state.libraryOnly || it.chip != "old" || profile?.chip == "old") }
            previous.visibility = if (older.isEmpty()) View.GONE else View.VISIBLE
            previous.text = if (older.any { it.offlineReady }) "previous versions · offline" else "previous versions"
        }
        showPrevious()
        body.addView(previous)
        val store = shelf
        if (source != null && store != null && previous.visibility == View.GONE && source.hash !in catalogHistory) {
            val token = epoch
            val local = (state.libraryList.orEmpty() + values).distinctBy { it.hash }
            val oldChip = profile?.chip == "old"
            catalogReader.execute {
                val result = runCatching {
                    val cat = Catalog(store)
                    var page = 1
                    val found = mutableListOf<Release>()
                    var more: Boolean
                    do {
                        val (rows, next) = cat.earlier(source, page++)
                        found += cat.associateHistorical(rows, local)
                        more = next
                    } while (more && found.none {
                        it.canInstall && it.isEarlierThan(selected) && (state.libraryOnly || it.chip != "old" || oldChip)
                    })
                    found.toList() to page.takeIf { more }
                }
                runOnUiThread {
                    if (!isDestroyed && catalogRoot == store.root.uri) result.onSuccess {
                        catalogHistory[source.hash] = it
                        if (epoch == token) showPrevious()
                    }
                }
            }
        }
        if (offlineInstallers(values, state).isNotEmpty()) {
            action("delete offline") { chooseOfflineInstaller(name, values, update, state) }
        }
    }

    private fun previousVersions(name: String, values: List<Release>, update: Record?, state: CatalogViewState) {
        val latest = values.displayVersions().first()
        val available = values.associateBy { it.hash }.toMutableMap()
        base("previousVersions", "$name · previous versions") {
            // Keep the newest release offered by the project and carry over the local
            // installer labels learned from the historical listing.
            val resolved = values.map { available[it.hash] ?: it }
            val extraLocal = available.values.filter { v -> v.local != null && resolved.none { it.hash == v.hash } }
            versions(name, resolved + extraLocal, update, state)
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(list)
        fun renderVersions() {
            list.removeAllViews()
            val earlier = available.values.toList().displayVersions().filter {
                it.canInstall && it.isEarlierThan(latest)
            }
            for (v in earlier) {
                val label = v.offlineVersionLabel()
                when {
                    !state.libraryOnly -> list.addView(button(label) { chooseRelease(v, update) })
                    v.offlineReady -> list.addView(text(label, 16, grey))
                    else -> list.addView(button("download $label") {}.apply {
                        setOnClickListener {
                            downloadOffline(v, state, this) { saved ->
                                available[saved.hash] = saved
                                renderVersions()
                            }
                        }
                    })
                }
            }
        }
        renderVersions()
        val source = values.firstOrNull { it.url.startsWith("https://api.github.com/repos/") }
        if (source == null) {
            if (list.childCount == 0) body.addView(text("No previous versions available.", 16, grey))
            return
        }
        val token = epoch
        val cat = Catalog(requireNotNull(shelf))
        val local = (state.libraryList.orEmpty() + values).distinctBy { it.hash }
        fun addHistory(found: List<Release>) {
            val compatible = found.filter { state.libraryOnly || it.chip != "old" || profile?.chip == "old" }
            val saved = state.libraryList.orEmpty().filter { it.local != null }.associateBy { it.hash }
            for (release in compatible) available[release.hash] = saved[release.hash] ?: release
            val identified = compatible.filter { it.local != null }.associateBy { it.hash }
            state.list = state.list?.map { identified[it.hash] ?: it }
            state.libraryList = state.libraryList?.map { identified[it.hash] ?: it }
            catalogRows = catalogRows?.map { identified[it.hash] ?: it }
            renderVersions()
        }
        fun showMore(number: Int, load: (Int) -> Unit) {
            lateinit var next: Button
            next = button("more versions") {
                body.removeView(next)
                load(number)
            }
            body.addView(next)
        }
        fun load(number: Int) {
            val loading = text("Checking previous versions…", 14, grey)
            body.addView(loading)
            catalogReader.execute {
                val result = runCatching {
                    val (found, more) = cat.earlier(source, number)
                    cat.associateHistorical(found, local) to more
                }
                runOnUiThread {
                    if (isDestroyed || epoch != token) return@runOnUiThread
                    body.removeView(loading)
                    result.onSuccess { (found, more) ->
                        val prior = catalogHistory[source.hash]?.first.orEmpty()
                        catalogHistory[source.hash] = (prior + found).distinctBy { it.hash } to (number + 1).takeIf { more }
                        addHistory(found)
                        if (!more && list.childCount == 0)
                            body.addView(text("No previous versions available.", 16, grey))
                        if (more) showMore(number + 1, ::load)
                    }.onFailure {
                        body.addView(text("Couldn’t load online versions.", 16, grey))
                        val retry = button("retry") { previousVersions(name, values, update, state) }
                        body.addView(retry)
                    }
                }
            }
        }
        val saved = catalogHistory[source.hash]
        if (saved == null) load(1) else {
            addHistory(saved.first)
            saved.second?.let { showMore(it, ::load) }
        }
    }

    private fun offlineInstallers(values: List<Release>, state: CatalogViewState): List<Release> {
        val key = values.first().groupKey
        return (state.libraryList.orEmpty().filter { it.groupKey == key } + values)
            .filter { it.local != null }
            .distinctBy { it.hash }
    }

    private fun chooseOfflineInstaller(name: String, values: List<Release>, update: Record?, state: CatalogViewState) {
        val key = values.first().groupKey
        val local = offlineInstallers(values, state)
        val versions = local.displayVersions()
        val token = epoch
        fun title(release: Release) = "$name ${release.version.ifBlank { "version unknown" }}"
        AlertDialog.Builder(uiContext)
            .setTitle("Which offline installer do you want to delete?")
            .setItems(versions.map(::title).toTypedArray()) { _, index ->
                if (epoch != token) return@setItems
                val chosen = versions[index]
                val copies = local.filter {
                    it.hash == chosen.hash || (chosen.versionKey.isNotEmpty() && it.versionKey == chosen.versionKey)
                }
                AlertDialog.Builder(uiContext)
                    .setTitle("Delete the offline installer for ${title(chosen)}?")
                    .setMessage("This removes the installer and all its associated files. Your records and backups will stay intact.")
                    .setNegativeButton("cancel", null)
                    .setPositiveButton("proceed") { _, _ ->
                        if (epoch == token) removeOfflineInstaller(copies, key, update, state)
                    }.show()
            }.setNegativeButton("cancel", null).show()
    }

    private fun removeOfflineInstaller(copies: List<Release>, key: String, update: Record?, state: CatalogViewState) {
        val store = requireNotNull(shelf)
        val p = profile
        val known = state.libraryList.orEmpty()
        base("busy", "deleting offline installer")
        readPage({
            val cat = Catalog(store)
            val snapshot = CatalogSnapshot(store)
            val outcome = runCatching { cat.deleteOffline(copies) }
            val removed = copies.map { it.hash }.toSet()
            val published = (cat.cachedHub().orEmpty() + listOfNotNull(cat.cachedShrub()) + snapshot.read().orEmpty() + known)
                .filter { it.url.isNotBlank() || it.hubUrl.isNotBlank() }
                .distinctBy { it.hash }.map { it.copy(local = null, offlineReady = false) }
            val recovered = if (outcome.isFailure) cat.withLocalInstallers(published) else null
            val fresh = snapshot.update { current ->
                recovered ?:
                    (current.ifEmpty { known }).filterNot { it.hash in removed } + published.filter { it.hash in removed }
            }
            Triple(fresh, visibleReleases(fresh, update, state.libraryOnly, store, p), outcome.exceptionOrNull())
        }, statusText = null, failed = {
            state.list = null
            state.libraryList = null
            catalog(update, state)
            notice(it.message ?: "Could not refresh the firmware library.")
        }) { (fresh, rows, failure) ->
            if (catalogRoot == store.root.uri) catalogRows = fresh
            state.libraryList = fresh
            state.list = rows
            val remaining = rows.filter { it.groupKey == key }.sortedWith(newestFirmwareFirst)
            if (remaining.isEmpty()) catalog(update, state) else versions(remaining.first().name, remaining, update, state)
            failure?.let { notice(it.message ?: "Could not delete the offline installer.") }
        }
    }

    private fun start(target: Target, backupOnly: Boolean = false) =
        launchTransfer(if (backupOnly) TransferAction.BACKUP else TransferAction.SWITCH, target)

    private fun launchTransfer(action: TransferAction, target: Target? = null, loadLatest: Boolean = false) {
        val p = requireNotNull(profile)
        val unit = port
        val id = identity
        val recovery = recoveryUnit
        val store = requireNotNull(shelf)
        val attached = if (recovery != null) instrument.recoveryDevice()?.deviceId == recovery.attachment
            else unit != null && id != null && instrument.single()?.endpoint == unit.endpoint
        if (!attached) {
            val failure = IllegalStateException("FM-1 disconnected. Reconnect and choose a profile.")
            ErrorLog.record(this, "USB", "starting ${action.title}", failure)
            throw failure
        }
        val engine = instrument
        val detail = buildString {
            append("chip ${p.chip} · ${id ?: "download mode"}")
            target?.release?.let { append(" · ${it.title} · ${it.product} · sha256 ${it.hash.take(16)}") }
            if (target?.update == true) append(" · update")
        }
        Transfer.launch(applicationContext, action, detail) { report ->
            recovery.use {
                target?.record?.let(store::requireRecord)
                when (action) {
                    TransferAction.SWITCH -> {
                        val selected = requireNotNull(target)
                        val resolved = if (loadLatest) selected.copy(save = store.latestSave(requireNotNull(selected.record)))
                            else selected
                        switchRecord(store, p, engine, unit, id, it, resolved, report)
                    }
                    TransferAction.BACKUP ->
                        backupRecord(store, p, engine, unit, id, it, requireNotNull(target?.record), report)
                    TransferAction.BOOTLOADER ->
                        installBootloaderOnly(store, p, engine, unit, id, it, report)
                }
            }
        }
        recordSession = null
        // The foreground worker now owns cleanup, even if this Activity is destroyed.
        recoveryUnit = null
        poll()
    }

    @Deprecated("Navigation")
    override fun onBackPressed() {
        guarded {
            when (page) {
                "progress" -> moveTaskToBack(true)
                "waiting" -> if (reconnectProgress != null) moveTaskToBack(true) else super.onBackPressed()
                "history" -> records()
                "catalog", "versions", "previousVersions", "fileImport" -> pageBack?.invoke()
                "records" -> deviceList()
                "newdevice" -> pageBack?.invoke()
                "smk37" -> smk37Done()
                "smk37Catalog", "smk37Install", "smk37Restore", "smk37Records" -> pageBack?.invoke()
                "smk37Writing" -> notice("Writing to the SMK-37: keep it connected until it says done.")
                "settings" ->
                    if (port == null && recoveryUnit == null) waiting()
                    else if (profile != null) records() else deviceList()
                else -> super.onBackPressed()
            }
        }
    }
}
