package ir.inod.smsguard

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.provider.Telephony
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import ir.inod.smsguard.databinding.ActivityMainBinding
import java.util.concurrent.Executors

class MainActivity : BaseActivity() {

    private companion object {
        const val MENU_MANAGE = 2001
        const val MENU_SEARCH = 2002
        const val MENU_RULES = 2003
        const val MENU_BLOCKED = 2004
        const val MENU_REFRESH = 2005
        const val MENU_TRASH = 2006
    const val MENU_DELETED_MESSAGES = 2007
    const val MENU_TOOLS = 2008
        const val MENU_MARK_READ = 2101
        const val MENU_BULK_SPAM = 2102
        const val MENU_BULK_TRASH = 2103
        const val MENU_BULK_RESTORE = 2104
        const val MENU_ARCHIVED = 2007
        const val MENU_SETTINGS = 2009
        const val MENU_MORE = 2010
        const val MENU_READ_ALL = 2011
        const val MENU_SELECTION_MORE = 2110
        const val MENU_SELECTION_CLOSE = 2111
        const val UNREAD_FILTER = "__unread__"

        /** Tab order, matching the chips built in [setUpFilterChips]. */
        const val TAB_ALL = 0
        const val TAB_SUSPICIOUS = 1
        const val TAB_SPAM = 2
        const val TAB_BANKING = 3
        const val TAB_SERVICE = 4
        const val TAB_TRASH = 5
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ThreadAdapter

    private val repo by lazy { SmsRepository(this) }
    private val theme by lazy { ThemePrefs(this) }
    private val blockedStore by lazy { BlockedStore(this) }
    private val senderStore by lazy { SenderStore(this) }
    private val messageCats by lazy { MessageCategoryStore(this) }

    /** Volatile: written on the main thread, read from the worker to size the skeleton. */
    @Volatile
    private var allThreads: List<ThreadSummary> = emptyList()
    private var selectedTab = TAB_ALL
    private var selectedCategoryId: String? = null
    private var query: String = ""
    private var rendered: List<ThreadSummary> = emptyList()
    private var drawnLayout: RowLayout? = null
    private var loadedFromCache = false
    private var syncRunning = false
    private var syncPending = false
    /** اولین نتیجهٔ اسکن صندوق رسیده است؛ تا آن موقع «پیامی نیست» نمایش داده نمی‌شود. */
    private var initialLoadDone = false
    /** جای اسکرول فقط یک‌بار در شروع برنامه صفر می‌شود، نه در هر تازه‌سازی. */
    private var initialScrollDone = false
    private var categorySignature = ""
    private var trashCleanupDone = false
    private val roleHelpPrefs by lazy { getSharedPreferences("sms_role_help", MODE_PRIVATE) }

    /**
     * The bottom navigation's Contacts destination.
     *
     * It is a *destination*, not a filter chip: it replaces the category strip
     * with a single question — which conversations are with people in my
     * address book — so it does not belong in the same row as "بانکی" and
     * "اسپم", which narrow a list of everything.
     */
    private var contactsOnly = false
    private var archiveMode = false

    /**
     * جای اسکرول هر نما، جداگانه.
     *
     * ردیف‌ها شناسه‌ی پایدار دارند و RecyclerView هنگام تغییر فهرست، همان
     * ردیفِ بالای صفحه را نگه می‌دارد؛ ولی وقتی از «مخاطبین» به «همه»
     * می‌رویم، آن ردیف در فهرست بزرگ جای دیگری است (مثلاً ردیف ۹۰۰) و
     * صفحه یک‌باره پایین می‌پرید. پس قبل از هر تغییر نما جای فعلی را
     * برای همان نما ذخیره می‌کنیم و جای نمای جدید را بازمی‌گردانیم.
     */
    private val viewport = HashMap<String, Pair<Int, Int>>()

    private fun viewportKey(): String = when {
        archiveMode -> "archive"
        contactsOnly -> "contacts"
        selectedCategoryId == null -> "__all__"
        else -> selectedCategoryId!!
    }

    private fun rememberViewport() {
        if (!::adapter.isInitialized) return
        val lm = binding.recyclerThreads.layoutManager as? LinearLayoutManager ?: return
        val index = lm.findFirstVisibleItemPosition()
        if (index == RecyclerView.NO_POSITION) return
        viewport[viewportKey()] = index to (lm.findViewByPosition(index)?.top ?: 0)
    }

    private fun restoreViewport() {
        if (!::adapter.isInitialized) return
        val lm = binding.recyclerThreads.layoutManager as? LinearLayoutManager ?: return
        val saved = viewport[viewportKey()] ?: (0 to 0)
        binding.recyclerThreads.post {
            if (isFinishing || isDestroyed) return@post
            val index = saved.first.coerceAtMost((adapter.itemCount - 1).coerceAtLeast(0))
            lm.scrollToPositionWithOffset(index, saved.second)
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val previewWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var skeletonPulse: android.animation.ObjectAnimator? = null

    private val refresh: () -> Unit = { refreshFromCache(); loadThreads() }

    private val roleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshBanner()
        if (isDefaultSmsApp()) {
            roleHelpPrefs.edit().remove("role_request_denied").apply()
            ensurePermissions()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            roleHelpPrefs.edit().putBoolean("role_request_denied", true).apply()
            refreshBanner()
            showRestrictedRoleHelp()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        loadThreads()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
            OfflineInboxClassifier.scheduleIfNeeded(this)
        }
        if (grants[Manifest.permission.READ_CONTACTS] == false) {
            Snackbar.make(binding.root, R.string.contacts_permission_explanation, Snackbar.LENGTH_LONG)
                .setAction(R.string.settings) {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = android.net.Uri.parse("package:$packageName")
                        }
                    )
                }
                .show()
        }
    }

    /**
     * Watches the SMS provider so a message that arrives while the app is open
     * appears without a manual refresh. Reloads are debounced: marking a thread
     * read rewrites many rows at once, and each rewrite fires this callback.
     */
    private val smsObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            scheduleReload()
        }
    }

    private var reloadScheduled = false
    private val reloadRunnable = Runnable {
        reloadScheduled = false
        if (!isFinishing && !isDestroyed) loadThreads()
    }

    private fun scheduleReload() {
        refreshFromCache()
        if (reloadScheduled) return
        reloadScheduled = true
        main.postDelayed(reloadRunnable, 400)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        adapter = ThreadAdapter(
            onClick = { thread ->
                if (adapter.selectionCount > 0) adapter.toggleSelection(thread) else openThread(thread)
            },
            onLongClick = { thread -> adapter.toggleSelection(thread) },
            onAvatarClick = { thread -> ContactPreview.show(this, thread.address) },
            onCategoryClick = { thread -> showCategoryPicker(thread) },
            onSelectionChanged = { count -> updateSelectionUi(count) }
        )
        binding.recyclerThreads.layoutManager = LinearLayoutManager(this)
        binding.recyclerThreads.adapter = adapter
        UiMotion.list(binding.recyclerThreads)
        binding.recyclerThreads.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (recyclerView.computeVerticalScrollOffset() > 700) binding.fabScrollTop.show()
                else binding.fabScrollTop.hide()
            }
        })
        binding.fabScrollTop.setOnClickListener { binding.recyclerThreads.smoothScrollToPosition(0) }
        attachSwipeActions()

        /* اول فهرست، بعد بقیهٔ چیدمان.
           ساخت چیپ‌های دسته و خواندن تنظیمات ظاهر چند ده میلی‌ثانیه وقت
           می‌گیرد و اگر پیش از رنگ‌آمیزی ردیف‌ها انجام شود، همان تأخیری است
           که کاربر در باز شدن پیام‌ها می‌بیند. */
        paintCachedPreview()

        setUpFilterChips()
        applyAppearance()

        binding.buttonMakeDefault.setOnClickListener { requestDefaultRole() }
        binding.buttonRoleHelp.setOnClickListener { showRestrictedRoleHelp() }
        binding.fabCompose.setOnClickListener { startCompose() }
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_saved -> {
                    startActivity(Intent(this, SavedMessagesActivity::class.java))
                    false
                }
                R.id.nav_contacts -> {
                    rememberViewport()
                    archiveMode = false
                    contactsOnly = false
                    selectCategoryChip(Cat.PERSONAL)
                    applyFilter()
                    restoreViewport()
                    true
                }
                else -> {
                    rememberViewport()
                    archiveMode = false
                    contactsOnly = false
                    selectCategoryChip(null)
                    applyFilter()
                    restoreViewport()
                    true
                }
            }
        }

        loadCachedThreads()
        if (previewRows < 10) loadRecentPreview()
        // Request the default-SMS role before sensitive SMS permissions. This
        // ordering matters for modern Android's restricted-setting checks.
        if (isDefaultSmsApp()) ensurePermissions() else refreshBanner()
        scheduleUpdatePrompt()
    }

    /**
     * ردیف‌های ذخیره‌شده، پیش از هر کوئری و پیش از بقیهٔ چیدمان.
     *
     * این کار روی رشتهٔ UI فقط یک فایل کوچک را می‌خواند (۶۰ ردیف اول کش) و
     * همان چیزی است که «باز شدن فوری» را می‌سازد؛ بقیهٔ کارهای صفحه بعد از
     * رنگ‌آمیزی انجام می‌شوند.
     */
    private var previewRows = 0
    private fun paintCachedPreview() {
        val preview = ThreadCache.readPreview(this)
        previewRows = preview.size
        startLog("cache preview: ${preview.size} rows")
        if (preview.isEmpty()) return
        val categoryStore = CategoryStore(this)
        val active = categoryStore.active().mapTo(HashSet()) { it.id }
        allThreads = preview.map { cached -> cached.toSummary().let { row ->
            if (row.categoryId in active) row else row.copy(categoryId =
                categoryStore.disabledDestination(row.categoryId)?.takeIf { it in active } ?: Cat.OTHER)
        } }
        if (::adapter.isInitialized) adapter.submit(allThreads.sortedByDescending { it.date })
        showSkeleton(false)
        applyFilter()
        startLog("preview painted: ${allThreads.size} rows")
    }

    /**
     * یک خط لاگ برای زمان شروع، تا «تأخیر یک ثانیه‌ای» قابل اندازه‌گیری باشد.
     * خروجی با `adb logcat -s SmsGuardStart` دیده می‌شود.
     */
    private fun startLog(message: String) {
        android.util.Log.i(
            "SmsGuardStart",
            "$message at +${SystemClock.uptimeMillis() - Process.getStartUptimeMillis()}ms"
        )
    }

    /**
     * بررسی به‌روزرسانی، بعد از اولین فریم فهرست.
     *
     * این یک تصمیم صریح است: کاربر خواسته هیچ کاری، حتی یک پرسش به‌روزرسانی،
     * در مسیر باز شدن پیام‌ها نباشد. بررسی روی رشتهٔ پس‌زمینه است و پرسش هم
     * وقتی می‌رسد که فهرست مدتی است روی صفحه نشسته باشد.
     */
    private var updatePromptScheduled = false
    private fun scheduleUpdatePrompt() {
        if (updatePromptScheduled) return
        updatePromptScheduled = true
        binding.recyclerThreads.postDelayed({
            if (!isFinishing && !isDestroyed) ToolsActivity.maybePromptUpdate(this)
        }, 1500)
    }

    /**
     * The filter strip.
     *
     * One row of pills, 46dp tall, 8dp apart, with 18dp of horizontal padding
     * inside each. Only the categories whose shape carries meaning get an icon —
     * a warning for suspicious, a bank for banking, a bell for service — because
     * an icon on every chip turns the strip into noise.
     */
    private fun setUpFilterChips() {
        val previousSelection = selectedCategoryId
        binding.chipGroup.removeAllViews()
        // The public inbox taxonomy is intentionally compact. Archive and Trash
        // are destinations in the More menu, not categories competing for room
        // with real messages; unread stays at the far edge as a quick filter.
        val visible = CategoryStore(this).active().filter { it.id != Cat.TRASH }
        val entries = listOf<Pair<String?, String>>(null to getString(R.string.tab_all)) +
            visible.map { it.id to it.label(this) } +
            listOf(UNREAD_FILTER to getString(R.string.tab_unread))
        val idToCategory = HashMap<Int, String?>()
        val density = resources.displayMetrics.density
        entries.forEachIndexed { index, entry ->
            val category = entry.first?.let { CategoryStore(this).byId(it) }
            val baseColor = runCatching { Color.parseColor(category?.colorHex ?: "#0F766E") }
                .getOrDefault(Color.parseColor("#0F766E"))
            val soft = Color.rgb(
                (Color.red(baseColor) * .18 + 255 * .82).toInt(),
                (Color.green(baseColor) * .18 + 255 * .82).toInt(),
                (Color.blue(baseColor) * .18 + 255 * .82).toInt()
            )
            val chip = com.google.android.material.chip.Chip(this).apply {
                text = entry.second
                isCheckable = true
                isClickable = true
                id = View.generateViewId()
                chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(soft, ContextCompat.getColor(this@MainActivity, R.color.chip_inactive_bg))
                )
                val ink = baseColor
                setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(ink, ink)))
                val icon = if (entry.first == null) R.drawable.ic_tab_all else if (entry.first == UNREAD_FILTER) R.drawable.ic_unread else
                    (IconCatalog.byId(category?.iconId) ?: IconCatalog.forCategory(entry.first!!)).drawable
                if (icon != 0) {
                    chipIcon = ContextCompat.getDrawable(this@MainActivity, icon)?.mutate()?.apply {
                        isAutoMirrored = true
                    }
                    chipIconTint = ColorStateList.valueOf(ink)
                    chipIconSize = 21f * density
                }
                chipStrokeWidth = 0f
                chipStartPadding = 8f * density
                chipEndPadding = 8f * density
                chipCornerRadius = 20f * density
                chipMinHeight = 40f * density
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                // The Kotlin property is private; the public setter is not.
                setEnsureMinTouchTargetSize(false)
            }
            idToCategory[chip.id] = entry.first
            chip.tag = entry.first ?: "__all__"
            if (entry.first != null && entry.first != UNREAD_FILTER) {
                chip.setOnLongClickListener {
                    startActivity(Intent(this@MainActivity, CategoriesActivity::class.java)
                        .putExtra(CategoriesActivity.EXTRA_EDIT_CATEGORY, entry.first))
                    true
                }
            }
            binding.chipGroup.addView(chip)
        }
        binding.chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val first = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val next = idToCategory[first]
            // Only a change of view needs a new anchor; a re-check of the same
            // chip (list rebuild after an edit) keeps the current position.
            if (next != selectedCategoryId) rememberViewport()
            selectedCategoryId = next
            applyFilter()
            restoreViewport()
        }
        selectCategoryChip(previousSelection)
        categorySignature = CategoryStore(this).all().joinToString("|") {
            "${it.id}:${it.label(this)}:${it.colorHex}:${it.iconId}:${it.order}:${it.enabled}"
        }
    }

    private fun selectCategoryChip(categoryId: String?) {
        val key = categoryId ?: "__all__"
        val chip = (0 until binding.chipGroup.childCount).map { binding.chipGroup.getChildAt(it) }
            .firstOrNull { it.tag == key } as? com.google.android.material.chip.Chip
        val target = chip ?: binding.chipGroup.getChildAt(0) as? com.google.android.material.chip.Chip
        target?.let { binding.chipGroup.check(it.id) }
    }

    /** Hides the parts of the screen the user asked not to see. */
    private fun applyChipVisibility() {
        binding.chipScroll.visibility =
            if (theme.showChips && !contactsOnly && !archiveMode) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------- lifecycle

    override fun onStart() {
        super.onStart()
        // The AI stage can re-label a message after the fact; refresh when it does.
        MessageBus.register(refresh)
        contentResolver.registerContentObserver(
            Telephony.Sms.CONTENT_URI, true, smsObserver
        )
    }

    override fun onStop() {
        MessageBus.unregister(refresh)
        runCatching { contentResolver.unregisterContentObserver(smsObserver) }
        main.removeCallbacks(reloadRunnable)
        reloadScheduled = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (::adapter.isInitialized) adapter.refreshNotificationState()
        if (::adapter.isInitialized) adapter.refreshDrafts()
        reconcileUnreadBadges()
        refreshBanner()
        applyChipVisibility()
        val nextCategorySignature = CategoryStore(this).all().joinToString("|") {
            "${it.id}:${it.label(this)}:${it.colorHex}:${it.iconId}:${it.order}:${it.enabled}"
        }
        if (nextCategorySignature != categorySignature) {
            selectedCategoryId = null
            setUpFilterChips()
        }

        // Appearance may have changed on the settings screen. Applying the new
        // layout in place means the inbox behind it is already correct when the
        // user comes back.
        val next = theme.snapshot()
        if (next != drawnLayout) {
            drawnLayout = next
            adapter.applyLayout(next)
            applyListPadding()
            applyPalette()
            applyFilter()
        }
        BackgroundRenderer.apply(binding.root, this, theme.backgroundStyle, theme.backgroundImageUri, theme.backgroundPreset)
        applyGlassSurfaces()

        refreshFromCache()
        loadThreads()
    }

    private fun applyAppearance() {
        drawnLayout = theme.snapshot()
        adapter.applyLayout(drawnLayout!!)
        applyChipVisibility()
        applyListPadding()
        applyPalette()
        BackgroundRenderer.apply(binding.root, this, theme.backgroundStyle, theme.backgroundImageUri, theme.backgroundPreset)
        applyGlassSurfaces()
    }

    private fun applyGlassSurfaces() {
        val alpha = if (theme.hasWallpaper()) (theme.surfaceOpacity * 255 / 100) else 255
        val surface = (alpha shl 24) or (ContextCompat.getColor(this, R.color.card_bg) and 0x00FFFFFF)
        binding.toolbar.setBackgroundColor(surface)
        binding.bottomNav.backgroundTintList = ColorStateList.valueOf(surface)
    }

    private fun applyPalette() {
        val accent = theme.accentColor()
        binding.fabCompose.backgroundTintList = ColorStateList.valueOf(accent)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        binding.bottomNav.itemIconTintList = ColorStateList(
            states, intArrayOf(accent, ContextCompat.getColor(this, R.color.nav_icon_inactive))
        )
        binding.bottomNav.itemTextColor = ColorStateList(
            states, intArrayOf(accent, ContextCompat.getColor(this, R.color.nav_icon_inactive))
        )
        // Category chips keep their semantic pastel colours; the global accent
        // still controls navigation and the compose action.
    }

    private fun applyListPadding() {
        val layout = drawnLayout ?: return
        val pad = (layout.listPadding * resources.displayMetrics.density).toInt()
        binding.recyclerThreads.setPadding(0, pad, 0, pad + (72 * resources.displayMetrics.density).toInt())
    }

    // ------------------------------------------------------------ permissions

    private fun ensurePermissions() {
        val needed = mutableListOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            OfflineInboxClassifier.scheduleIfNeeded(this)
            loadThreads()
        } else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun isDefaultSmsApp(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_SMS) == true
        } else {
            packageName == Telephony.Sms.getDefaultSmsPackage(this)
        }

    private fun requestDefaultRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS) &&
                !rm.isRoleHeld(RoleManager.ROLE_SMS)
            ) {
                /* روی اندروید ۱۳+ برای اپ نصب‌شده خارج از فروشگاه، سیستم ممکن است
                   دیالوگ نقش را نشان ندهد یا بلافاصله رد کند؛ در آن حالت کاربر
                   باید «اجازهٔ تنظیمات محدودشده» را روشن کند. */
                try {
                    roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_SMS))
                    return
                } catch (t: Throwable) {
                    roleHelpPrefs.edit().putBoolean("role_request_denied", true).apply()
                }
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                startActivity(Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).apply {
                    putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
                })
                return
            } catch (t: Throwable) {
                // پایین‌تر مسیر تنظیمات امتحان می‌شود.
            }
        }
        showRestrictedRoleHelp()
        openDefaultAppsSettings()
    }

    /** مسیر پشتیبان: صفحهٔ «برنامه‌های پیش‌فرض» تنظیمات. */
    private fun openDefaultAppsSettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            } catch (e2: Exception) {
                Toast.makeText(this, R.string.open_settings_manually, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showRestrictedRoleHelp() {
        ChoiceSheet.show(this, getString(R.string.restricted_sms_title), listOf(
            ChoiceSheet.Option(getString(R.string.open_app_settings), R.drawable.ic_settings,
                detail = getString(R.string.restricted_sms_settings_hint)),
            ChoiceSheet.Option(getString(R.string.open_android_help), R.drawable.ic_cat_security,
                detail = getString(R.string.restricted_sms_store_hint)),
            ChoiceSheet.Option(getString(R.string.play_protect_help), R.drawable.ic_tab_suspicious,
                detail = getString(R.string.play_protect_hint)),
            ChoiceSheet.Option(getString(R.string.try_again), R.drawable.ic_archive)
        )) { which ->
            when (which) {
                0 -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.parse("package:$packageName")
                })
                1 -> startActivity(Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://support.google.com/android/answer/12623953")))
                2 -> startActivity(Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://support.google.com/googleplay/android-developer/contact/protectappeal")))
                else -> requestDefaultRole()
            }
        }
    }

    private fun refreshBanner() {
        val isDefault = isDefaultSmsApp()
        if (isDefault) roleHelpPrefs.edit().remove("role_request_denied").apply()
        binding.cardDefaultBanner.visibility = if (isDefault) View.GONE else View.VISIBLE
        binding.buttonRoleHelp.visibility = if (!isDefault &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            roleHelpPrefs.getBoolean("role_request_denied", false)) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ data

    /**
     * Paints whatever the last session stored, without touching the provider.
     * This is the step that takes the cold start from seconds to a frame.
     *
     * Reading the cache is a file read plus a parse, so it runs on the worker
     * and the rows are handed to the main thread in one go. The skeleton is
     * already on screen, so this only has to be quick, not instant.
     */
    private fun loadCachedThreads() {
        if (loadedFromCache) return
        worker.execute {
            val cached = try {
                repo.cachedThreads()
            } catch (t: Throwable) {
                emptyList()
            }
            if (cached.isEmpty()) return@execute
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (allThreads.size >= cached.size) return@runOnUiThread
                loadedFromCache = true
                allThreads = cached
                showSkeleton(false)
                applyFilter()
            }
        }
    }

    /** A damaged or one-row cache still gets a useful first page promptly. */
    private fun loadRecentPreview() {
        previewWorker.execute {
            val recent = runCatching {
                SmsRepository(this).loadThreads(scanLimit = 350, useCache = false)
            }.getOrDefault(emptyList())
            if (recent.isEmpty()) return@execute
            main.post {
                if (isFinishing || isDestroyed) return@post
                val merged = LinkedHashMap<Long, ThreadSummary>()
                allThreads.forEach { merged[it.threadId] = it }
                recent.forEach { row ->
                    val old = merged[row.threadId]
                    if (old == null || row.date >= old.date) merged[row.threadId] = row
                }
                allThreads = merged.values.sortedByDescending { it.date }
                showSkeleton(false)
                applyFilter()
            }
        }
    }

    /** The receiver patches this snapshot before notifying the open inbox. */
    private fun refreshFromCache() {
        if (!::adapter.isInitialized) return
        val recent = ThreadCache.readPreview(this, 80)
        if (recent.isEmpty()) return
        val active = CategoryStore(this).active().mapTo(HashSet()) { it.id }
        val merged = LinkedHashMap<Long, ThreadSummary>()
        allThreads.forEach { merged[it.threadId] = it }
        recent.forEach { cached ->
            val row = cached.toSummary().let {
                if (it.categoryId in active) it else it.copy(categoryId = Cat.OTHER)
            }
            val old = merged[row.threadId]
            if (old == null || row.date > old.date) merged[row.threadId] = row
        }
        allThreads = merged.values.sortedByDescending { it.date }
        showSkeleton(false)
        applyFilter()
    }

    /**
     * Provider work: reading the mailbox and classifying senders is far too
     * heavy for the main thread — doing it there produced
     * "ANR in ir.inod.smsguard (MainActivity)" on a real device.
     *
     * The skeleton placeholder only appears when there is genuinely nothing to
     * show, so a warm start never flashes an empty screen.
     */
    private fun loadThreads() {
        if (syncRunning) { syncPending = true; return }
        syncRunning = true
        if (allThreads.isEmpty()) showSkeleton(true)
        worker.execute {
            val started = System.currentTimeMillis()
            // Build (or repair) the address book first, off the main thread, so
            // the Contacts filter and every name lookup afterwards are memory
            // reads. An empty index is rebuilt rather than trusted, which is how
            // the Contacts tab recovers after the permission is granted.
            try {
                ContactsIndex.ensure(this)
                main.post { if (!isFinishing && !isDestroyed) adapter.refreshContactNames() }
            } catch (t: Throwable) {
                // no contacts permission: an empty index is fine
            }
            val threads = try {
                repo.loadThreads(progressEvery = Int.MAX_VALUE, onProgress = { partial ->
                    main.post {
                        if (isFinishing || isDestroyed || partial.isEmpty()) return@post
                        allThreads = partial
                        initialLoadDone = true
                        showSkeleton(false)
                        applyFilter()
                    }
                })
            } catch (t: Throwable) {
                emptyList()
            }
            val elapsed = System.currentTimeMillis() - started
            runOnUiThread {
                syncRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (threads.isNotEmpty()) {
                    val latest = ThreadCache.readPreview(this, 80).map { it.toSummary() }
                    val byId = LinkedHashMap<Long, ThreadSummary>()
                    threads.forEach { byId[it.threadId] = it }
                    latest.forEach { if ((byId[it.threadId]?.date ?: 0L) < it.date) byId[it.threadId] = it }
                    allThreads = byId.values.sortedByDescending { it.date }
                }
                cleanExpiredTrash(allThreads)
                initialLoadDone = true
                showSkeleton(false)
                applyFilter()
                startLog("provider scan finished: ${allThreads.size} rows")
                /* شروع برنامه همیشه «همه» و از بالای فهرست است؛ جای اسکرول
                   فقط داخل خودِ نشست حفظ می‌شود. */
                if (!initialScrollDone) {
                    initialScrollDone = true
                    binding.recyclerThreads.scrollToPosition(0)
                }
                if (BuildConfig.DEBUG) {
                    android.util.Log.d("SmsGuard", "inbox sync finished in ${elapsed}ms")
                }
                if (syncPending) { syncPending = false; loadThreads() }
            }
        }
    }

    private fun cleanExpiredTrash(rows: List<ThreadSummary>) {
        if (trashCleanupDone) return
        trashCleanupDone = true
        val days = SettingsStore(this).trashRetentionDays
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 24L * 60L * 60L * 1000L
        val victims = rows.filter { it.categoryId == Cat.TRASH && it.date < cutoff }
        if (victims.isEmpty()) return
        worker.execute {
            victims.forEach { repo.deleteThread(it.threadId) }
            ThreadCache.clear(this)
            main.post { loadThreads() }
        }
    }

    private fun showSkeleton(visible: Boolean) {
        binding.skeleton.visibility = if (visible) View.VISIBLE else View.GONE
        binding.recyclerThreads.visibility = if (visible) View.INVISIBLE else View.VISIBLE
        skeletonPulse?.cancel()
        skeletonPulse = if (visible) {
            android.animation.ObjectAnimator
                .ofFloat(binding.skeleton, "alpha", 1f, 0.45f)
                .apply {
                    duration = 700
                    repeatMode = android.animation.ValueAnimator.REVERSE
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    start()
                }
        } else {
            binding.skeleton.alpha = 1f
            null
        }
    }

    override fun onDestroy() {
        skeletonPulse?.cancel()
        worker.shutdownNow()
        previewWorker.shutdownNow()
        super.onDestroy()
    }

    /** Search, plus the actions that used to live in a row of buttons. */
    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        val ink = ContextCompat.getColor(this, R.color.text_primary)
        menu.add(0, MENU_SEARCH, 0, R.string.search)
            .setIcon(R.drawable.ic_search)
        menu.add(0, MENU_MORE, 1, R.string.more_short)
            .setIcon(R.drawable.ic_more)
        menu.add(0, MENU_READ_ALL, 2, R.string.mark_all_read)
            .setIcon(R.drawable.ic_mark_read)
        /* این هشت مورد فقط از طریق شیت «گزینه‌های بیشتر» باز می‌شوند؛ اگر در Menu
           اضافه شوند، آیکن سه‌نقطهٔ سیستم کنار سه‌نقطهٔ خودِ اپ ظاهر می‌شود. */
        menu.add(0, MENU_MARK_READ, 0, R.string.mark_read)
            .setIcon(R.drawable.ic_mark_read)
        menu.add(0, MENU_BULK_SPAM, 2, R.string.mark_spam)
            .setIcon(R.drawable.ic_tab_spam)
        menu.add(0, MENU_BULK_TRASH, 1, R.string.move_to_trash)
            .setIcon(R.drawable.ic_tab_trash)
        menu.add(0, MENU_BULK_RESTORE, 3, R.string.restore_from_trash)
            .setIcon(R.drawable.ic_archive)
        menu.add(0, MENU_SELECTION_MORE, 4, R.string.more_short)
            .setIcon(R.drawable.ic_more)
        menu.add(0, MENU_SELECTION_CLOSE, 5, R.string.cancel)
            .setIcon(R.drawable.ic_close)

        /* نوار بالا هم مثل نوار انتخاب پیام: آیکن بالا، نام ریز زیرش — تا
           معلوم باشد کدام «حذف» است، کدام «اسپم» و کدام «بیشتر». */
        listOf(
            Triple(MENU_SEARCH, R.drawable.ic_search, R.string.search),
            Triple(MENU_MORE, R.drawable.ic_more, R.string.more_short),
            Triple(MENU_READ_ALL, R.drawable.ic_mark_read, R.string.mark_all_read),
            Triple(MENU_MARK_READ, R.drawable.ic_mark_read, R.string.mark_read),
            Triple(MENU_BULK_TRASH, R.drawable.ic_tab_trash, R.string.tab_trash),
            Triple(MENU_BULK_SPAM, R.drawable.ic_tab_spam, R.string.mark_spam),
            Triple(MENU_SELECTION_MORE, R.drawable.ic_more, R.string.more_short)
        ).forEach { (id, icon, label) ->
            menu.findItem(id)?.let { item ->
                LabeledActions.attach(this, item, icon, label, ink) { onOptionsItemSelected(item) }
            }
        }
        return true
    }

    override fun onPrepareOptionsMenu(menu: android.view.Menu): Boolean {
        val selecting = ::adapter.isInitialized && adapter.selectionCount > 0
        val iconInk = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_primary))
        listOf(MENU_MARK_READ, MENU_BULK_SPAM, MENU_BULK_TRASH,
            MENU_BULK_RESTORE, MENU_SEARCH, MENU_MORE).forEach { id ->
            menu.findItem(id)?.iconTintList = iconInk
        }
        listOf(MENU_MARK_READ, MENU_BULK_SPAM, MENU_BULK_TRASH).forEach {
            menu.findItem(it)?.isVisible = selecting
        }
        menu.findItem(MENU_BULK_RESTORE)?.isVisible = selecting && selectedCategoryId == Cat.TRASH
        menu.findItem(MENU_SELECTION_MORE)?.isVisible = selecting
        menu.findItem(MENU_SELECTION_CLOSE)?.isVisible = false
        if (selectedCategoryId == Cat.TRASH) menu.findItem(MENU_BULK_TRASH)?.isVisible = false
        menu.findItem(MENU_SEARCH)?.isVisible = !selecting
        menu.findItem(MENU_MORE)?.isVisible = !selecting
        menu.findItem(MENU_READ_ALL)?.isVisible = !selecting && selectedCategoryId == UNREAD_FILTER
        listOf(MENU_REFRESH, MENU_RULES, MENU_BLOCKED, MENU_TRASH, MENU_MANAGE, MENU_ARCHIVED,
            MENU_SETTINGS, MENU_DELETED_MESSAGES).forEach {
            menu.findItem(it)?.isVisible = false
        }
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        when (item.itemId) {
            MENU_MORE -> showMainMenu()
            MENU_READ_ALL -> markAllUnreadRead()
            MENU_SEARCH -> showSearch()
            MENU_REFRESH -> {
                ThreadCache.clear(this)
                toast(R.string.refreshing)
                loadThreads()
            }
            MENU_RULES -> startActivity(Intent(this, RulesActivity::class.java))
            MENU_BLOCKED -> showBlockedLog()
            MENU_DELETED_MESSAGES -> {
                startActivity(android.content.Intent(this, TrashedMessagesActivity::class.java))
                true
            }
            MENU_TRASH -> {
                startActivity(Intent(this, FolderActivity::class.java).putExtra(FolderActivity.EXTRA_FOLDER, FolderActivity.TRASH))
            }
            MENU_MANAGE -> startActivity(Intent(this, ManagerActivity::class.java))
            MENU_ARCHIVED -> showArchived()
            MENU_SETTINGS -> startActivity(Intent(this, SettingsActivity::class.java))
            MENU_TOOLS -> startActivity(Intent(this, ToolsActivity::class.java))
            MENU_MARK_READ -> bulkMarkRead()
            MENU_BULK_SPAM -> bulkCategory(Cat.SPAM)
            MENU_BULK_TRASH -> bulkCategory(Cat.TRASH)
            MENU_BULK_RESTORE -> bulkCategory(Cat.OTHER)
            MENU_SELECTION_MORE -> showSelectionMore()
            MENU_SELECTION_CLOSE -> adapter.clearSelection()
            android.R.id.home -> if (adapter.selectionCount > 0) adapter.clearSelection() else return super.onOptionsItemSelected(item)
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun showMainMenu() {
        val ids = listOf(MENU_REFRESH, MENU_ARCHIVED, MENU_TRASH, MENU_DELETED_MESSAGES, MENU_RULES,
            MENU_BLOCKED, MENU_MANAGE, MENU_SETTINGS, MENU_TOOLS)
        val labels = listOf(R.string.refresh, R.string.archived, R.string.tab_trash,
            R.string.trash_deleted_messages, R.string.rules, R.string.blocked_log,
            R.string.manage_brands, R.string.settings, R.string.tools_title)
        val icons = listOf(R.drawable.ic_archive, R.drawable.ic_archive, R.drawable.ic_tab_trash,
            R.drawable.ic_tab_trash, R.drawable.ic_cat_security, R.drawable.ic_tab_spam,
            R.drawable.ic_cat_bank, R.drawable.ic_settings, R.drawable.ic_cat_security)
        val details = listOf(
            R.string.menu_refresh_detail, R.string.menu_archive_detail,
            R.string.menu_trash_detail, R.string.menu_deleted_detail,
            R.string.menu_rules_detail, R.string.menu_blocked_detail,
            R.string.menu_senders_detail, R.string.menu_settings_detail, R.string.menu_tools_detail
        )
        ChoiceSheet.show(this, getString(R.string.more_actions), ids.indices.map { index ->
            ChoiceSheet.Option(getString(labels[index]), icons[index], detail = getString(details[index]))
        }) { index ->
            handleMainAction(ids[index])
        }
    }

    /**
     * بولت «خوانده‌نشده» را با وضعیت واقعی provider همگام می‌کند.
     * با یک کوئری سبک (فقط ردیف‌های خوانده‌نشده) — بدون اسکن کامل صندوق.
     */
    private fun reconcileUnreadBadges() {
        if (!::adapter.isInitialized) return
        worker.execute {
            val unread = repo.unreadThreadIds()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                var changed = false
                val nextAll = allThreads.map { row ->
                    if (row.unreadCount > 0 && row.threadId !in unread) {
                        changed = true
                        row.copy(unreadCount = 0)
                    } else row
                }
                if (!changed) return@runOnUiThread
                allThreads = nextAll
                rendered = rendered.map { row ->
                    if (row.unreadCount > 0 && row.threadId !in unread) row.copy(unreadCount = 0) else row
                }
                adapter.merge(rendered)
                binding.textEmpty.visibility = if (rendered.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    /** اجرای اکشن‌های شیت «گزینه‌های بیشتر» بدون وابستگی به MenuItem. */
    private fun handleMainAction(id: Int) {
        when (id) {
            MENU_REFRESH -> {
                ThreadCache.clear(this)
                toast(R.string.refreshing)
                loadThreads()
            }
            MENU_ARCHIVED -> showArchived()
            MENU_TRASH -> startActivity(
                Intent(this, FolderActivity::class.java)
                    .putExtra(FolderActivity.EXTRA_FOLDER, FolderActivity.TRASH)
            )
            MENU_DELETED_MESSAGES -> startActivity(Intent(this, TrashedMessagesActivity::class.java))
            MENU_RULES -> startActivity(Intent(this, RulesActivity::class.java))
            MENU_BLOCKED -> showBlockedLog()
            MENU_MANAGE -> startActivity(Intent(this, ManagerActivity::class.java))
            MENU_SETTINGS -> startActivity(Intent(this, SettingsActivity::class.java))
            MENU_TOOLS -> startActivity(Intent(this, ToolsActivity::class.java))
        }
    }

    private fun markAllUnreadRead() {
        val rows = allThreads.filter {
            it.unreadCount > 0 && it.categoryId != Cat.TRASH && !senderStore.isArchived(it.address)
        }
        if (rows.isEmpty()) return
        val ids = rows.mapTo(HashSet()) { it.threadId }
        worker.execute {
            rows.forEach { repo.markThreadRead(it.threadId) }
            main.post {
                if (isFinishing || isDestroyed) return@post
                allThreads = allThreads.map { row ->
                    if (row.threadId in ids) row.copy(unreadCount = 0) else row
                }
                applyFilter()
                loadThreads()
            }
        }
    }

    private fun updateSelectionUi(count: Int) {
        supportActionBar?.setDisplayHomeAsUpEnabled(count > 0)
        if (count > 0) supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_close)
        supportActionBar?.title = if (count > 0) Dates.count(this, count) else
            getString(if (contactsOnly) R.string.tab_contacts else R.string.tab_messages)
        invalidateOptionsMenu()
    }

    private fun showSelectionMore() {
        val selected = adapter.selectedItems()
        if (selected.isEmpty()) return
        ChoiceSheet.show(this, Dates.count(this, selected.size), listOf(
            ChoiceSheet.Option(getString(R.string.archive), R.drawable.ic_archive),
            ChoiceSheet.Option(getString(R.string.pin), R.drawable.ic_pin),
            ChoiceSheet.Option(getString(R.string.change_category), R.drawable.ic_tab_all)
        )) { which ->
            when (which) {
                0 -> selected.forEach { senderStore.setArchived(it.address, true) }
                1 -> selected.forEach { senderStore.setPinned(it.address, true) }
                2 -> {
                    val categories = CategoryStore(this).active().filter { it.id != Cat.TRASH }
                    ChoiceSheet.show(this, getString(R.string.change_category), categories.map { cat ->
                        ChoiceSheet.Option(cat.label(this),
                            (IconCatalog.byId(cat.iconId) ?: IconCatalog.forCategory(cat.id)).drawable,
                            runCatching { Color.parseColor(cat.colorHex) }.getOrNull())
                    }) { index ->
                        val id = categories[index].id
                        selected.forEach { row ->
                            senderStore.setCategory(row.address, id)
                            messageCats.setByUser(row.messageId, id)
                        }
                        Classifier.invalidateCaches()
                        ThreadCache.clear(this)
                        allThreads = allThreads.map { row ->
                            if (selected.any { it.threadId == row.threadId }) row.copy(categoryId = id)
                            else row
                        }
                        adapter.clearSelection()
                        applyFilter()
                    }
                    return@show
                }
            }
            adapter.clearSelection()
            applyFilter()
        }
    }

    private fun attachSwipeActions() {
        val callback = object : ItemTouchHelper.SimpleCallback(
            0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ) = false

            override fun getSwipeDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int =
                if (adapter.selectionCount > 0 || !SettingsStore(this@MainActivity).swipeEnabled) 0
                else super.getSwipeDirs(recyclerView, viewHolder)

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val position = viewHolder.bindingAdapterPosition
                val row = adapter.itemAt(position) ?: run {
                    if (position >= 0) adapter.notifyItemChanged(position)
                    return
                }
                val action = if (direction == ItemTouchHelper.RIGHT) {
                    SettingsStore(this@MainActivity).swipeRightAction
                } else SettingsStore(this@MainActivity).swipeLeftAction
                Snackbar.make(binding.root, swipeActionLabel(action), 1000).show()
                if (action == SwipeAction.READ) {
                    // Keep the action visible for a moment, then settle only
                    // this row. Removing it in Unread must not refresh the list.
                    main.postDelayed({
                        if (!isFinishing && !isDestroyed) {
                            allThreads = allThreads.map {
                                if (it.threadId == row.threadId) it.copy(unreadCount = 0) else it
                            }
                            val remove = selectedCategoryId == UNREAD_FILTER
                            rendered = if (remove) rendered.filterNot { it.threadId == row.threadId }
                                else rendered.map { if (it.threadId == row.threadId) it.copy(unreadCount = 0) else it }
                            adapter.finishReadSwipe(row.threadId, remove)
                            binding.textEmpty.visibility = if (rendered.isEmpty()) View.VISIBLE else View.GONE
                            worker.execute { repo.markThreadRead(row.threadId) }
                        }
                    }, 2000L)
                } else {
                    performSwipeAction(row, action)
                    /* نوار رنگی سوئیپ نباید بماند: همان لحظه ردیف بازنشانی می‌شود. */
                    if (position >= 0 && position < adapter.itemCount) {
                        binding.recyclerThreads.post { adapter.notifyItemChanged(position) }
                    }
                }
            }

            override fun onChildDraw(
                c: Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE) {
                    val item = viewHolder.itemView
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = ContextCompat.getColor(
                            this@MainActivity,
                            if (dX > 0) R.color.colorPrimary else R.color.danger
                        )
                    }
                    if (dX > 0) c.drawRect(
                        item.left.toFloat(), item.top.toFloat(),
                        item.left + dX, item.bottom.toFloat(), paint
                    ) else c.drawRect(
                        item.right + dX, item.top.toFloat(),
                        item.right.toFloat(), item.bottom.toFloat(), paint
                    )
                    paint.color = Color.WHITE
                    paint.textSize = 14f * resources.displayMetrics.scaledDensity
                    paint.textAlign = if (dX > 0) Paint.Align.LEFT else Paint.Align.RIGHT
                    val baseline = item.top + item.height / 2f - (paint.ascent() + paint.descent()) / 2f
                    val inset = 20f * resources.displayMetrics.density
                    c.drawText(
                        swipeActionLabel(if (dX > 0) SettingsStore(this@MainActivity).swipeRightAction else SettingsStore(this@MainActivity).swipeLeftAction),
                        if (dX > 0) item.left + inset else item.right - inset,
                        baseline,
                        paint
                    )
                }
                super.onChildDraw(
                    c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive
                )
            }
        }
        ItemTouchHelper(callback).attachToRecyclerView(binding.recyclerThreads)
    }

    private fun performSwipeAction(row: ThreadSummary, action: String) {
        when (action) {
            SwipeAction.READ -> Unit // The delayed swipe completion handles this.
            SwipeAction.TRASH -> changeCategory(row, Cat.TRASH)
            SwipeAction.ARCHIVE -> { senderStore.setArchived(row.address, true); applyFilter() }
            else -> changeCategory(row, Cat.SPAM)
        }
    }

    private fun swipeActionLabel(action: String): String = getString(when (action) {
        SwipeAction.READ -> R.string.swipe_mark_read
        SwipeAction.TRASH -> R.string.move_to_trash
        SwipeAction.ARCHIVE -> R.string.archive
        else -> R.string.mark_spam
    })

    private fun bulkMarkRead() {
        val rows = adapter.selectedItems()
        adapter.clearSelection()
        worker.execute {
            rows.forEach { repo.markThreadRead(it.threadId) }
            main.post {
                loadThreads()
                showUndo {
                    worker.execute {
                        rows.forEach { repo.markThreadUnread(it.threadId) }
                        main.post { loadThreads() }
                    }
                }
            }
        }
    }

    private fun bulkCategory(categoryId: String) {
        val rows = adapter.selectedItems()
        val previous = rows.associate { row ->
            row.threadId to Pair(senderStore.categoryFor(row.address), messageCats.categoryFor(row.messageId))
        }
        adapter.clearSelection()
        rows.forEach { row ->
            senderStore.setCategory(row.address, categoryId)
            messageCats.setByUser(row.messageId, categoryId)
            if (categoryId == Cat.SPAM) {
                SenderProfileStore(this).recordFeedback(row.address, true)
                LearnedWeights(this).record(row.snippet, true)
                CampaignStore(this).markSpam(row.messageId)
            }
        }
        Classifier.invalidateCaches()
        ThreadCache.clear(this)
        val movedIds = rows.mapTo(HashSet()) { it.threadId }
        allThreads = allThreads.map { row ->
            if (row.threadId in movedIds) row.copy(categoryId = categoryId) else row
        }
        applyFilter()
        loadThreads()
        showUndo {
            rows.forEach { row ->
                val old = previous[row.threadId]
                senderStore.setCategory(row.address, old?.first ?: Cat.OTHER)
                messageCats.setByUser(row.messageId, old?.second ?: old?.first ?: Cat.OTHER)
                if (categoryId == Cat.SPAM) {
                    SenderProfileStore(this).revertFeedback(row.address, true)
                    LearnedWeights(this).revert(row.snippet, true)
                }
            }
            Classifier.invalidateCaches()
            ThreadCache.clear(this)
            loadThreads()
        }
    }

    @Deprecated("Handled for selection mode")
    override fun onBackPressed() {
        if (::adapter.isInitialized && adapter.selectionCount > 0) adapter.clearSelection()
        else if (archiveMode) {
            rememberViewport()
            archiveMode = false
            applyFilter()
            restoreViewport()
        }
        else super.onBackPressed()
    }

    /**
     * Search filters the already-loaded rows instead of re-reading the
     * provider, so results appear as the user types.
     */
    private fun showSearch() {
        startActivity(Intent(this, SearchActivity::class.java))
    }

    private fun applyFilter() {
        invalidateOptionsMenu()
        val inboxFlags = senderStore.inboxFlags()
        val spamIds = CategoryStore(this).active().filter { it.spamFolder }.map { it.id }.toSet()
        val byTab = when {
            archiveMode -> allThreads.filter { inboxFlags[it.address]?.second == true }
            selectedCategoryId == UNREAD_FILTER -> allThreads.filter { it.unreadCount > 0 && it.categoryId != Cat.TRASH }
            contactsOnly -> allThreads.filter {
                ContactsIndex.isKnownContact(it.address) && it.categoryId != Cat.TRASH
            }
            selectedCategoryId != null -> allThreads.filter { it.categoryId == selectedCategoryId }
            /* «همه»: سطل زباله و پوشه‌های اسپم پنهان می‌شوند، ولی گفتگوهای
               بایگانی‌شده دیده می‌شوند (قبلاً بایگانی‌شده هم غیب می‌شد و
               کاربر فکر می‌کرد پیامش گم شده). */
            else -> allThreads.filterNot { it.categoryId in spamIds || it.categoryId == Cat.TRASH }
        }
        /* فیلتر بایگانی فقط در نمای «بایگانی» اعمال می‌شود، نه در همه‌جا؛
           وگرنه گفتگوی بایگانی‌شده از «همه» و «مخاطبین» هم غیب می‌شود. */
        val visibleRows = byTab.sortedWith(
            compareByDescending<ThreadSummary> { inboxFlags[it.address]?.first == true }
                .thenByDescending { it.date }
        )
        val filteredBase = if (query.isBlank()) {
            visibleRows
        } else {
            val needle = query.lowercase()
            visibleRows.filter {
                it.snippet.lowercase().contains(needle) ||
                    it.address.lowercase().contains(needle) ||
                    ContactNames.displayNameUi(it.address).lowercase().contains(needle)
            }
        }
        val filtered = filteredBase.map { row -> row.copy(pinned = inboxFlags[row.address]?.first == true) }

        adapter.merge(filtered)
        rendered = filtered

        /* در تب سطل زباله، پیام‌های حذف‌شده هم باید دیده شوند؛ وگرنه کاربر فکر
           می‌کند حذف انجام نشده و سطل خالی است. */
        val trashedCount =
            if (selectedCategoryId == Cat.TRASH) TrashStore(this).count() else 0
        if (filtered.isEmpty() && trashedCount > 0) {
            binding.textEmptyLabel.text =
                getString(R.string.trash_deleted_messages) + " (" + trashedCount + ")"
            binding.textEmpty.setOnClickListener {
                startActivity(android.content.Intent(this, TrashedMessagesActivity::class.java))
            }
        } else {
            binding.textEmptyLabel.setText(
                if (contactsOnly) R.string.no_contacts_threads else R.string.no_threads
            )
            binding.textEmpty.setOnClickListener(null)
        }
        val loading = filtered.isEmpty() && !initialLoadDone
        binding.textEmpty.visibility =
            if (filtered.isEmpty() && !loading) View.VISIBLE else View.GONE
        if (loading) showSkeleton(binding.skeleton.visibility == View.VISIBLE || allThreads.isEmpty())

        // The category strip belongs to the message list; the Contacts
        // destination answers a different question.
        binding.chipScroll.visibility =
            if (theme.showChips && !contactsOnly && !archiveMode) View.VISIBLE else View.GONE
        supportActionBar?.title =
            getString(if (archiveMode) R.string.archived else if (contactsOnly) R.string.tab_contacts else R.string.tab_messages)
    }

    private fun openThread(thread: ThreadSummary) {
        startActivity(
            Intent(this, ConversationActivity::class.java).apply {
                putExtra(ConversationActivity.EXTRA_THREAD_ID, thread.threadId)
                putExtra(ConversationActivity.EXTRA_ADDRESS, thread.address)
            }
        )
    }

    /**
     * New message.
     *
     * The recipient is chosen here, before the conversation screen opens,
     * because a conversation with nobody in it has nothing to show. The screen
     * still handles a missing recipient on its own, for the case where it is
     * opened from elsewhere.
     */
    private fun startCompose() {
        RecipientPicker(this).show(this) { picked ->
            startActivity(
                Intent(this, ConversationActivity::class.java)
                    .putExtra(ConversationActivity.EXTRA_ADDRESS, picked)
            )
        }
    }

    // ------------------------------------------------- long-press: categorise

    private fun showOptions(thread: ThreadSummary) {
        if (archiveMode) {
            ChoiceSheet.show(this, ContactNames.displayNameUi(thread.address), listOf(
                ChoiceSheet.Option(getString(R.string.open), R.drawable.ic_tab_all),
                ChoiceSheet.Option(getString(R.string.unarchive), R.drawable.ic_archive)
            )) { which ->
                if (which == 0) openThread(thread)
                else { senderStore.setArchived(thread.address, false); applyFilter() }
            }
            return
        }
        val inTrash = thread.categoryId == Cat.TRASH
        val options = if (inTrash) {
            arrayOf(
                getString(R.string.delete_forever),
                getString(R.string.delete_all)
            )
        } else {
            arrayOf(
                getString(if (senderStore.isPinned(thread.address)) R.string.unpin else R.string.pin),
                getString(R.string.archive),
                getString(if (senderStore.notificationsMuted(thread.address)) R.string.enable_notifications else R.string.mute_notifications),
                getString(R.string.change_category),
                getString(R.string.pick_color),
                getString(R.string.mark_spam),
                getString(R.string.mark_not_spam),
                getString(R.string.move_to_trash),
                getString(R.string.block_sender)
            )
        }
        val icons = if (inTrash) listOf(R.drawable.ic_tab_trash, R.drawable.ic_tab_trash)
            else listOf(R.drawable.ic_pin, R.drawable.ic_archive, R.drawable.ic_tab_service,
                R.drawable.ic_tab_all, R.drawable.ic_cat_shop, R.drawable.ic_tab_spam,
                R.drawable.ic_person, R.drawable.ic_tab_trash, R.drawable.ic_cat_security)
        ChoiceSheet.show(this, ContactNames.displayNameUi(thread.address),
            options.mapIndexed { index, label -> ChoiceSheet.Option(label, icons[index],
                if (label == getString(R.string.block_sender) || label == getString(R.string.delete_forever))
                    ContextCompat.getColor(this, R.color.danger) else null) }) { which ->
                if (inTrash) {
                    when (which) {
                        0 -> confirm(
                            R.string.delete_forever,
                            getString(
                                R.string.confirm_delete_thread,
                                ContactNames.displayNameUi(thread.address)
                            )
                        ) { deleteThreadForever(thread) }
                        1 -> confirm(
                            R.string.delete_all,
                            getString(R.string.confirm_empty_trash)
                        ) { emptyTrash() }
                    }
                    return@show
                }
                when (which) {
                    0 -> { senderStore.setPinned(thread.address, !senderStore.isPinned(thread.address)); applyFilter() }
                    1 -> { senderStore.setArchived(thread.address, true); applyFilter() }
                    2 -> { senderStore.setNotificationsMuted(thread.address, !senderStore.notificationsMuted(thread.address)); toast(R.string.saved) }
                    3 -> pickCategory(thread)
                    4 -> pickColor(thread)
                    5 -> confirm(R.string.mark_spam, getString(R.string.confirm_spam_msg)) {
                        changeCategory(thread, Cat.SPAM)
                    }
                    6 -> confirm(R.string.mark_not_spam, getString(R.string.confirm_ham_msg)) {
                        // Negative feedback: stop flagging this sender and tell
                        // the AI stage to leave it alone from now on.
                        senderStore.setPolicy(thread.address, SenderPolicy.NEVER_ANALYZE)
                        changeCategory(thread, Cat.OTHER)
                    }
                    7 -> confirm(R.string.move_to_trash, getString(R.string.confirm_trash_msg)) {
                        changeCategory(thread, Cat.TRASH)
                    }
                    8 -> confirm(R.string.block_sender, getString(R.string.confirm_block_msg)) {
                        RuleStore(this).add(thread.address, RuleTarget.SENDER, false)
                        toast(R.string.sender_blocked)
                    }
                }
            }
    }

    private fun showArchived() {
        startActivity(Intent(this, FolderActivity::class.java).putExtra(FolderActivity.EXTRA_FOLDER, FolderActivity.ARCHIVE))
    }

    /**
     * Deletion is a provider write plus a cache invalidation, so it runs on the
     * worker and reloads the list when it is done.
     */
    private fun deleteThreadForever(thread: ThreadSummary) {
        worker.execute {
            val deleted = try {
                repo.deleteThread(thread.threadId)
            } catch (t: Throwable) {
                false
            }
            Classifier.invalidateCaches()
            if (deleted) ThreadCache.clear(this)
            main.post {
                if (isFinishing || isDestroyed) return@post
                toast(if (deleted) R.string.cleared else R.string.send_failed)
                loadThreads()
            }
        }
    }

    private fun emptyTrash() {
        val victims = allThreads.filter { it.categoryId == Cat.TRASH }.map { it.threadId }
        worker.execute {
            try {
                victims.forEach { repo.deleteThread(it) }
            } catch (t: Throwable) {
                // Whatever was deleted stays deleted; the reload shows the rest.
            }
            Classifier.invalidateCaches()
            ThreadCache.clear(this)
            main.post {
                if (isFinishing || isDestroyed) return@post
                toast(R.string.cleared)
                loadThreads()
            }
        }
    }

    /** Every state-changing choice passes through here, so nothing is one-tap. */
    private fun confirm(titleRes: Int, message: String, onYes: () -> Unit) {
        ConfirmSheet.show(this, getString(titleRes), message, R.drawable.ic_warning, onConfirm = onYes)
    }

    private fun pickCategory(thread: ThreadSummary) {
        val cats = CategoryStore(this).all()
        ChoiceSheet.show(this, getString(R.string.change_category), cats.map { category ->
            ChoiceSheet.Option(category.label(this),
                (IconCatalog.byId(category.iconId) ?: IconCatalog.forCategory(category.id)).drawable,
                runCatching { Color.parseColor(category.colorHex) }.getOrNull())
        }) { which ->
                val chosen = cats.getOrNull(which) ?: return@show
                confirm(R.string.change_category, getString(R.string.confirm_category_msg)) {
                    changeCategory(thread, chosen.id)
                }
            }
    }

    /** Compact, coloured category chooser for the label directly on a row. */
    private fun showCategoryPicker(thread: ThreadSummary) {
        val categories = CategoryStore(this).active()
            .filter { it.id != Cat.TRASH }
        var chosen = categories.indexOfFirst { it.id == thread.categoryId }.coerceAtLeast(0)
        val group = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.VERTICAL
            val p = (8 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }
        categories.forEachIndexed { index, category ->
            val ink = runCatching { Color.parseColor(category.colorHex) }.getOrDefault(theme.accentColor())
            val row = android.widget.RadioButton(this).apply {
                id = View.generateViewId()
                text = category.label(this@MainActivity)
                textSize = 15f
                buttonTintList = ColorStateList.valueOf(ink)
                setTextColor(ink)
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 14f * resources.displayMetrics.density
                    setColor(Color.argb(22, Color.red(ink), Color.green(ink), Color.blue(ink)))
                }
                val margin = (3 * resources.displayMetrics.density).toInt()
                layoutParams = android.widget.RadioGroup.LayoutParams(-1, -2).apply { setMargins(margin, margin, margin, margin) }
                setPadding(12, 9, 12, 9)
                isChecked = index == chosen
                setOnClickListener { chosen = index }
            }
            group.addView(row)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.change_category)
            .setView(group)
            .setNegativeButton("✕", null)
            .setPositiveButton("✓") { _, _ ->
                categories.getOrNull(chosen)?.let { changeCategory(thread, it.id) }
            }
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.contentDescription = getString(R.string.cancel)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.contentDescription = getString(R.string.confirm)
    }

    /**
     * Colour picker as a grid of tappable circles, so the whole palette is
     * visible at once instead of scrolled past as wide rows.
     */
    private fun pickColor(thread: ThreadSummary) {
        val density = resources.displayMetrics.density
        val pad = (8 * density).toInt()
        val cell = (44 * density).toInt()
        val current = senderStore.colorFor(thread.address)

        val grid = android.widget.GridLayout(this).apply {
            columnCount = 4
            setPadding(pad * 2, pad * 2, pad * 2, pad * 2)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pick_color)
            .setView(grid)
            .setNeutralButton(R.string.color_default) { _, _ ->
                confirm(R.string.pick_color, getString(R.string.confirm_color_msg)) {
                    applyColor(thread, null)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()

        Categories.PALETTE.forEach { hex ->
            val wrapper = android.widget.FrameLayout(this).apply {
                layoutParams = android.widget.GridLayout.LayoutParams().apply {
                    width = cell + pad * 2
                    height = cell + pad * 2
                }
                setPadding(pad, pad, pad, pad)
            }
            val circle = View(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(cell, cell)
                background = swatch(hex, hex == current)
                contentDescription = hex
                setOnClickListener {
                    dialog.dismiss()
                    confirm(R.string.pick_color, getString(R.string.confirm_color_msg)) {
                        applyColor(thread, hex)
                    }
                }
            }
            wrapper.addView(circle)
            grid.addView(wrapper)
        }
        dialog.show()
    }

    /** Colour circle; the active one carries a white ring. */
    private fun swatch(hex: String, selected: Boolean): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(Color.parseColor(hex))
            if (selected) {
                setStroke((3 * resources.displayMetrics.density).toInt(), Color.WHITE)
            }
        }

    private fun applyColor(thread: ThreadSummary, hex: String?) {
        val previous = senderStore.colorFor(thread.address)
        senderStore.setColor(thread.address, hex)
        Classifier.invalidateCaches()
        ThreadCache.clear(this)
        loadThreads()
        showUndo {
            senderStore.setColor(thread.address, previous)
            Classifier.invalidateCaches()
            ThreadCache.clear(this)
            loadThreads()
        }
    }

    private fun changeCategory(thread: ThreadSummary, categoryId: String) {
        val previousCat = senderStore.categoryFor(thread.address)
        val previousOverride = messageCats.categoryFor(thread.messageId)

        senderStore.setCategory(thread.address, categoryId)
        messageCats.setByUser(thread.messageId, categoryId)

        // Learning loop. Only labels carrying a clear verdict train the model;
        // ambiguous categories are left alone.
        val isSpam = categoryId == Cat.SPAM
        val isHam = categoryId == Cat.OTHER ||
            categoryId == Cat.NOTIFICATION ||
            categoryId == Cat.PERSONAL
        if (isSpam || isHam) {
            SenderProfileStore(this).recordFeedback(thread.address, isSpam)
            LearnedWeights(this).record(thread.snippet, isSpam)
        }

        // Guarded domain learning: only a sender already marked repeatedly can
        // teach the blocklist, so one mis-tap cannot blacklist a real domain.
        if (isSpam) {
            // Generalise the verdict: every number running the same template
            // becomes suspect, including ones never seen before.
            CampaignStore(this).markSpam(thread.messageId)
            val profile = SenderProfileStore(this).snapshot()[thread.address]
            if (profile?.hostile == true) {
                val blocks = BlockStore(this)
                UrlIntel.extract(thread.snippet).forEach { blocks.blockDomain(it.host) }
            }
        }

        Classifier.invalidateCaches()
        ThreadCache.clear(this)
        allThreads = allThreads.map { row ->
            if (row.threadId == thread.threadId) row.copy(categoryId = categoryId) else row
        }
        applyFilter()
        loadThreads()

        showUndo {
            // Put the labels back AND take the training sample out again,
            // otherwise an undone decision would still have taught the model.
            if (isSpam || isHam) {
                SenderProfileStore(this).revertFeedback(thread.address, isSpam)
                LearnedWeights(this).revert(thread.snippet, isSpam)
            }
            senderStore.setCategory(thread.address, previousCat ?: Cat.OTHER)
            messageCats.setByUser(
                thread.messageId,
                previousOverride ?: previousCat ?: Cat.OTHER
            )
            Classifier.invalidateCaches()
            ThreadCache.clear(this)
            loadThreads()
        }
    }

    /** Five-second undo affordance shown after every change. */
    private fun showUndo(onUndo: () -> Unit) {
        Snackbar.make(binding.root, R.string.applied, 5000)
            .setAction(R.string.undo) { onUndo() }
            .show()
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------ blocked log

    private fun showBlockedLog() {
        val blocked = blockedStore.all()
        val fields = if (blocked.isEmpty()) listOf(InfoSheet.Field(
            getString(R.string.blocked_log), getString(R.string.blocked_empty), R.drawable.ic_tab_spam))
        else blocked.map { entry -> InfoSheet.Field(
            "${entry.address} · ${Dates.full(this, entry.date)}",
            "${entry.body}\n${entry.rulePattern}", R.drawable.ic_tab_spam)
        }
        InfoSheet.show(this, getString(R.string.blocked_log) + " (${blocked.size})", fields) {
                blockedStore.clear()
                Toast.makeText(this, R.string.cleared, Toast.LENGTH_SHORT).show()
            }
    }
}
