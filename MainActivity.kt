package com.sahil.launcher3d

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.camera2.CameraManager
import android.hardware.fingerprint.FingerprintManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.AlarmClock
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.text.*
import android.text.method.PasswordTransformationMethod
import android.view.*
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

private data class AppItem(
    val name: String,
    val pkg: String,
    val activityName: String,
    val icon: Drawable,
    val iconBitmap: Bitmap? = null
)

private data class ContactEntry(
    val name: String,
    val phone: String
)

class BootLauncherReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null) return
        val action = intent?.action
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            try {
                val launch = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(launch)
            } catch (_: Exception) {}
        }
    }
}

class MainActivity : Activity() {

    private lateinit var launcher: LauncherView
    private var receiversRegistered = false
    private var permissionsRequestedOnce = false

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!::launcher.isInitialized) return
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra("level", 100)
                    val scale = intent.getIntExtra("scale", 100).coerceAtLeast(1)
                    launcher.setBattery(level * 100 / scale)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    launcher.onScreenTurnedOff()
                }
            }
        }
    }

    private fun requiredRuntimePermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun requestInitialPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT < 23 || permissionsRequestedOnce) return
        val missing = requiredRuntimePermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionsRequestedOnce = true
            requestPermissions(missing.toTypedArray(), 1001)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && ::launcher.isInitialized) {
            launcher.loadApps()
            launcher.checkLockOnResume()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(5, 9, 23)
        window.navigationBarColor = Color.rgb(5, 9, 23)
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        launcher = LauncherView(this)
        setContentView(launcher)
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            registerReceiver(systemReceiver, filter)
            receiversRegistered = true
        } catch (_: Exception) {}
        requestInitialPermissionsIfNeeded()
        launcher.checkLockOnResume()
    }

    override fun onResume() {
        super.onResume()
        if (::launcher.isInitialized) {
            launcher.loadApps()
            launcher.checkLockOnResume()
        }
    }

    override fun onDestroy() {
        if (receiversRegistered) {
            try {
                unregisterReceiver(systemReceiver)
            } catch (_: Exception) {}
        }
        super.onDestroy()
    }

    inner class LauncherView(context: Context) : View(context) {
        private val prefs = context.getSharedPreferences("sahil_launcher_prefs", Context.MODE_PRIVATE)
        private val apps = mutableListOf<AppItem>()
        private val allApps = mutableListOf<AppItem>()
        private val iconCache = HashMap<String, Bitmap>()
        private val hiddenComponents = HashSet<String>()
        private var showHiddenInDrawer = false
        private var dockLocked = prefs.getBoolean("dock_locked", false)

        // Lock Screen State (NO hardcoded default credentials)
        private var lockEnabled = prefs.getBoolean("lock_enabled", false)
        private var lockLockedNow = prefs.getBoolean("lock_active_session", false)
        private var lockMethod = prefs.getString("lock_method", "PIN") ?: "PIN" // PIN, PATTERN, ABC
        private var lockPin = prefs.getString("lock_pin", "") ?: ""
        private var lockPattern = prefs.getString("lock_pattern", "") ?: ""
        private var lockWord = prefs.getString("lock_word", "") ?: ""
        private var hardwareFpEnabled = prefs.getBoolean("hw_fp_enabled", false)
        private var appFpEnrolled = prefs.getBoolean("app_fp_enrolled", false)
        private var fingerprintPos = prefs.getString("fp_pos", "CENTER") ?: "CENTER" // CENTER, SIDE
        private var lockDialog: Dialog? = null
        private var fpCancellationSignal: CancellationSignal? = null

        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
        }
        private val blue = Color.rgb(54, 194, 255)
        private val cyan = Color.rgb(112, 232, 255)
        private val greenAccent = Color.rgb(46, 204, 113)

        private var clockBrand = prefs.getString("clock_brand", "SAHIL") ?: "SAHIL"
        private var battery = 100
        private var torchOn = false
        private var position = 0f
        private var velocity = 0f
        private var dragging = false
        private var moved = false
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastTime = 0L
        private var lastTick = -1
        private var lastSound = 0L
        private var lastKeySound = 0L
        private var backgroundShader: Shader? = null
        private var glowShader: Shader? = null
        private var drawerDialog: Dialog? = null
        private var drawerAdapter: DrawerAdapter? = null

        private var lastWeatherRect = RectF()
        private var lastGearCenter = PointF()
        private var lastUserCenter = PointF()
        private val dockRectCache = RectF()

        private var longPressRunnable: Runnable? = null
        private var longPressTriggered = false

        private fun dp(value: Float) = value * density

        private val clockRunnable = object : Runnable {
            override fun run() {
                if (!isAttachedToWindow) return
                invalidate()
                postDelayed(this, 1000)
            }
        }

        init {
            isFocusable = true
            isClickable = true
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            loadHiddenComponents()
        }

        fun onScreenTurnedOff() {
            if (lockEnabled && hasConfiguredCredential()) {
                setSessionLocked(true)
            }
        }

        fun checkLockOnResume() {
            lockLockedNow = prefs.getBoolean("lock_active_session", lockLockedNow)
            if (lockEnabled && hasConfiguredCredential() && lockLockedNow && lockDialog?.isShowing != true) {
                openLockScreenPreview()
            }
        }

        private fun hasConfiguredCredential(): Boolean {
            return lockPin.isNotBlank() || lockPattern.isNotBlank() || lockWord.isNotBlank() || appFpEnrolled
        }

        private fun setSessionLocked(locked: Boolean) {
            lockLockedNow = locked
            prefs.edit().putBoolean("lock_active_session", locked).apply()
        }

        private fun loadHiddenComponents() {
            hiddenComponents.clear()
            prefs.getStringSet("hidden_apps", emptySet())?.let { hiddenComponents.addAll(it) }
        }

        private fun saveHiddenComponents() {
            prefs.edit().putStringSet("hidden_apps", hiddenComponents.toSet()).apply()
            rebuildVisibleApps()
        }

        private fun rebuildVisibleApps() {
            val oldPackage = apps.getOrNull(
                position.roundToInt().coerceIn(0, (apps.size - 1).coerceAtLeast(0))
            )?.pkg
            apps.clear()
            apps.addAll(allApps.filter { item ->
                val key = "${item.pkg}/${item.activityName}"
                showHiddenInDrawer || !hiddenComponents.contains(key)
            })
            val restored = apps.indexOfFirst { it.pkg == oldPackage }
            position = if (restored >= 0) {
                restored.toFloat()
            } else {
                position.coerceIn(0f, (apps.size - 1).coerceAtLeast(0).toFloat())
            }
            drawerAdapter?.notifyDataSetChanged()
            invalidate()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            removeCallbacks(clockRunnable)
            post(clockRunnable)
        }

        override fun onDetachedFromWindow() {
            cancelLongPressDock()
            removeCallbacks(clockRunnable)
            stopFingerprintListener()
            drawerDialog?.dismiss()
            super.onDetachedFromWindow()
        }

        fun setBattery(value: Int) {
            battery = value.coerceIn(0, 100)
            invalidate()
        }

        private fun drawableToBitmap(drawable: Drawable, pxSize: Int): Bitmap? {
            if (pxSize <= 0) return null
            return try {
                val safeDrawable = drawable.mutate()
                if (safeDrawable is BitmapDrawable && safeDrawable.bitmap != null && !safeDrawable.bitmap.isRecycled) {
                    val bmp = safeDrawable.bitmap
                    if (bmp.width == pxSize && bmp.height == pxSize) {
                        bmp.copy(Bitmap.Config.ARGB_8888, false)
                    } else {
                        Bitmap.createScaledBitmap(bmp, pxSize, pxSize, true)
                    }
                } else {
                    val bitmap = Bitmap.createBitmap(pxSize, pxSize, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bitmap)
                    safeDrawable.setBounds(0, 0, pxSize, pxSize)
                    safeDrawable.draw(canvas)
                    bitmap
                }
            } catch (_: Exception) {
                null
            }
        }

        fun loadApps() {
            val found = mutableListOf<AppItem>()
            val seenComponents = HashSet<String>()
            val iconPx = dp(64f).roundToInt().coerceAtLeast(48)
            val query = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
            try {
                @Suppress("DEPRECATION")
                val results = packageManager.queryIntentActivities(query, 0)
                for (info in results) {
                    val activityInfo = info.activityInfo ?: continue
                    val pkg = activityInfo.packageName ?: continue
                    if (pkg == this@MainActivity.packageName) continue
                    val compKey = "$pkg/${activityInfo.name}"
                    if (!seenComponents.add(compKey)) continue
                    try {
                        val label = info.loadLabel(packageManager).toString()
                        val icon = info.loadIcon(packageManager)
                        val cachedBmp = iconCache[compKey] ?: drawableToBitmap(icon, iconPx)?.also {
                            iconCache[compKey] = it
                        }
                        found.add(
                            AppItem(
                                name = label,
                                pkg = pkg,
                                activityName = activityInfo.name,
                                icon = icon,
                                iconBitmap = cachedBmp
                            )
                        )
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}

            allApps.clear()
            allApps.addAll(found.sortedBy { it.name.lowercase(Locale.getDefault()) })
            rebuildVisibleApps()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            backgroundShader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(
                    Color.rgb(4, 8, 23),
                    Color.rgb(12, 27, 57),
                    Color.rgb(5, 8, 22)
                ),
                floatArrayOf(0f, .52f, 1f),
                Shader.TileMode.CLAMP
            )
            glowShader = RadialGradient(
                w / 2f, h * .53f, w * .66f,
                intArrayOf(
                    Color.argb(78, 0, 145, 255),
                    Color.argb(18, 45, 100, 210),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, .55f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        private fun label(
            c: Canvas,
            value: String,
            x: Float,
            y: Float,
            size: Float,
            color: Int = Color.WHITE,
            bold: Boolean = false
        ) {
            txt.textSize = dp(size)
            txt.color = color
            txt.typeface = Typeface.create(
                "sans-serif",
                if (bold) Typeface.BOLD else Typeface.NORMAL
            )
            txt.textAlign = Paint.Align.CENTER
            c.drawText(value, x, y, txt)
        }

        private fun glass(c: Canvas, rect: RectF, radius: Float, alpha: Int = 48) {
            fill.style = Paint.Style.FILL
            fill.color = Color.argb(alpha, 190, 220, 255)
            c.drawRoundRect(rect, radius, radius, fill)
            stroke.color = Color.argb(105, 205, 230, 255)
            stroke.strokeWidth = dp(1f)
            c.drawRoundRect(rect, radius, radius, stroke)
        }

        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            c.drawColor(Color.rgb(5, 9, 23))
            paint.shader = backgroundShader
            c.drawRect(0f, 0f, w, h, paint)
            paint.shader = null

            if (glowShader != null) {
                paint.shader = glowShader
                c.drawRect(0f, 0f, w, h, paint)
                paint.shader = null
            }

            drawTopWidget(c, w, h)
            drawCarousel(c, w, h)
            drawSearch(c, w, h)
            drawDock(c, w, h)

            label(c, "SWIPE UP FOR ALL APPS", w / 2f, h - dp(10f), 9f, Color.LTGRAY)

            if (!dragging && abs(velocity) > .025f && apps.isNotEmpty()) {
                position = (position + velocity * .016f).coerceIn(
                    0f,
                    (apps.size - 1).coerceAtLeast(0).toFloat()
                )
                velocity *= exp(-4.2f * .016f)
                checkTick()
                postInvalidateOnAnimation()
            } else if (!dragging) {
                velocity = 0f
            }
        }

        private fun drawTopWidget(c: Canvas, w: Float, h: Float) {
            val top = max(dp(18f), h * .02f)
            val box = RectF(
                dp(18f),
                top,
                w - dp(18f),
                min(h * .25f, top + dp(178f))
            )
            glass(c, box, dp(24f), 52)

            val cx = box.left + dp(88f)
            val cy = box.centerY()
            val radius = min(dp(70f), (box.height() - dp(18f)) / 2f)

            fill.color = Color.BLACK
            c.drawCircle(cx, cy, radius + dp(7f), fill)
            fill.color = Color.rgb(34, 38, 48)
            c.drawCircle(cx, cy, radius + dp(5f), fill)
            stroke.color = Color.rgb(105, 112, 128)
            stroke.strokeWidth = dp(2f)
            c.drawCircle(cx, cy, radius + dp(5f), stroke)
            fill.color = Color.BLACK
            c.drawCircle(cx, cy, radius, fill)

            for (i in 0 until 60) {
                val angle = Math.toRadians(i * 6.0 - 90.0)
                val major = i % 5 == 0
                val outer = radius - dp(4f)
                val inner = outer - if (major) dp(10f) else dp(5f)
                stroke.color = if (major) Color.WHITE else Color.LTGRAY
                stroke.strokeWidth = if (major) dp(2.6f) else dp(1.2f)
                c.drawLine(
                    cx + cos(angle).toFloat() * inner,
                    cy + sin(angle).toFloat() * inner,
                    cx + cos(angle).toFloat() * outer,
                    cy + sin(angle).toFloat() * outer,
                    stroke
                )
            }

            for (n in 1..12) {
                val angle = Math.toRadians(n * 30.0 - 90.0)
                val nr = radius - dp(22f)
                label(
                    c,
                    n.toString(),
                    cx + cos(angle).toFloat() * nr,
                    cy + sin(angle).toFloat() * nr + dp(5f),
                    15f,
                    Color.WHITE,
                    true
                )
            }

            val now = Calendar.getInstance()
            val hour = now.get(Calendar.HOUR).toDouble() + now.get(Calendar.MINUTE) / 60.0
            val minute = now.get(Calendar.MINUTE).toDouble() + now.get(Calendar.SECOND) / 60.0
            val second = now.get(Calendar.SECOND).toDouble()

            fun hand(angle: Double, length: Float, width: Float, color: Int) {
                val a = Math.toRadians(angle - 90.0)
                stroke.color = color
                stroke.strokeWidth = width
                stroke.strokeCap = Paint.Cap.ROUND
                c.drawLine(
                    cx,
                    cy,
                    cx + cos(a).toFloat() * length,
                    cy + sin(a).toFloat() * length,
                    stroke
                )
                stroke.strokeCap = Paint.Cap.BUTT
            }

            hand(hour * 30.0, radius * .48f, dp(5f), Color.WHITE)
            hand(minute * 6.0, radius * .70f, dp(3.5f), Color.WHITE)
            hand(second * 6.0, radius * .78f, dp(1.6f), Color.RED)

            fill.color = Color.RED
            c.drawCircle(cx, cy, dp(4.5f), fill)

            if (clockBrand.isNotBlank()) {
                val brand = RectF(cx - dp(25f), cy - dp(10f), cx + dp(25f), cy + dp(10f))
                fill.color = Color.BLACK
                c.drawRoundRect(brand, dp(4f), dp(4f), fill)
                label(c, clockBrand, cx, cy + dp(4f), 9f, Color.WHITE, true)
            }

            val infoX = box.left + dp(178f)
            val date = Date()
            label(
                c,
                SimpleDateFormat("EEE", Locale.getDefault()).format(date).uppercase(),
                infoX,
                box.top + dp(48f),
                11f,
                Color.LTGRAY,
                true
            )
            label(
                c,
                SimpleDateFormat("dd", Locale.getDefault()).format(date),
                infoX,
                box.top + dp(76f),
                25f,
                Color.WHITE,
                true
            )
            label(
                c,
                SimpleDateFormat("MMM", Locale.getDefault()).format(date).uppercase(),
                infoX,
                box.top + dp(92f),
                10f,
                Color.LTGRAY,
                true
            )

            val bx = box.right - dp(40f)
            val by = box.top + dp(47f)
            val br = dp(18f)
            stroke.strokeWidth = dp(4f)
            stroke.color = Color.argb(65, 255, 255, 255)
            c.drawCircle(bx, by, br, stroke)
            stroke.color = if (battery <= 20) {
                Color.rgb(255, 85, 85)
            } else {
                Color.rgb(55, 225, 155)
            }
            c.drawArc(
                RectF(bx - br, by - br, bx + br, by + br),
                -90f,
                battery * 3.6f,
                false,
                stroke
            )
            stroke.color = Color.WHITE
            stroke.strokeWidth = dp(2f)
            val batteryRect = RectF(bx - dp(5f), by - dp(8f), bx + dp(5f), by + dp(8f))
            c.drawRoundRect(batteryRect, dp(2f), dp(2f), stroke)
            c.drawLine(bx - dp(2f), by - dp(10f), bx + dp(2f), by - dp(10f), stroke)
            label(c, "$battery%", bx - dp(43f), by + dp(5f), 12f, Color.WHITE, true)

            val gearX = box.right - dp(92f)
            val userX = box.right - dp(38f)
            val actionY = box.bottom - dp(25f)
            lastGearCenter.set(gearX, actionY)
            lastUserCenter.set(userX, actionY)

            val weather = RectF(
                box.left + dp(155f),
                box.bottom - dp(42f),
                gearX - dp(24f),
                box.bottom - dp(10f)
            )
            lastWeatherRect.set(weather)

            if (weather.width() > dp(55f)) {
                glass(c, weather, dp(10f), 35)
                label(
                    c,
                    "☀",
                    weather.left + dp(15f),
                    weather.centerY() + dp(6f),
                    17f,
                    Color.rgb(255, 195, 55),
                    true
                )
                label(
                    c,
                    "WEATHER",
                    weather.left + dp(48f),
                    weather.centerY() + dp(1f),
                    8f,
                    Color.WHITE,
                    true
                )
                label(
                    c,
                    "Offline",
                    weather.left + dp(48f),
                    weather.centerY() + dp(12f),
                    7f,
                    Color.LTGRAY
                )
            }

            drawGear(c, gearX, actionY)
            drawUser(c, userX, actionY)
        }

        private fun drawGear(c: Canvas, x: Float, y: Float) {
            fill.color = Color.argb(35, 100, 170, 255)
            c.drawCircle(x, y, dp(18f), fill)
            stroke.color = Color.rgb(190, 215, 240)
            stroke.strokeWidth = dp(2.4f)
            c.drawCircle(x, y, dp(8f), stroke)
            c.drawCircle(x, y, dp(3f), stroke)
            for (i in 0 until 8) {
                val a = Math.toRadians(i * 45.0)
                c.drawLine(
                    x + cos(a).toFloat() * dp(10f),
                    y + sin(a).toFloat() * dp(10f),
                    x + cos(a).toFloat() * dp(14f),
                    y + sin(a).toFloat() * dp(14f),
                    stroke
                )
            }
        }

        private fun drawUser(c: Canvas, x: Float, y: Float) {
            fill.color = Color.argb(35, 100, 170, 255)
            c.drawCircle(x, y, dp(18f), fill)
            fill.color = Color.rgb(205, 225, 245)
            c.drawCircle(x, y - dp(5f), dp(5f), fill)
            c.drawOval(
                RectF(x - dp(9f), y + dp(1f), x + dp(9f), y + dp(12f)),
                fill
            )
        }

        private fun drawCarousel(c: Canvas, w: Float, h: Float) {
            val cx = w / 2f
            val cy = h * .515f
            val radius = w * .47f
            val orbit = RectF(
                cx - radius * .73f,
                cy + dp(35f),
                cx + radius * .73f,
                cy + dp(112f)
            )
            stroke.color = Color.argb(90, 60, 190, 255)
            stroke.strokeWidth = dp(1.4f)
            c.drawOval(orbit, stroke)
            fill.color = cyan
            c.drawCircle(orbit.left + dp(35f), orbit.centerY() + dp(22f), dp(3f), fill)
            c.drawCircle(orbit.right - dp(35f), orbit.centerY() + dp(22f), dp(3f), fill)

            if (apps.isEmpty()) {
                label(c, "NO APPS FOUND", cx, cy, 16f, Color.WHITE, true)
                return
            }

            val base = floor(position).toInt()
            val fraction = position - base
            c.save()
            c.clipRect(0f, cy - dp(95f), w, cy + dp(110f))

            for (offset in -5..5) {
                val distance = offset - fraction
                val index = base + offset
                if (index !in apps.indices) continue

                val angle = distance * .48f
                val x = cx + sin(angle) * radius
                val y = cy + (1f - cos(angle)) * dp(72f)
                val scale = (1f - abs(distance) * .145f).coerceAtLeast(.28f)
                val size = dp(69f) * scale
                val alpha = (255f - abs(distance) * 43f).toInt().coerceIn(65, 255)

                c.save()
                c.translate(x, y)
                c.rotate(-distance * 18f)

                fill.color = Color.argb(alpha / 5, 90, 170, 245)
                val rect = RectF(-size / 2, -size / 2, size / 2, size / 2)
                c.drawRoundRect(rect, dp(16f), dp(16f), fill)

                stroke.color = Color.argb(alpha / 2, 180, 220, 255)
                stroke.strokeWidth = dp(1f)
                c.drawRoundRect(rect, dp(16f), dp(16f), stroke)

                val inset = size * .12f
                val dst = RectF(
                    -size / 2 + inset,
                    -size / 2 + inset,
                    size / 2 - inset,
                    size / 2 - inset
                )
                val bmp = apps[index].iconBitmap
                if (bmp != null && !bmp.isRecycled) {
                    paint.alpha = alpha
                    c.drawBitmap(bmp, null, dst, paint)
                    paint.alpha = 255
                } else {
                    val icon = apps[index].icon
                    val oldAlpha = icon.alpha
                    icon.alpha = alpha
                    icon.setBounds(
                        dst.left.toInt(),
                        dst.top.toInt(),
                        dst.right.toInt(),
                        dst.bottom.toInt()
                    )
                    icon.draw(c)
                    icon.alpha = oldAlpha
                }

                if (abs(distance) < .45f) {
                    stroke.color = blue
                    stroke.strokeWidth = dp(2f)
                    val border = RectF(
                        -size / 2 - dp(4f),
                        -size / 2 - dp(4f),
                        size / 2 + dp(4f),
                        size / 2 + dp(4f)
                    )
                    c.drawRoundRect(border, dp(20f), dp(20f), stroke)
                }
                c.restore()
            }
            c.restore()

            val active = position.roundToInt().coerceIn(apps.indices)
            label(
                c,
                apps[active].name.uppercase(Locale.getDefault()),
                cx,
                cy + dp(117f),
                16f,
                Color.WHITE,
                true
            )
            label(c, "TAP TO OPEN • SWIPE TO EXPLORE", cx, cy + dp(137f), 9f, blue)
        }

        private fun drawSearch(c: Canvas, w: Float, h: Float) {
            val rect = RectF(dp(22f), h * .785f, w - dp(22f), h * .845f)
            fill.color = Color.argb(60, 190, 220, 255)
            c.drawRoundRect(rect, dp(24f), dp(24f), fill)
            stroke.color = Color.argb(115, 205, 230, 255)
            stroke.strokeWidth = dp(1f)
            c.drawRoundRect(rect, dp(24f), dp(24f), stroke)

            val iconX = rect.left + dp(25f)
            val iconY = rect.centerY()
            stroke.color = Color.WHITE
            stroke.strokeWidth = dp(2.5f)
            stroke.strokeCap = Paint.Cap.ROUND
            c.drawCircle(iconX - dp(2f), iconY - dp(2f), dp(7f), stroke)
            c.drawLine(iconX + dp(3f), iconY + dp(3f), iconX + dp(9f), iconY + dp(9f), stroke)
            stroke.strokeCap = Paint.Cap.BUTT

            txt.textAlign = Paint.Align.LEFT
            txt.textSize = dp(13f)
            txt.color = Color.rgb(225, 235, 248)
            txt.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            c.drawText("Search apps...", rect.left + dp(48f), rect.centerY() + dp(5f), txt)

            fill.color = blue
            c.drawCircle(rect.right - dp(25f), rect.centerY(), dp(4f), fill)
            txt.textAlign = Paint.Align.CENTER
        }

        private fun appByPackage(pkg: String): AppItem? {
            return apps.firstOrNull { it.pkg.equals(pkg, ignoreCase = true) }
        }

        private fun customDockItem(slot: Int): AppItem? {
            val pkg = prefs.getString("dock_pkg_$slot", null) ?: return null
            val act = prefs.getString("dock_act_$slot", null)
            return apps.firstOrNull { app ->
                app.pkg == pkg && (act == null || app.activityName == act)
            } ?: apps.firstOrNull { it.pkg == pkg }
        }

        private fun saveDockSlot(slot: Int, item: AppItem?) {
            prefs.edit().apply {
                if (item == null) {
                    remove("dock_pkg_$slot")
                    remove("dock_act_$slot")
                } else {
                    putString("dock_pkg_$slot", item.pkg)
                    putString("dock_act_$slot", item.activityName)
                }
                apply()
            }
            invalidate()
        }

        private fun dockSlotAt(x: Float, y: Float): Int {
            val h = height.toFloat()
            val w = width.toFloat()
            dockRectCache.set(dp(18f), h - dp(105f), w - dp(18f), h - dp(42f))
            if (!dockRectCache.contains(x, y)) return -1
            return ((x - dockRectCache.left) / (dockRectCache.width() / 4f)).toInt().coerceIn(0, 3)
        }

        private fun dockItems(): List<AppItem?> {
            val defaults = listOf(
                null,
                listOf(
                    "com.google.android.apps.messaging",
                    "com.android.mms",
                    "com.samsung.android.messaging",
                    "com.miui.mms"
                ).firstNotNullOfOrNull { appByPackage(it) }
                    ?: findDockApp(listOf("messages", "messaging", "sms", "chat")),
                listOf(
                    "com.android.chrome",
                    "org.mozilla.firefox",
                    "com.microsoft.emmx",
                    "com.sec.android.app.sbrowser",
                    "com.opera.browser",
                    "com.brave.browser",
                    "com.UCMobile.intl"
                ).firstNotNullOfOrNull { appByPackage(it) }
                    ?: findDockApp(listOf("chrome", "browser", "internet", "web")),
                listOf(
                    "com.google.android.GoogleCamera",
                    "com.android.camera2",
                    "com.android.camera",
                    "com.samsung.android.camera",
                    "com.oppo.camera",
                    "com.oplus.camera"
                ).firstNotNullOfOrNull { appByPackage(it) }
                    ?: findDockApp(listOf("camera"))
            )
            return (0..3).map { slot -> customDockItem(slot) ?: defaults[slot] }
        }

        private fun findDockApp(hints: List<String>): AppItem? {
            return apps.firstOrNull { app ->
                hints.any { app.name.contains(it, true) || app.pkg.contains(it, true) }
            }
        }

        private fun drawDock(c: Canvas, w: Float, h: Float) {
            val dock = RectF(dp(18f), h - dp(105f), w - dp(18f), h - dp(42f))
            dockRectCache.set(dock)
            glass(c, dock, dp(21f), 55)

            val items = dockItems()
            val fallbackBg = listOf(
                Color.rgb(34, 197, 94),
                Color.rgb(59, 130, 246),
                Color.rgb(30, 41, 59),
                Color.rgb(51, 65, 85)
            )
            val fallbackGlyph = listOf("☎", "✉", "◎", "▣")

            for (i in 0..3) {
                val x = dock.left + dock.width() * (i + .5f) / 4f
                val cy = dock.centerY()
                val tileSize = dp(42f)
                val radius = dp(13f)
                val tileRect = RectF(
                    x - tileSize / 2f,
                    cy - tileSize / 2f,
                    x + tileSize / 2f,
                    cy + tileSize / 2f
                )

                val item = items[i]
                if (item != null) {
                    fill.color = Color.argb(40, 255, 255, 255)
                    c.drawRoundRect(tileRect, radius, radius, fill)

                    val pad = dp(2f)
                    val dst = RectF(
                        tileRect.left + pad,
                        tileRect.top + pad,
                        tileRect.right - pad,
                        tileRect.bottom - pad
                    )
                    val bmp = item.iconBitmap
                    if (bmp != null && !bmp.isRecycled) {
                        c.drawBitmap(bmp, null, dst, paint)
                    } else {
                        val oldAlpha = item.icon.alpha
                        item.icon.alpha = 255
                        item.icon.setBounds(
                            dst.left.toInt(),
                            dst.top.toInt(),
                            dst.right.toInt(),
                            dst.bottom.toInt()
                        )
                        item.icon.draw(c)
                        item.icon.alpha = oldAlpha
                    }
                } else {
                    fill.color = fallbackBg[i]
                    c.drawRoundRect(tileRect, radius, radius, fill)
                    label(c, fallbackGlyph[i], x, cy + dp(7f), 20f, Color.WHITE, true)
                }
            }
        }

        private fun showDockSlotOptions(slot: Int) {
            if (dockLocked) {
                Toast.makeText(context, "Dock is locked (unlock in Launcher Options)", Toast.LENGTH_SHORT).show()
                return
            }
            val current = dockItems().getOrNull(slot)
            val options = mutableListOf("Change / Replace App", "Reset Slot to Default")
            if (current != null) options.add("App Info (${current.name})")

            AlertDialog.Builder(this@MainActivity)
                .setTitle("Dock Slot ${slot + 1}")
                .setItems(options.toTypedArray()) { _, which ->
                    when (which) {
                        0 -> {
                            if (apps.isEmpty()) {
                                Toast.makeText(context, "No apps available", Toast.LENGTH_SHORT).show()
                                return@setItems
                            }
                            val names = apps.map { it.name }.toTypedArray()
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("Choose App")
                                .setItems(names) { _, idx ->
                                    saveDockSlot(slot, apps[idx])
                                }
                                .show()
                        }
                        1 -> saveDockSlot(slot, null)
                        2 -> current?.let {
                            try {
                                startActivity(
                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                        data = Uri.parse("package:${it.pkg}")
                                    }
                                )
                            } catch (_: Exception) {}
                        }
                    }
                }
                .show()
        }

        private fun scheduleLongPressDock(slot: Int) {
            cancelLongPressDock()
            val runnable = Runnable {
                longPressTriggered = true
                moved = true
                velocity = 0f
                showDockSlotOptions(slot)
            }
            longPressRunnable = runnable
            postDelayed(runnable, 500L)
        }

        private fun cancelLongPressDock() {
            longPressRunnable?.let { removeCallbacks(it) }
            longPressRunnable = null
        }

        private fun playTick() {
            val now = System.currentTimeMillis()
            if (now - lastSound < 65) return
            lastSound = now
            Thread {
                var track: AudioTrack? = null
                try {
                    val rate = 22050
                    val count = 1500
                    val samples = ShortArray(count)
                    for (i in 0 until count) {
                        val t = i.toDouble() / rate
                        val decay = exp(-t * 95.0)
                        val body = sin(2.0 * Math.PI * 1850.0 * t) * .58 +
                            sin(2.0 * Math.PI * 3100.0 * t) * .22
                        samples[i] = ((body * decay * 5200).toInt())
                            .coerceIn(-32768, 32767)
                            .toShort()
                    }
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(rate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(samples.size * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    track.write(samples, 0, samples.size)
                    track.setVolume(.42f)
                    track.play()
                    Thread.sleep(95)
                } catch (_: Exception) {
                } finally {
                    try { track?.release() } catch (_: Exception) {}
                }
            }.start()
        }

        private fun playKeypadTick(key: String) {
            val now = System.currentTimeMillis()
            if (now - lastKeySound < 28) return
            lastKeySound = now
            val freq = when (key) {
                "1", "2", "3" -> 1250.0
                "4", "5", "6" -> 1150.0
                "7", "8", "9" -> 1050.0
                "*", "0", "#" -> 960.0
                else -> 1100.0
            }
            Thread {
                var track: AudioTrack? = null
                try {
                    val rate = 44100
                    val durationMs = 14
                    val count = (rate * durationMs) / 1000
                    val samples = ShortArray(count)
                    for (i in 0 until count) {
                        val t = i.toDouble() / rate
                        val env = exp(-t * 420.0)
                        val pop = sin(2.0 * Math.PI * (freq * 1.9) * t) * exp(-t * 680.0) * 0.55
                        val tap = sin(2.0 * Math.PI * freq * t) * env * 0.45
                        samples[i] = (((pop + tap) * 9500.0))
                            .toInt()
                            .coerceIn(-32768, 32767)
                            .toShort()
                    }
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(rate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(samples.size * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    track.write(samples, 0, samples.size)
                    track.setVolume(.52f)
                    track.play()
                    Thread.sleep(durationMs.toLong() + 8)
                } catch (_: Exception) {
                } finally {
                    try { track?.release() } catch (_: Exception) {}
                }
            }.start()
        }

        private fun checkTick() {
            if (apps.isEmpty()) return
            val current = position.roundToInt().coerceIn(apps.indices)
            if (current != lastTick) {
                lastTick = current
                playTick()
            }
        }

        private fun openApp(item: AppItem) {
            try {
                val launch = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setClassName(item.pkg, item.activityName)
                }
                startActivity(launch)
            } catch (_: Exception) {
                Toast.makeText(context, "Could not open ${item.name}", Toast.LENGTH_SHORT).show()
            }
        }

        private fun showAppOptions(item: AppItem) {
            val compKey = "${item.pkg}/${item.activityName}"
            val isHidden = hiddenComponents.contains(compKey)

            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18f).toInt(), dp(16f).toInt(), dp(18f).toInt(), dp(14f).toInt())
                background = roundedBackground(Color.rgb(14, 24, 44), dp(22f))
            }
            val title = TextView(this@MainActivity).apply {
                text = item.name
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
            val dialog = AlertDialog.Builder(this@MainActivity).setView(root).create()

            fun optBtn(label: String, color: Int, onClick: () -> Unit): Button {
                return Button(this@MainActivity).apply {
                    text = label
                    setTextColor(color)
                    background = roundedBackground(Color.rgb(24, 38, 64), dp(14f))
                    setOnClickListener {
                        dialog.dismiss()
                        onClick()
                    }
                }
            }

            root.addView(title)
            root.addView(optBtn("Open", Color.WHITE) { openApp(item) }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(12f).toInt() })
            root.addView(optBtn(if (isHidden) "Unhide App" else "Hide App", cyan) {
                if (isHidden) hiddenComponents.remove(compKey) else hiddenComponents.add(compKey)
                saveHiddenComponents()
            }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(8f).toInt() })
            root.addView(optBtn("App Info", blue) {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply { data = Uri.parse("package:${item.pkg}") })
                } catch (_: Exception) {}
            }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(8f).toInt() })
            root.addView(optBtn("Uninstall", Color.rgb(255, 110, 110)) {
                try {
                    startActivity(Intent(Intent.ACTION_DELETE).apply { data = Uri.parse("package:${item.pkg}") })
                } catch (_: Exception) {}
            }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(8f).toInt() })

            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        }

        private fun openCarouselAt(x: Float, y: Float): Boolean {
            if (apps.isEmpty()) return false
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h * .515f
            val radius = w * .47f
            val base = floor(position).toInt()
            val fraction = position - base
            var best = -1
            var bestDistance = Float.MAX_VALUE

            for (offset in -5..5) {
                val index = base + offset
                if (index !in apps.indices) continue
                val d = offset - fraction
                val angle = d * .48f
                val ix = cx + sin(angle) * radius
                val iy = cy + (1f - cos(angle)) * dp(72f)
                val r = dp(37f) * (1f - abs(d) * .145f).coerceAtLeast(.28f) + dp(9f)
                val distance = hypot(x - ix, y - iy)
                if (distance < r && distance < bestDistance) {
                    best = index
                    bestDistance = distance
                }
            }

            if (best >= 0) {
                openApp(apps[best])
                return true
            }
            return false
        }

        private fun openDockAt(x: Float, y: Float): Boolean {
            val slot = dockSlotAt(x, y)
            if (slot < 0) return false
            val item = dockItems()[slot]
            if (item != null) {
                openApp(item)
            } else {
                when (slot) {
                    0 -> openQuickCall()
                    1 -> try { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING)) } catch (_: Exception) {}
                    2 -> try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))) } catch (_: Exception) {}
                    3 -> try { startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)) } catch (_: Exception) {}
                }
            }
            return true
        }

        private fun roundedBackground(
            color: Int,
            radius: Float,
            strokeColor: Int = Color.argb(85, 165, 215, 255)
        ): GradientDrawable {
            return GradientDrawable().apply {
                setColor(color)
                cornerRadius = radius
                setStroke(dp(1f).toInt(), strokeColor)
            }
        }

        private fun key3DBackground(
            topColor: Int,
            shadowColor: Int,
            radius: Float,
            strokeColor: Int = Color.argb(150, 210, 238, 255)
        ): StateListDrawable {
            val depth = dp(5f).toInt().coerceAtLeast(3)
            val normalShadow = GradientDrawable().apply { setColor(shadowColor); cornerRadius = radius }
            val normalFace = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(255, (Color.red(topColor) * 1.12f).toInt().coerceAtMost(255), (Color.green(topColor) * 1.12f).toInt().coerceAtMost(255), (Color.blue(topColor) * 1.12f).toInt().coerceAtMost(255)),
                    Color.argb(245, (Color.red(topColor) * 0.78f).toInt(), (Color.green(topColor) * 0.78f).toInt(), (Color.blue(topColor) * 0.78f).toInt())
                )
            ).apply { cornerRadius = radius; setStroke(dp(1.2f).toInt(), strokeColor) }
            val normalLayer = LayerDrawable(arrayOf(normalShadow, normalFace)).apply { setLayerInset(1, 0, 0, 0, depth) }

            val pressedFace = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(255, (Color.red(topColor) * 0.85f).toInt(), (Color.green(topColor) * 0.85f).toInt(), (Color.blue(topColor) * 0.85f).toInt()),
                    Color.argb(255, (Color.red(topColor) * 0.68f).toInt(), (Color.green(topColor) * 0.68f).toInt(), (Color.blue(topColor) * 0.68f).toInt())
                )
            ).apply { cornerRadius = radius; setStroke(dp(1.4f).toInt(), cyan) }
            val pressedLayer = LayerDrawable(arrayOf(normalShadow, pressedFace)).apply { setLayerInset(1, 0, depth - 1, 0, 1) }

            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressedLayer)
                addState(intArrayOf(), normalLayer)
            }
        }

        private fun attach3DTouchEffect(view: View) {
            view.isHapticFeedbackEnabled = true
            view.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        v.animate().cancel()
                        v.animate().scaleX(0.88f).scaleY(0.88f).translationY(dp(4.5f)).setDuration(55).start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().cancel()
                        v.animate().scaleX(1f).scaleY(1f).translationY(0f)
                            .setInterpolator(OvershootInterpolator(2.2f)).setDuration(190).start()
                    }
                }
                false
            }
        }

        private fun toggleTorch() {
            try {
                val cam = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
                val cameraId = cam.cameraIdList.firstOrNull() ?: return
                val next = !torchOn
                cam.setTorchMode(cameraId, next)
                torchOn = next
            } catch (_: Exception) {
                Toast.makeText(context, "Flashlight unavailable", Toast.LENGTH_SHORT).show()
            }
        }

        private fun tryDirectWifiToggle(): Boolean {
            if (Build.VERSION.SDK_INT >= 29) return false
            return try {
                @Suppress("DEPRECATION")
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
                @Suppress("DEPRECATION")
                wm.isWifiEnabled = !wm.isWifiEnabled
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun safeStartSetting(vararg actions: String) {
            for (action in actions) {
                try {
                    startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return
                } catch (_: Exception) {}
            }
            openSettings()
        }

        private fun stopFingerprintListener() {
            try { fpCancellationSignal?.cancel() } catch (_: Exception) {}
            fpCancellationSignal = null
        }

        private fun startHardwareFingerprintIfAvailable(onSuccess: () -> Unit) {
            if (!hardwareFpEnabled || Build.VERSION.SDK_INT < 23) return
            try {
                @Suppress("DEPRECATION")
                val fm = context.getSystemService(FingerprintManager::class.java) ?: return
                @Suppress("DEPRECATION")
                if (!fm.isHardwareDetected || !fm.hasEnrolledFingerprints()) return
                stopFingerprintListener()
                val signal = CancellationSignal()
                fpCancellationSignal = signal
                @Suppress("DEPRECATION")
                fm.authenticate(null, signal, 0, object : FingerprintManager.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: FingerprintManager.AuthenticationResult?) {
                        onSuccess()
                    }
                }, null)
            } catch (_: Exception) {}
        }

        private fun openFingerprintEnrollDialog(onEnrolled: (Boolean) -> Unit) {
            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(20f).toInt(), dp(20f).toInt(), dp(20f).toInt(), dp(18f).toInt())
                background = roundedBackground(Color.rgb(14, 24, 44), dp(22f), cyan)
            }
            val dialog = AlertDialog.Builder(this@MainActivity).setView(root).create()
            val sensorView = createFingerprintEffectView {
                appFpEnrolled = true
                prefs.edit().putBoolean("app_fp_enrolled", true).apply()
                Toast.makeText(context, "Fingerprint saved (1 tap)", Toast.LENGTH_SHORT).show()
                onEnrolled(true)
                dialog.dismiss()
            }
            root.addView(TextView(this@MainActivity).apply {
                text = "CHANGE FINGERPRINT"; textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
            })
            root.addView(TextView(this@MainActivity).apply {
                text = "Tap once to save/replace fingerprint"; textSize = 13f; setTextColor(cyan); gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f).toInt() })
            root.addView(sensorView, LinearLayout.LayoutParams(dp(124f).toInt(), dp(124f).toInt()).apply { topMargin = dp(12f).toInt() })
            root.addView(Button(this@MainActivity).apply {
                text = "CANCEL"; setTextColor(Color.LTGRAY); setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { dialog.dismiss() }
            })
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        }

        private fun openPatternDrawDialog(initialPattern: String, onSaved: (String) -> Unit) {
            var draft = initialPattern
            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(18f).toInt(), dp(18f).toInt(), dp(18f).toInt(), dp(16f).toInt())
                background = roundedBackground(Color.rgb(14, 24, 44), dp(22f), cyan)
            }
            val hintTv = TextView(this@MainActivity).apply {
                text = if (draft.isBlank()) "Connect at least 3 dots" else "Pattern set (${draft.split("-").size} dots)"
                textSize = 13f; setTextColor(cyan); gravity = Gravity.CENTER
            }
            val padView = createPatternView { drawn ->
                draft = drawn
                hintTv.text = "Pattern captured (${drawn.split("-").size} dots) — tap Save"
                hintTv.setTextColor(greenAccent)
            }
            val dialog = AlertDialog.Builder(this@MainActivity).setView(root).create()
            val btnRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(Button(this@MainActivity).apply {
                text = "CLEAR"; setTextColor(Color.LTGRAY); background = roundedBackground(Color.rgb(28, 42, 66), dp(12f))
                setOnClickListener { draft = ""; hintTv.text = "Connect at least 3 dots"; hintTv.setTextColor(cyan) }
            }, LinearLayout.LayoutParams(0, dp(42f).toInt(), 1f).apply { rightMargin = dp(8f).toInt() })
            btnRow.addView(Button(this@MainActivity).apply {
                text = "SAVE"; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
                background = key3DBackground(Color.rgb(30, 118, 198), Color.rgb(8, 24, 42), dp(12f))
                setOnClickListener {
                    if (draft.split("-").filter { it.isNotBlank() }.size < 3) {
                        Toast.makeText(context, "Draw at least 3 dots first", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    onSaved(draft)
                    dialog.dismiss()
                }
            }, LinearLayout.LayoutParams(0, dp(42f).toInt(), 1f))
            root.addView(TextView(this@MainActivity).apply { text = "CHANGE PATTERN"; textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER })
            root.addView(hintTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f).toInt() })
            root.addView(padView, LinearLayout.LayoutParams(dp(250f).toInt(), dp(250f).toInt()).apply { topMargin = dp(10f).toInt() })
            root.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f).toInt() })
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        }

        private fun openChangePasswordDialog(onSaved: (String) -> Unit) {
            val input = EditText(this@MainActivity).apply {
                setText(lockWord); hint = "Enter new Password / ABC code"
                setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
                background = roundedBackground(Color.rgb(26, 40, 66), dp(12f))
                setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(12f).toInt())
            }
            AlertDialog.Builder(this@MainActivity).setTitle("CHANGE PASSWORD").setView(input)
                .setPositiveButton("SAVE") { _, _ ->
                    val next = input.text.toString().trim()
                    lockWord = next; prefs.edit().putString("lock_word", next).apply()
                    onSaved(next); Toast.makeText(context, "Password updated", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("CANCEL", null).show()
        }

        private fun createPatternView(onPatternDone: (String) -> Unit): View {
            return object : View(this@MainActivity) {
                private val dots = Array(9) { PointF() }
                private val selected = mutableListOf<Int>()
                private var currentTouch = PointF()
                private var draggingPattern = false
                private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = dp(5f)
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                    color = cyan
                }
                private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = dp(2.5f)
                }
                private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

                override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                    super.onSizeChanged(w, h, oldw, oldh)
                    val span = min(w, h) * 0.72f
                    val startX = (w - span) / 2f
                    val startY = (h - span) / 2f
                    for (r in 0..2) {
                        for (c in 0..2) {
                            dots[r * 3 + c].set(
                                startX + span * c / 2f,
                                startY + span * r / 2f
                            )
                        }
                    }
                }

                override fun onDraw(c: Canvas) {
                    super.onDraw(c)
                    if (selected.isNotEmpty()) {
                        val path = Path()
                        val first = dots[selected.first()]
                        path.moveTo(first.x, first.y)
                        for (i in 1 until selected.size) {
                            val pt = dots[selected[i]]
                            path.lineTo(pt.x, pt.y)
                        }
                        if (draggingPattern) path.lineTo(currentTouch.x, currentTouch.y)
                        c.drawPath(path, linePaint)
                    }
                    for (i in 0 until 9) {
                        val pt = dots[i]
                        val active = selected.contains(i)
                        ringPaint.color = if (active) cyan else Color.argb(140, 190, 220, 255)
                        c.drawCircle(pt.x, pt.y, dp(20f), ringPaint)
                        dotPaint.color = if (active) Color.WHITE else Color.argb(170, 130, 190, 255)
                        c.drawCircle(pt.x, pt.y, dp(if (active) 9f else 6f), dotPaint)
                    }
                }

                private fun hitDot(x: Float, y: Float): Int {
                    for (i in 0 until 9) {
                        if (hypot(x - dots[i].x, y - dots[i].y) <= dp(30f)) return i
                    }
                    return -1
                }

                override fun onTouchEvent(event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            selected.clear()
                            draggingPattern = true
                            currentTouch.set(event.x, event.y)
                            val hit = hitDot(event.x, event.y)
                            if (hit >= 0) {
                                selected.add(hit)
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            parent?.requestDisallowInterceptTouchEvent(true)
                            invalidate()
                            return true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            currentTouch.set(event.x, event.y)
                            val hit = hitDot(event.x, event.y)
                            if (hit >= 0 && !selected.contains(hit)) {
                                selected.add(hit)
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            invalidate()
                            return true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            draggingPattern = false
                            invalidate()
                            if (selected.size >= 3) {
                                val code = selected.joinToString("-")
                                onPatternDone(code)
                            }
                            selected.clear()
                            invalidate()
                            return true
                        }
                    }
                    return true
                }
            }
        }

        private fun createFingerprintEffectView(onInfoTap: () -> Unit): View {
            return object : View(this@MainActivity) {
                private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
                private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
                private var phase = 0f
                private val animRunnable = object : Runnable {
                    override fun run() {
                        phase += 0.045f
                        invalidate()
                        postDelayed(this, 16)
                    }
                }

                override fun onAttachedToWindow() {
                    super.onAttachedToWindow()
                    post(animRunnable)
                }

                override fun onDetachedFromWindow() {
                    removeCallbacks(animRunnable)
                    super.onDetachedFromWindow()
                }

                override fun onDraw(c: Canvas) {
                    super.onDraw(c)
                    val cx = width / 2f
                    val cy = height / 2f
                    val isCenter = fingerprintPos == "CENTER"

                    val maxRings = if (isCenter) 3 else 2
                    for (i in 0 until maxRings) {
                        val p = (phase + i * 0.33f) % 1f
                        val r = dp(24f) + p * dp(if (isCenter) 36f else 22f)
                        val alpha = ((1f - p) * (if (isCenter) 135 else 85)).toInt()
                        pulsePaint.color = Color.argb(alpha, 54, 194, 255)
                        pulsePaint.strokeWidth = dp(2.2f)
                        c.drawCircle(cx, cy, r, pulsePaint)
                    }

                    corePaint.color = Color.argb(140, 16, 36, 68)
                    c.drawCircle(cx, cy, dp(28f), corePaint)

                    pulsePaint.color = if (hardwareFpEnabled || appFpEnrolled) greenAccent else Color.WHITE
                    pulsePaint.strokeWidth = dp(2.2f)
                    for (r in listOf(7f, 13f, 19f)) {
                        c.drawArc(
                            RectF(cx - dp(r), cy - dp(r), cx + dp(r), cy + dp(r)),
                            -150f,
                            300f,
                            false,
                            pulsePaint
                        )
                    }
                }

                override fun onTouchEvent(event: MotionEvent): Boolean {
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onInfoTap()
                        return true
                    }
                    return true
                }
            }
        }

        private fun openLockScreenPreview() {
            if (lockDialog?.isShowing == true) return
            if (!hasConfiguredCredential()) {
                Toast.makeText(context, "Set your PIN, Pattern, ABC code, or Fingerprint first", Toast.LENGTH_SHORT).show()
                openLockSettingsDialog()
                return
            }
            setSessionLocked(true)

            val dialog = Dialog(this@MainActivity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            lockDialog = dialog

            val root = FrameLayout(this@MainActivity).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.rgb(6, 12, 26), Color.rgb(18, 28, 52), Color.rgb(4, 8, 18))
                )
            }

            val center = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(20f).toInt(), dp(44f).toInt(), dp(20f).toInt(), dp(24f).toInt())
            }

            val timeTv = TextView(this@MainActivity).apply {
                text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                textSize = 54f
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
            val dateTv = TextView(this@MainActivity).apply {
                text = SimpleDateFormat("EEE, dd MMM", Locale.getDefault()).format(Date())
                textSize = 14f
                setTextColor(cyan)
                gravity = Gravity.CENTER
            }
            val statusTv = TextView(this@MainActivity).apply {
                text = "LAUNCHER LOCKED • $lockMethod"
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.LTGRAY)
                gravity = Gravity.CENTER
            }

            val authContainer = FrameLayout(this@MainActivity)

            fun unlockSuccess() {
                stopFingerprintListener()
                setSessionLocked(false)
                lockDialog = null
                dialog.dismiss()
            }

            fun buildAuthUI() {
                authContainer.removeAllViews()
                when (lockMethod) {
                    "PATTERN" -> {
                        val box = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER
                        }
                        box.addView(TextView(this@MainActivity).apply {
                            text = if (lockPattern.isBlank()) "Pattern not set (open Setup)" else "Draw Pattern to Unlock"
                            textSize = 13f
                            setTextColor(Color.WHITE)
                            gravity = Gravity.CENTER
                        })
                        box.addView(createPatternView { drawn ->
                            if (lockPattern.isNotBlank() && drawn == lockPattern) {
                                unlockSuccess()
                            } else {
                                Toast.makeText(context, "Wrong pattern", Toast.LENGTH_SHORT).show()
                            }
                        }, LinearLayout.LayoutParams(dp(250f).toInt(), dp(250f).toInt()))
                        authContainer.addView(box, FrameLayout.LayoutParams(-1, -1))
                    }
                    "ABC" -> {
                        val box = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER
                            setPadding(dp(16f).toInt(), 0, dp(16f).toInt(), 0)
                        }
                        val wordInput = EditText(this@MainActivity).apply {
                            hint = if (lockWord.isBlank()) "ABC code not set" else "Enter word / ABC password"
                            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                            transformationMethod = PasswordTransformationMethod.getInstance()
                            setSingleLine(true)
                            gravity = Gravity.CENTER
                            textSize = 16f
                            setTextColor(Color.WHITE)
                            setHintTextColor(Color.LTGRAY)
                            setPadding(dp(16f).toInt(), dp(12f).toInt(), dp(16f).toInt(), dp(12f).toInt())
                            background = roundedBackground(Color.rgb(24, 38, 64), dp(16f), cyan)
                        }
                        val unlockBtn = Button(this@MainActivity).apply {
                            text = "UNLOCK"
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(Color.WHITE)
                            background = key3DBackground(Color.rgb(30, 118, 198), Color.rgb(8, 24, 42), dp(18f))
                            attach3DTouchEffect(this)
                            setOnClickListener {
                                if (lockWord.isNotBlank() && wordInput.text.toString() == lockWord) {
                                    unlockSuccess()
                                } else {
                                    Toast.makeText(context, "Wrong password", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        box.addView(wordInput, LinearLayout.LayoutParams(-1, dp(52f).toInt()))
                        box.addView(unlockBtn, LinearLayout.LayoutParams(dp(180f).toInt(), dp(48f).toInt()).apply { topMargin = dp(14f).toInt() })
                        authContainer.addView(box, FrameLayout.LayoutParams(-1, -1))
                    }
                    else -> {
                        val box = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER
                        }
                        val pinDisplay = TextView(this@MainActivity).apply {
                            text = if (lockPin.isBlank()) "PIN NOT SET" else "• • • •"
                            textSize = 24f
                            setTextColor(cyan)
                            gravity = Gravity.CENTER
                            setPadding(0, 0, 0, dp(12f).toInt())
                        }
                        var entered = ""
                        fun refreshDots() {
                            pinDisplay.text = if (entered.isEmpty()) "• • • •" else "•".repeat(entered.length)
                        }
                        box.addView(pinDisplay)

                        val rows = listOf(
                            listOf("1", "2", "3"),
                            listOf("4", "5", "6"),
                            listOf("7", "8", "9"),
                            listOf("CLR", "0", "OK")
                        )
                        for (r in rows) {
                            val rowLayout = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER
                            }
                            for ((idx, k) in r.withIndex()) {
                                val btn = Button(this@MainActivity).apply {
                                    text = k
                                    textSize = 16f
                                    typeface = Typeface.DEFAULT_BOLD
                                    setTextColor(Color.WHITE)
                                    background = key3DBackground(Color.rgb(34, 54, 92), Color.rgb(6, 12, 24), dp(20f))
                                    attach3DTouchEffect(this)
                                    setOnClickListener {
                                        playKeypadTick(k)
                                        when (k) {
                                            "CLR" -> { entered = ""; refreshDots() }
                                            "OK" -> {
                                                if (lockPin.isNotBlank() && entered == lockPin) {
                                                    unlockSuccess()
                                                } else {
                                                    entered = ""
                                                    refreshDots()
                                                    Toast.makeText(context, "Wrong PIN", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                            else -> {
                                                if (entered.length < 10) {
                                                    entered += k
                                                    refreshDots()
                                                    if (lockPin.isNotBlank() && entered == lockPin) unlockSuccess()
                                                }
                                            }
                                        }
                                    }
                                }
                                rowLayout.addView(btn, LinearLayout.LayoutParams(dp(74f).toInt(), dp(50f).toInt()).apply {
                                    if (idx < 2) rightMargin = dp(10f).toInt()
                                })
                            }
                            box.addView(rowLayout, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8f).toInt() })
                        }
                        authContainer.addView(box, FrameLayout.LayoutParams(-1, -1))
                    }
                }
            }

            val modeRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            fun rebuildModeRow() {
                modeRow.removeAllViews()
                listOf("PIN", "PATTERN", "ABC").forEachIndexed { idx, m ->
                    val chip = Button(this@MainActivity).apply {
                        text = m
                        textSize = 11f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(if (lockMethod == m) Color.WHITE else Color.LTGRAY)
                        background = roundedBackground(
                            if (lockMethod == m) Color.rgb(30, 118, 198) else Color.rgb(24, 36, 58),
                            dp(14f)
                        )
                        setOnClickListener {
                            lockMethod = m
                            prefs.edit().putString("lock_method", m).apply()
                            statusTv.text = "LAUNCHER LOCKED • $lockMethod"
                            rebuildModeRow()
                            buildAuthUI()
                        }
                    }
                    modeRow.addView(chip, LinearLayout.LayoutParams(dp(86f).toInt(), dp(36f).toInt()).apply {
                        if (idx < 2) rightMargin = dp(8f).toInt()
                    })
                }
            }
            rebuildModeRow()

            center.addView(createIosGlyphView("lock", 34f, Color.WHITE))
            center.addView(timeTv, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6f).toInt() })
            center.addView(dateTv)
            center.addView(statusTv, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6f).toInt(); bottomMargin = dp(10f).toInt() })
            center.addView(modeRow, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(10f).toInt() })
            center.addView(authContainer, LinearLayout.LayoutParams(-1, 0, 1f))

            root.addView(center, FrameLayout.LayoutParams(-1, -1))

            val fpView = createFingerprintEffectView {
                val msg = when {
                    hardwareFpEnabled -> "Touch hardware fingerprint sensor to unlock"
                    appFpEnrolled -> "Fingerprint saved (use PIN, Pattern, or ABC to unlock)"
                    else -> "Use your PIN, Pattern, or ABC code to unlock"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
            val fpParams = FrameLayout.LayoutParams(dp(92f).toInt(), dp(92f).toInt()).apply {
                if (fingerprintPos == "SIDE") {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    rightMargin = dp(4f).toInt()
                } else {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(16f).toInt()
                }
            }
            root.addView(fpView, fpParams)

            buildAuthUI()
            startHardwareFingerprintIfAvailable { runOnUiThread { unlockSuccess() } }

            dialog.setOnKeyListener { _, keyCode, event ->
                keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN
            }
            dialog.setOnDismissListener {
                stopFingerprintListener()
                if (lockLockedNow) {
                    postDelayed({ if (lockLockedNow) openLockScreenPreview() }, 120)
                }
            }
            dialog.setContentView(root)
            dialog.show()
            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            }
        }

        private fun openLockSettingsDialog() {
            var draftPattern = lockPattern
            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18f).toInt(), dp(18f).toInt(), dp(18f).toInt(), dp(16f).toInt())
                background = roundedBackground(Color.rgb(14, 24, 44), dp(22f))
            }
            val pinInput = EditText(this@MainActivity).apply {
                setText(lockPin); hint = "Set your PIN (required for PIN mode)"; inputType = InputType.TYPE_CLASS_NUMBER
                setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
                background = roundedBackground(Color.rgb(26, 40, 66), dp(12f))
                setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
            }
            val wordInput = EditText(this@MainActivity).apply {
                setText(lockWord); hint = "Set Word / ABC Password"
                setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
                background = roundedBackground(Color.rgb(26, 40, 66), dp(12f))
                setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
            }
            val fpPosBtn = Button(this@MainActivity).apply {
                text = "Fingerprint Indicator: $fingerprintPos (Tap to Toggle)"
                setTextColor(cyan); background = roundedBackground(Color.rgb(28, 44, 72), dp(12f))
                setOnClickListener {
                    fingerprintPos = if (fingerprintPos == "CENTER") "SIDE" else "CENTER"
                    text = "Fingerprint Indicator: $fingerprintPos (Tap to Toggle)"
                }
            }
            val hwFpBtn = Button(this@MainActivity).apply {
                text = if (hardwareFpEnabled) "Hardware Fingerprint: ON" else "Hardware Fingerprint: OFF"
                setTextColor(if (hardwareFpEnabled) greenAccent else Color.LTGRAY)
                background = roundedBackground(Color.rgb(28, 44, 72), dp(12f))
                setOnClickListener {
                    hardwareFpEnabled = !hardwareFpEnabled
                    text = if (hardwareFpEnabled) "Hardware Fingerprint: ON" else "Hardware Fingerprint: OFF"
                    setTextColor(if (hardwareFpEnabled) greenAccent else Color.LTGRAY)
                }
            }
            val enableBtn = Button(this@MainActivity).apply {
                text = if (lockEnabled) "Launcher Lock on Screen Off: ON" else "Launcher Lock on Screen Off: OFF"
                setTextColor(if (lockEnabled) greenAccent else Color.LTGRAY)
                background = roundedBackground(Color.rgb(28, 44, 72), dp(12f))
                setOnClickListener {
                    lockEnabled = !lockEnabled
                    text = if (lockEnabled) "Launcher Lock on Screen Off: ON" else "Launcher Lock on Screen Off: OFF"
                    setTextColor(if (lockEnabled) greenAccent else Color.LTGRAY)
                }
            }

            val changeFpBtn = Button(this@MainActivity).apply {
                text = if (appFpEnrolled) "CHANGE FINGERPRINT (SAVED)" else "CHANGE FINGERPRINT"
                setTextColor(if (appFpEnrolled) greenAccent else cyan)
                background = roundedBackground(Color.rgb(28, 44, 72), dp(12f))
                setOnClickListener {
                    openFingerprintEnrollDialog { enrolled ->
                        if (enrolled) {
                            text = "CHANGE FINGERPRINT (SAVED)"
                            setTextColor(greenAccent)
                        }
                    }
                }
            }
            val changePatternBtn = Button(this@MainActivity).apply {
                text = if (draftPattern.isBlank()) "CHANGE PATTERN" else "CHANGE PATTERN (SET)"
                setTextColor(if (draftPattern.isBlank()) Color.WHITE else greenAccent)
                background = roundedBackground(Color.rgb(28, 44, 72), dp(12f))
                setOnClickListener {
                    openPatternDrawDialog(draftPattern) { saved ->
                        draftPattern = saved
                        text = "CHANGE PATTERN (SET)"
                        setTextColor(greenAccent)
                    }
                }
            }
            val changePasswordBtn = Button(this@MainActivity).apply {
                text = "CHANGE PASSWORD"
                setTextColor(cyan)
                background = roundedBackground(Color.rgb(28, 44, 72), dp(12f))
                setOnClickListener {
                    openChangePasswordDialog { updated -> wordInput.setText(updated) }
                }
            }

            val dialog = AlertDialog.Builder(this@MainActivity).setView(root).create()
            val saveBtn = Button(this@MainActivity).apply {
                text = "SAVE & LOCK NOW"; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
                background = key3DBackground(Color.rgb(30, 118, 198), Color.rgb(8, 24, 42), dp(14f))
                setOnClickListener {
                    val newPin = pinInput.text.toString().trim()
                    val newWord = wordInput.text.toString().trim()
                    if (newPin.isBlank() && draftPattern.isBlank() && newWord.isBlank() && !appFpEnrolled) {
                        Toast.makeText(context, "Please set at least one PIN, Pattern, ABC code, or Fingerprint", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    lockPin = newPin
                    lockPattern = draftPattern
                    lockWord = newWord
                    lockEnabled = true
                    prefs.edit()
                        .putString("lock_pin", lockPin)
                        .putString("lock_pattern", lockPattern)
                        .putString("lock_word", lockWord)
                        .putString("fp_pos", fingerprintPos)
                        .putBoolean("hw_fp_enabled", hardwareFpEnabled)
                        .putBoolean("app_fp_enrolled", appFpEnrolled)
                        .putBoolean("lock_enabled", lockEnabled)
                        .apply()
                    dialog.dismiss()
                    openLockScreenPreview()
                }
            }

            root.addView(TextView(this@MainActivity).apply { text = "LOCK SCREEN SETUP"; textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER })
            root.addView(pinInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f).toInt() })
            root.addView(wordInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f).toInt() })
            root.addView(fpPosBtn, LinearLayout.LayoutParams(-1, dp(42f).toInt()).apply { topMargin = dp(8f).toInt() })
            root.addView(hwFpBtn, LinearLayout.LayoutParams(-1, dp(42f).toInt()).apply { topMargin = dp(8f).toInt() })
            root.addView(enableBtn, LinearLayout.LayoutParams(-1, dp(42f).toInt()).apply { topMargin = dp(8f).toInt() })
            root.addView(changeFpBtn, LinearLayout.LayoutParams(-1, dp(42f).toInt()).apply { topMargin = dp(10f).toInt() })
            root.addView(changePatternBtn, LinearLayout.LayoutParams(-1, dp(42f).toInt()).apply { topMargin = dp(6f).toInt() })
            root.addView(changePasswordBtn, LinearLayout.LayoutParams(-1, dp(42f).toInt()).apply { topMargin = dp(6f).toInt() })
            root.addView(saveBtn, LinearLayout.LayoutParams(-1, dp(46f).toInt()).apply { topMargin = dp(12f).toInt() })
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        }

        private fun openClassic3DSoundDial() {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val streamTypes = listOf(
                AudioManager.STREAM_MUSIC to "MEDIA",
                AudioManager.STREAM_RING to "RING",
                AudioManager.STREAM_NOTIFICATION to "NOTIFY",
                AudioManager.STREAM_ALARM to "ALARM"
            )
            var activeIdx = 0

            val dialog = Dialog(this@MainActivity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(22f).toInt(), dp(28f).toInt(), dp(22f).toInt(), dp(28f).toInt())
                setBackgroundColor(Color.argb(232, 7, 12, 24))
            }

            val titleTv = TextView(this@MainActivity).apply {
                text = "CLASSIC 3D SOUND"
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
            val valueTv = TextView(this@MainActivity).apply {
                text = "MEDIA • 0%"
                textSize = 13f
                setTextColor(cyan)
                gravity = Gravity.CENTER
                setPadding(0, dp(4f).toInt(), 0, dp(16f).toInt())
            }

            fun currentFraction(): Float {
                val st = streamTypes[activeIdx].first
                val max = audio.getStreamMaxVolume(st).coerceAtLeast(1)
                val cur = audio.getStreamVolume(st).coerceIn(0, max)
                return cur.toFloat() / max
            }

            fun setFraction(frac: Float, haptic: Boolean) {
                val st = streamTypes[activeIdx].first
                val max = audio.getStreamMaxVolume(st).coerceAtLeast(1)
                val target = (frac.coerceIn(0f, 1f) * max).roundToInt().coerceIn(0, max)
                try { audio.setStreamVolume(st, target, 0) } catch (_: Exception) {}
                val pct = (target * 100) / max
                valueTv.text = "${streamTypes[activeIdx].second} • $pct%"
                if (haptic) root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }

            val dialView = object : View(this@MainActivity) {
                private val p = Paint(Paint.ANTI_ALIAS_FLAG)
                private val s = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
                private val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER }
                private var lastAngle = Double.NaN

                override fun onDraw(c: Canvas) {
                    val w = width.toFloat()
                    val h = height.toFloat()
                    val cx = w / 2f
                    val cy = h / 2f
                    val r = min(w, h) * 0.42f

                    p.shader = RadialGradient(
                        cx, cy - r * 0.25f, r * 1.25f,
                        intArrayOf(Color.rgb(74, 86, 108), Color.rgb(20, 26, 38), Color.rgb(8, 12, 20)),
                        null, Shader.TileMode.CLAMP
                    )
                    c.drawCircle(cx, cy + dp(6f), r * 1.06f, p)
                    p.shader = null

                    val frac = currentFraction()
                    s.strokeWidth = dp(12f)
                    s.strokeCap = Paint.Cap.ROUND
                    s.color = Color.argb(55, 255, 255, 255)
                    c.drawArc(RectF(cx - r * 0.82f, cy - r * 0.82f, cx + r * 0.82f, cy + r * 0.82f), 135f, 270f, false, s)
                    s.color = cyan
                    c.drawArc(RectF(cx - r * 0.82f, cy - r * 0.82f, cx + r * 0.82f, cy + r * 0.82f), 135f, 270f * frac, false, s)

                    val deg = 135.0 + 270.0 * frac
                    val rad = Math.toRadians(deg)
                    val nx = cx + cos(rad).toFloat() * (r * 0.63f)
                    val ny = cy + sin(rad).toFloat() * (r * 0.63f)
                    p.color = Color.WHITE
                    c.drawCircle(nx, ny, dp(11f), p)
                    s.color = blue
                    s.strokeWidth = dp(3f)
                    c.drawCircle(nx, ny, dp(11f), s)

                    t.textSize = dp(28f)
                    t.typeface = Typeface.DEFAULT_BOLD
                    c.drawText("${(frac * 100f).roundToInt()}%", cx, cy + dp(10f), t)
                }

                override fun onTouchEvent(event: MotionEvent): Boolean {
                    val cx = width / 2f
                    val cy = height / 2f
                    val angle = atan2((event.y - cy).toDouble(), (event.x - cx).toDouble())
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { lastAngle = angle; parent?.requestDisallowInterceptTouchEvent(true); return true }
                        MotionEvent.ACTION_MOVE -> {
                            if (!lastAngle.isNaN()) {
                                var delta = angle - lastAngle
                                while (delta > Math.PI) delta -= Math.PI * 2.0
                                while (delta < -Math.PI) delta += Math.PI * 2.0
                                setFraction((currentFraction() + (delta / (Math.PI * 1.5)).toFloat()).coerceIn(0f, 1f), true)
                                invalidate()
                            }
                            lastAngle = angle
                            return true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { lastAngle = Double.NaN; return true }
                    }
                    return true
                }
            }

            val chipRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            val chipButtons = mutableListOf<Button>()
            fun refreshChips() {
                chipButtons.forEachIndexed { idx, b ->
                    val sel = idx == activeIdx
                    b.setTextColor(if (sel) Color.WHITE else Color.LTGRAY)
                    b.background = key3DBackground(
                        if (sel) Color.rgb(30, 118, 198) else Color.rgb(26, 38, 60),
                        Color.rgb(6, 10, 18), dp(14f), if (sel) cyan else Color.argb(90, 170, 210, 245)
                    )
                }
                val st = streamTypes[activeIdx].first
                val max = audio.getStreamMaxVolume(st).coerceAtLeast(1)
                val cur = audio.getStreamVolume(st).coerceIn(0, max)
                valueTv.text = "${streamTypes[activeIdx].second} • ${(cur * 100) / max}%"
                dialView.invalidate()
            }

            streamTypes.forEachIndexed { idx, (_, title) ->
                val b = Button(this@MainActivity).apply {
                    text = title; textSize = 11f; typeface = Typeface.DEFAULT_BOLD
                    attach3DTouchEffect(this)
                    setOnClickListener { activeIdx = idx; refreshChips() }
                }
                chipButtons.add(b)
                chipRow.addView(b, LinearLayout.LayoutParams(0, dp(42f).toInt(), 1f).apply {
                    if (idx < streamTypes.lastIndex) rightMargin = dp(8f).toInt()
                })
            }

            val closeBtn = Button(this@MainActivity).apply {
                text = "DONE"; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
                background = key3DBackground(Color.rgb(32, 128, 196), Color.rgb(8, 28, 48), dp(18f))
                attach3DTouchEffect(this)
                setOnClickListener { dialog.dismiss() }
            }

            root.addView(titleTv)
            root.addView(valueTv)
            root.addView(dialView, LinearLayout.LayoutParams(dp(250f).toInt(), dp(250f).toInt()))
            root.addView(chipRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18f).toInt() })
            root.addView(closeBtn, LinearLayout.LayoutParams(dp(180f).toInt(), dp(48f).toInt()).apply { topMargin = dp(20f).toInt() })

            refreshChips()
            dialog.setContentView(root)
            dialog.show()
            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            }
        }

        private fun showInAppScanBox(mode: String, onOpenSettings: () -> Unit) {
            val isWifi = mode == "wifi"
            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18f).toInt(), dp(16f).toInt(), dp(18f).toInt(), dp(16f).toInt())
                background = roundedBackground(Color.rgb(18, 26, 42), dp(22f), cyan)
            }
            val title = TextView(this@MainActivity).apply {
                text = if (isWifi) "Wi-Fi Scanner" else "Bluetooth Devices"
                textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
            }
            val search = EditText(this@MainActivity).apply {
                hint = if (isWifi) "Search Wi-Fi networks..." else "Search Bluetooth devices..."
                setSingleLine(true); textSize = 14f; setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
                setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
                background = roundedBackground(Color.rgb(30, 42, 64), dp(14f))
            }
            val sampleItems = if (isWifi) {
                listOf("Home_5G  •  Strong", "Fiber_WiFi  •  Saved", "Guest_Net  •  Open")
            } else {
                listOf("AirPods / Buds  •  Nearby", "Car Audio  •  Paired", "Smart Watch  •  Scanning...")
            }
            val listBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; setPadding(0, dp(10f).toInt(), 0, dp(6f).toInt())
            }
            fun render(q: String) {
                listBox.removeAllViews()
                val matches = if (q.isBlank()) sampleItems else sampleItems.filter { it.contains(q, true) }
                if (matches.isEmpty()) {
                    listBox.addView(TextView(this@MainActivity).apply { text = "No matching results"; setTextColor(Color.LTGRAY); textSize = 13f })
                } else {
                    matches.forEach { entry ->
                        listBox.addView(TextView(this@MainActivity).apply {
                            text = entry; setTextColor(Color.WHITE); textSize = 14f
                            setPadding(dp(6f).toInt(), dp(8f).toInt(), dp(6f).toInt(), dp(8f).toInt())
                        })
                    }
                }
            }
            render("")
            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { render(s?.toString().orEmpty()) }
                override fun afterTextChanged(s: Editable?) {}
            })

            val dialog = AlertDialog.Builder(this@MainActivity).setView(root).create()
            val actions = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            actions.addView(Button(this@MainActivity).apply { text = "CLOSE"; setTextColor(Color.LTGRAY); setBackgroundColor(Color.TRANSPARENT); setOnClickListener { dialog.dismiss() } })
            actions.addView(Button(this@MainActivity).apply {
                text = "SETTINGS"; setTextColor(cyan); setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { dialog.dismiss(); onOpenSettings() }
            })
            root.addView(title)
            root.addView(search, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f).toInt() })
            root.addView(listBox)
            root.addView(actions)
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        }

        private fun ios3DGlassCard(
            fillColor: Int = Color.argb(165, 56, 62, 78),
            radiusDp: Float = 20f,
            strokeColor: Int = Color.argb(120, 255, 255, 255)
        ): LayerDrawable {
            val depth = dp(3.5f).toInt().coerceAtLeast(2)
            val shadow = GradientDrawable().apply { setColor(Color.argb(140, 8, 12, 20)); cornerRadius = dp(radiusDp) }
            val face = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(235, (Color.red(fillColor) * 1.28f).toInt().coerceAtMost(255), (Color.green(fillColor) * 1.28f).toInt().coerceAtMost(255), (Color.blue(fillColor) * 1.28f).toInt().coerceAtMost(255)),
                    Color.argb(215, (Color.red(fillColor) * 0.72f).toInt(), (Color.green(fillColor) * 0.72f).toInt(), (Color.blue(fillColor) * 0.72f).toInt())
                )
            ).apply { cornerRadius = dp(radiusDp); setStroke(dp(1.2f).toInt(), strokeColor) }
            return LayerDrawable(arrayOf(shadow, face)).apply { setLayerInset(1, 0, 0, 0, depth) }
        }

        private fun createIosGlyphView(kind: String, sizeDp: Float = 26f, tint: Int = Color.WHITE): View {
            return object : View(this@MainActivity) {
                private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = tint; style = Paint.Style.STROKE; strokeWidth = dp(2.4f)
                    strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
                }
                private val f = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint; style = Paint.Style.FILL }

                override fun onDraw(c: Canvas) {
                    val cx = width / 2f
                    val cy = height / 2f
                    val s = min(width, height) * 0.35f
                    when (kind) {
                        "plane" -> {
                            val path = Path().apply {
                                moveTo(cx, cy - s); lineTo(cx + s * 0.25f, cy - s * 0.2f); lineTo(cx + s, cy + s * 0.25f)
                                lineTo(cx + s, cy + s * 0.5f); lineTo(cx + s * 0.25f, cy + s * 0.32f); lineTo(cx + s * 0.25f, cy + s * 0.9f)
                                lineTo(cx, cy + s * 0.72f); lineTo(cx - s * 0.25f, cy + s * 0.9f); lineTo(cx - s * 0.25f, cy + s * 0.32f)
                                lineTo(cx - s, cy + s * 0.5f); lineTo(cx - s, cy + s * 0.25f); lineTo(cx - s * 0.25f, cy - s * 0.2f); close()
                            }
                            c.save(); c.rotate(35f, cx, cy); c.drawPath(path, f); c.restore()
                        }
                        "sun" -> {
                            c.drawCircle(cx, cy, s * 0.45f, f)
                            for (i in 0 until 8) {
                                val a = Math.toRadians(i * 45.0)
                                c.drawLine(cx + cos(a).toFloat() * s * 0.72f, cy + sin(a).toFloat() * s * 0.72f,
                                    cx + cos(a).toFloat() * s * 1.02f, cy + sin(a).toFloat() * s * 1.02f, p)
                            }
                        }
                        "volume" -> {
                            val speaker = Path().apply {
                                moveTo(cx - s * 0.85f, cy - s * 0.32f); lineTo(cx - s * 0.42f, cy - s * 0.32f)
                                lineTo(cx + s * 0.1f, cy - s * 0.8f); lineTo(cx + s * 0.1f, cy + s * 0.8f)
                                lineTo(cx - s * 0.42f, cy + s * 0.32f); lineTo(cx - s * 0.85f, cy + s * 0.32f); close()
                            }
                            c.drawPath(speaker, f)
                            c.drawArc(RectF(cx - s * 0.1f, cy - s * 0.5f, cx + s * 0.75f, cy + s * 0.5f), -55f, 110f, false, p)
                        }
                        "data" -> {
                            c.drawCircle(cx, cy, s * 0.22f, f)
                            for (r in listOf(0.55f, 0.95f)) {
                                c.drawArc(RectF(cx - s * r, cy - s * r, cx + s * r, cy + s * r), -135f, 90f, false, p)
                                c.drawArc(RectF(cx - s * r, cy - s * r, cx + s * r, cy + s * r), 45f, 90f, false, p)
                            }
                        }
                        "wifi" -> {
                            c.drawCircle(cx, cy + s * 0.55f, s * 0.18f, f)
                            for (r in listOf(0.55f, 0.95f, 1.35f)) {
                                c.drawArc(RectF(cx - s * r, cy + s * 0.55f - s * r, cx + s * r, cy + s * 0.55f + s * r), -135f, 90f, false, p)
                            }
                        }
                        "bt" -> {
                            val path = Path().apply {
                                moveTo(cx - s * 0.42f, cy - s * 0.42f); lineTo(cx + s * 0.42f, cy + s * 0.42f)
                                lineTo(cx, cy + s); lineTo(cx, cy - s); lineTo(cx + s * 0.42f, cy - s * 0.42f)
                            }
                            c.drawPath(path, p)
                        }
                        "lock" -> {
                            c.drawArc(RectF(cx - s * 0.55f, cy - s, cx + s * 0.55f, cy + s * 0.05f), 180f, 180f, false, p)
                            c.drawRoundRect(RectF(cx - s * 0.78f, cy - s * 0.1f, cx + s * 0.78f, cy + s * 0.95f), dp(4f), dp(4f), f)
                        }
                        "moon" -> {
                            val path = Path().apply {
                                addArc(RectF(cx - s * 0.9f, cy - s * 0.9f, cx + s * 0.9f, cy + s * 0.9f), 35f, 290f)
                                addArc(RectF(cx - s * 0.25f, cy - s, cx + s * 1.25f, cy + s * 0.65f), 295f, -210f)
                                close()
                            }
                            c.drawPath(path, f)
                        }
                        "mirror" -> {
                            c.drawRoundRect(RectF(cx - s * 0.9f, cy - s * 0.55f, cx + s * 0.3f, cy + s * 0.55f), dp(3f), dp(3f), p)
                            c.drawRoundRect(RectF(cx - s * 0.3f, cy - s * 0.15f, cx + s * 0.9f, cy + s * 0.95f), dp(3f), dp(3f), p)
                        }
                        "torch" -> {
                            val body = Path().apply {
                                moveTo(cx - s * 0.45f, cy - s); lineTo(cx + s * 0.45f, cy - s)
                                lineTo(cx + s * 0.32f, cy - s * 0.25f); lineTo(cx + s * 0.32f, cy + s)
                                lineTo(cx - s * 0.32f, cy + s); lineTo(cx - s * 0.32f, cy - s * 0.25f); close()
                            }
                            c.drawPath(body, f)
                        }
                        "timer" -> {
                            c.drawCircle(cx, cy + s * 0.12f, s * 0.78f, p)
                            c.drawLine(cx, cy + s * 0.12f, cx + s * 0.38f, cy - s * 0.22f, p)
                        }
                        "calc" -> {
                            c.drawRoundRect(RectF(cx - s * 0.72f, cy - s * 0.95f, cx + s * 0.72f, cy + s * 0.95f), dp(4f), dp(4f), p)
                            c.drawLine(cx - s * 0.48f, cy - s * 0.48f, cx + s * 0.48f, cy - s * 0.48f, p)
                        }
                        "camera" -> {
                            c.drawRoundRect(RectF(cx - s * 0.92f, cy - s * 0.55f, cx + s * 0.92f, cy + s * 0.75f), dp(5f), dp(5f), f)
                            c.drawCircle(cx, cy + s * 0.1f, s * 0.32f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(38, 42, 54) })
                        }
                        "home" -> {
                            val roof = Path().apply {
                                moveTo(cx, cy - s * 0.95f); lineTo(cx + s * 0.95f, cy - s * 0.05f); lineTo(cx + s * 0.65f, cy - s * 0.05f)
                                lineTo(cx + s * 0.65f, cy + s * 0.9f); lineTo(cx - s * 0.65f, cy + s * 0.9f); lineTo(cx - s * 0.65f, cy - s * 0.05f)
                                lineTo(cx - s * 0.95f, cy - s * 0.05f); close()
                            }
                            c.drawPath(roof, p)
                        }
                    }
                }
            }.apply { layoutParams = LinearLayout.LayoutParams(dp(sizeDp).toInt(), dp(sizeDp).toInt()) }
        }

        private fun iosTileButton(
            glyphKind: String,
            labelText: String? = null,
            active: Boolean = false,
            activeColor: Int = Color.rgb(10, 132, 255),
            radiusDp: Float = 999f,
            onClick: () -> Unit,
            onLongClick: (() -> Unit)? = null
        ): LinearLayout {
            val bg = if (active) activeColor else Color.argb(135, 92, 118, 152)
            return LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                background = ios3DGlassCard(bg, radiusDp)
                isClickable = true; isFocusable = true; attach3DTouchEffect(this)
                addView(createIosGlyphView(glyphKind, if (labelText == null) 28f else 21f))
                if (labelText != null) {
                    addView(TextView(this@MainActivity).apply {
                        text = labelText; textSize = 10f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                    })
                }
                setOnClickListener { onClick() }
                if (onLongClick != null) {
                    setOnLongClickListener { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); onLongClick(); true }
                }
            }
        }

        private fun createIosVerticalSlider(
            glyphKind: String,
            initialFraction: Float,
            topTint: Int,
            onValueChange: (Float) -> Unit,
            onLongPress: (() -> Unit)? = null
        ): FrameLayout {
            val radius = dp(32f)
            val container = FrameLayout(this@MainActivity).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(topTint, Color.argb(150, 88, 108, 138))
                ).apply { cornerRadius = radius; setStroke(dp(1.2f).toInt(), Color.argb(130, 255, 255, 255)) }
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) { outline.setRoundRect(0, 0, view.width, view.height, radius) }
                }
            }
            val fillView = View(this@MainActivity).apply { setBackgroundColor(Color.argb(248, 248, 250, 254)) }
            val iconHolder = FrameLayout(this@MainActivity)
            iconHolder.addView(createIosGlyphView(glyphKind, 26f, Color.rgb(24, 28, 36)), FrameLayout.LayoutParams(dp(30f).toInt(), dp(30f).toInt(), Gravity.CENTER))

            container.addView(fillView, FrameLayout.LayoutParams(-1, 0, Gravity.BOTTOM))
            container.addView(iconHolder, FrameLayout.LayoutParams(-1, dp(50f).toInt(), Gravity.BOTTOM).apply { bottomMargin = dp(10f).toInt() })

            fun applyFraction(fraction: Float, haptic: Boolean) {
                val clamped = fraction.coerceIn(0f, 1f)
                container.post {
                    val h = container.height.coerceAtLeast(1)
                    val lp = fillView.layoutParams as FrameLayout.LayoutParams
                    lp.height = (h * clamped).roundToInt()
                    fillView.layoutParams = lp
                    val tint = if (clamped > 0.25f) Color.rgb(24, 28, 36) else Color.WHITE
                    iconHolder.removeAllViews()
                    iconHolder.addView(createIosGlyphView(glyphKind, 26f, tint), FrameLayout.LayoutParams(dp(30f).toInt(), dp(30f).toInt(), Gravity.CENTER))
                }
                if (haptic) container.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onValueChange(clamped)
            }
            applyFraction(initialFraction, false)

            var longPressFired = false
            var lpRunnable: Runnable? = null
            container.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        longPressFired = false
                        if (onLongPress != null) {
                            lpRunnable = Runnable { longPressFired = true; v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); onLongPress() }
                            v.postDelayed(lpRunnable, 550L)
                        }
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        val frac = 1f - (event.y / v.height.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                        applyFraction(frac, true)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val frac = 1f - (event.y / v.height.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                        if (abs(frac - initialFraction) > 0.08f) lpRunnable?.let { v.removeCallbacks(it) }
                        if (!longPressFired) applyFraction(frac, false)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        lpRunnable?.let { v.removeCallbacks(it) }
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        true
                    }
                    else -> false
                }
            }
            return container
        }

        private fun openControlCenter() {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val dialog = Dialog(this@MainActivity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)

            val outer = FrameLayout(this@MainActivity).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.argb(225, 24, 46, 86), Color.argb(220, 88, 42, 66), Color.argb(230, 18, 56, 84))
                )
            }

            val scroll = ScrollView(this@MainActivity).apply { isVerticalScrollBarEnabled = false }
            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18f).toInt(), dp(36f).toInt(), dp(18f).toInt(), dp(36f).toInt())
            }

            val shortcutsStrip = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            val stripSpecs = listOf(
                Triple("volume", "3D Dial") { dialog.dismiss(); openClassic3DSoundDial() },
                Triple("lock", "Lock") { dialog.dismiss(); openLockScreenPreview() },
                Triple("wifi", "Wi-Fi") { showInAppScanBox("wifi") { safeStartSetting(Settings.ACTION_WIFI_SETTINGS) } },
                Triple("bt", "BT") { showInAppScanBox("bt") { safeStartSetting(Settings.ACTION_BLUETOOTH_SETTINGS) } },
                Triple("home", "Close") { dialog.dismiss() }
            )
            stripSpecs.forEachIndexed { idx, (kind, title, action) ->
                val chip = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
                    background = ios3DGlassCard(Color.argb(145, 74, 96, 128), 999f)
                    attach3DTouchEffect(this)
                    addView(createIosGlyphView(kind, 16f))
                    addView(TextView(this@MainActivity).apply {
                        text = title; textSize = 11f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
                        setPadding(dp(5f).toInt(), 0, 0, 0)
                    })
                    setOnClickListener { action() }
                }
                shortcutsStrip.addView(chip, LinearLayout.LayoutParams(0, dp(38f).toInt(), 1f).apply {
                    if (idx < stripSpecs.lastIndex) rightMargin = dp(6f).toInt()
                })
            }
            root.addView(shortcutsStrip, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14f).toInt() })

            val topGrid = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            val connBox = GridLayout(this@MainActivity).apply {
                columnCount = 2
                background = ios3DGlassCard(Color.argb(130, 88, 114, 148), 26f)
                setPadding(dp(10f).toInt(), dp(10f).toInt(), dp(10f).toInt(), dp(10f).toInt())
            }
            val connSpecs = listOf(
                Triple("plane", false) {
                    Toast.makeText(context, "Airplane mode requires system toggle", Toast.LENGTH_SHORT).show()
                },
                Triple("data", true) {
                    Toast.makeText(context, "Mobile data is blocked for third-party launchers", Toast.LENGTH_SHORT).show()
                },
                Triple("wifi", true) {
                    if (!tryDirectWifiToggle()) {
                        showInAppScanBox("wifi") { safeStartSetting(Settings.ACTION_WIFI_SETTINGS) }
                    }
                },
                Triple("bt", false) {
                    showInAppScanBox("bt") { safeStartSetting(Settings.ACTION_BLUETOOTH_SETTINGS) }
                }
            )
            connSpecs.forEachIndexed { idx, (kind, active, action) ->
                val orb = FrameLayout(this@MainActivity).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(when { !active -> Color.argb(150, 96, 110, 134); idx == 1 -> Color.rgb(48, 209, 88); else -> Color.rgb(10, 132, 255) })
                        setStroke(dp(1.5f).toInt(), Color.argb(150, 255, 255, 255))
                    }
                    addView(createIosGlyphView(kind, 26f), FrameLayout.LayoutParams(dp(30f).toInt(), dp(30f).toInt(), Gravity.CENTER))
                    attach3DTouchEffect(this)
                    setOnClickListener { action() }
                }
                connBox.addView(orb, GridLayout.LayoutParams().apply {
                    width = dp(52f).toInt(); height = dp(52f).toInt()
                    setMargins(dp(5f).toInt(), dp(5f).toInt(), dp(5f).toInt(), dp(5f).toInt())
                })
            }

            val mediaCard = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                background = ios3DGlassCard(Color.argb(135, 86, 112, 146), 26f)
                setPadding(dp(12f).toInt(), dp(12f).toInt(), dp(12f).toInt(), dp(12f).toInt())
            }
            mediaCard.addView(TextView(this@MainActivity).apply { text = "Not Playing"; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER })
            mediaCard.addView(TextView(this@MainActivity).apply { text = "Media Controls"; textSize = 11f; setTextColor(Color.argb(200, 232, 238, 248)); gravity = Gravity.CENTER })
            val mediaControls = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(10f).toInt(), 0, 0) }
            listOf("⏮" to KeyEvent.KEYCODE_MEDIA_PREVIOUS, "⏯" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "⏭" to KeyEvent.KEYCODE_MEDIA_NEXT)
                .forEachIndexed { i, (sym, code) ->
                    val btn = TextView(this@MainActivity).apply {
                        text = sym; textSize = if (i == 1) 22f else 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                        attach3DTouchEffect(this)
                        setOnClickListener {
                            try {
                                audio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                                audio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                            } catch (_: Exception) {}
                        }
                    }
                    mediaControls.addView(btn, LinearLayout.LayoutParams(dp(44f).toInt(), dp(36f).toInt()))
                }
            mediaCard.addView(mediaControls)
            topGrid.addView(connBox, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(12f).toInt() })
            topGrid.addView(mediaCard, LinearLayout.LayoutParams(0, dp(136f).toInt(), 1f))
            root.addView(topGrid)

            val midGrid = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            val leftMid = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            val lockRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            lockRow.addView(iosTileButton("lock", null, radiusDp = 999f, onClick = { dialog.dismiss(); openLockScreenPreview() }, onLongClick = { dialog.dismiss(); openLockSettingsDialog() }), LinearLayout.LayoutParams(0, dp(64f).toInt(), 1f).apply { rightMargin = dp(10f).toInt() })
            lockRow.addView(iosTileButton("moon", null, radiusDp = 999f, onClick = { dialog.dismiss(); openClassic3DSoundDial() }), LinearLayout.LayoutParams(0, dp(64f).toInt(), 1f))
            leftMid.addView(lockRow)
            leftMid.addView(iosTileButton("mirror", "Mirroring", radiusDp = 26f, onClick = { safeStartSetting(Settings.ACTION_CAST_SETTINGS, Settings.ACTION_DISPLAY_SETTINGS) }), LinearLayout.LayoutParams(-1, dp(64f).toInt()).apply { topMargin = dp(10f).toInt() })

            val curBright = try { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 140) } catch (_: Exception) { 140 }
            val brightSlider = createIosVerticalSlider("sun", curBright / 255f, Color.argb(210, 215, 78, 72), onValueChange = { frac ->
                val p = (frac * 255f).roundToInt().coerceIn(5, 255)
                try {
                    if (Settings.System.canWrite(context)) Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, p)
                    else { val lp = window.attributes; lp.screenBrightness = frac.coerceIn(0.06f, 1f); window.attributes = lp }
                } catch (_: Exception) {}
            })

            val maxVol = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
            val curVol = audio?.getStreamVolume(AudioManager.STREAM_MUSIC)?.coerceIn(0, maxVol) ?: 8
            val volSlider = createIosVerticalSlider(
                "volume", curVol.toFloat() / maxVol, Color.argb(210, 62, 118, 214),
                onValueChange = { frac ->
                    if (audio != null) {
                        val target = (frac * maxVol).roundToInt().coerceIn(0, maxVol)
                        try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) } catch (_: Exception) {}
                    }
                },
                onLongPress = { dialog.dismiss(); openClassic3DSoundDial() }
            )

            midGrid.addView(leftMid, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(12f).toInt() })
            midGrid.addView(brightSlider, LinearLayout.LayoutParams(dp(64f).toInt(), dp(138f).toInt()).apply { rightMargin = dp(10f).toInt() })
            midGrid.addView(volSlider, LinearLayout.LayoutParams(dp(64f).toInt(), dp(138f).toInt()))
            root.addView(midGrid, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f).toInt() })

            val bottomRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            val bottomSpecs = listOf(
                Triple("torch", torchOn) { toggleTorch() },
                Triple("timer", false) { safeStartSetting(AlarmClock.ACTION_SET_TIMER, AlarmClock.ACTION_SHOW_ALARMS) },
                Triple("calc", false) {
                    val calc = apps.firstOrNull { it.name.contains("calculator", true) || it.pkg.contains("calculator", true) }
                    if (calc != null) { dialog.dismiss(); openApp(calc) } else openSettings()
                },
                Triple("camera", false) { dialog.dismiss(); try { startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)) } catch (_: Exception) {} }
            )
            bottomSpecs.forEachIndexed { idx, (kind, active, action) ->
                bottomRow.addView(iosTileButton(kind, null, active = active, radiusDp = 999f, onClick = action), LinearLayout.LayoutParams(0, dp(64f).toInt(), 1f).apply {
                    if (idx < bottomSpecs.lastIndex) rightMargin = dp(12f).toInt()
                })
            }
            root.addView(bottomRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f).toInt() })

            val homeRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            homeRow.addView(iosTileButton("home", null, radiusDp = 999f, onClick = { dialog.dismiss() }), LinearLayout.LayoutParams(dp(64f).toInt(), dp(64f).toInt()))
            root.addView(homeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f).toInt() })

            scroll.addView(root)
            outer.addView(scroll, FrameLayout.LayoutParams(-1, -1))

            var swipeStartY = 0f
            scroll.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { swipeStartY = event.y; false }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = event.y - swipeStartY
                        if (v.scrollY == 0 && dy < -dp(95f)) {
                            dialog.dismiss()
                            true
                        } else false
                    }
                    else -> false
                }
            }

            dialog.setContentView(outer)
            dialog.show()
            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            }
        }

        private fun loadAllContacts(): List<ContactEntry> {
            val list = mutableListOf<ContactEntry>()
            val seen = HashSet<String>()
            try {
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                    null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
                )?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    while (cursor.moveToNext()) {
                        val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().trim() else ""
                        val phone = if (numIdx >= 0) cursor.getString(numIdx).orEmpty().trim() else ""
                        if (phone.isBlank()) continue
                        val key = "${name.lowercase(Locale.getDefault())}|$phone"
                        if (seen.add(key)) list.add(ContactEntry(name.ifBlank { "Unknown" }, phone))
                    }
                }
            } catch (_: Exception) {}
            return list
        }

        private fun openQuickCall() {
            val dialog = Dialog(this@MainActivity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
            val root = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16f).toInt(), dp(26f).toInt(), dp(16f).toInt(), dp(24f).toInt())
                setBackgroundColor(Color.rgb(6, 12, 26))
            }
            val topTabs = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            val recentsTabBtn = Button(this@MainActivity).apply { text = "RECENTS"; textSize = 13f; typeface = Typeface.DEFAULT_BOLD }
            val contactsTabBtn = Button(this@MainActivity).apply { text = "ALL CONTACTS"; textSize = 13f; typeface = Typeface.DEFAULT_BOLD }
            attach3DTouchEffect(recentsTabBtn); attach3DTouchEffect(contactsTabBtn)
            topTabs.addView(recentsTabBtn, LinearLayout.LayoutParams(0, dp(48f).toInt(), 1f).apply { rightMargin = dp(10f).toInt() })
            topTabs.addView(contactsTabBtn, LinearLayout.LayoutParams(0, dp(48f).toInt(), 1f))
            root.addView(topTabs)

            val listPanel = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
                background = roundedBackground(Color.rgb(13, 23, 42), dp(20f))
            }
            val contactSearch = EditText(this@MainActivity).apply {
                hint = "Search contacts..."; setSingleLine(true); textSize = 14f; visibility = View.GONE
                setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
                setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(14f).toInt(), dp(10f).toInt())
                background = roundedBackground(Color.rgb(22, 36, 62), dp(16f))
            }
            val listScroll = ScrollView(this@MainActivity).apply { isVerticalScrollBarEnabled = true }
            val listContainer = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            listScroll.addView(listContainer)
            listPanel.addView(contactSearch)
            listPanel.addView(listScroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6f).toInt() })
            root.addView(listPanel, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(14f).toInt() })

            val numberBox = EditText(this@MainActivity).apply {
                hint = "Enter number"; inputType = InputType.TYPE_CLASS_PHONE; setSingleLine(true); showSoftInputOnFocus = false
                textSize = 30f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                setTextColor(Color.WHITE); setHintTextColor(Color.argb(120, 200, 220, 245))
                setBackgroundColor(Color.TRANSPARENT); isCursorVisible = false
            }
            root.addView(numberBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f).toInt(); bottomMargin = dp(6f).toInt() })

            var allContactsCache = listOf<ContactEntry>()
            fun styleTabs(isContacts: Boolean) {
                recentsTabBtn.setTextColor(if (!isContacts) Color.WHITE else Color.LTGRAY)
                recentsTabBtn.background = key3DBackground(if (!isContacts) Color.rgb(34, 108, 168) else Color.rgb(24, 38, 64), Color.rgb(6, 11, 22), dp(16f))
                contactsTabBtn.setTextColor(if (isContacts) Color.WHITE else Color.LTGRAY)
                contactsTabBtn.background = key3DBackground(if (isContacts) Color.rgb(34, 108, 168) else Color.rgb(24, 38, 64), Color.rgb(6, 11, 22), dp(16f))
            }
            fun renderRecents() {
                styleTabs(false); contactSearch.visibility = View.GONE; listContainer.removeAllViews()
                val hasPerm = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
                if (!hasPerm) {
                    listContainer.addView(Button(this@MainActivity).apply {
                        text = "Allow Recents"; setTextColor(blue); setBackgroundColor(Color.TRANSPARENT)
                        setOnClickListener { dialog.dismiss(); if (Build.VERSION.SDK_INT >= 23) requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG), 101) }
                    })
                    return
                }
                var added = 0
                try {
                    context.contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER), null, null, CallLog.Calls.DATE + " DESC")?.use { c ->
                        val nameIdx = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                        val numIdx = c.getColumnIndex(CallLog.Calls.NUMBER)
                        while (c.moveToNext() && added < 20) {
                            val num = if (numIdx >= 0) c.getString(numIdx).orEmpty() else ""
                            if (num.isBlank()) continue
                            val nm = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else ""
                            listContainer.addView(TextView(this@MainActivity).apply {
                                text = if (nm.isNotBlank()) "$nm  •  $num" else num; textSize = 15f; setTextColor(Color.WHITE)
                                setPadding(dp(8f).toInt(), dp(11f).toInt(), dp(8f).toInt(), dp(11f).toInt())
                                setOnClickListener { playKeypadTick("2"); numberBox.setText(num); numberBox.setSelection(num.length) }
                            })
                            added++
                        }
                    }
                } catch (_: Exception) {}
            }
            fun renderContacts(query: String = "") {
                styleTabs(true); contactSearch.visibility = View.VISIBLE; listContainer.removeAllViews()
                val hasPerm = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
                if (!hasPerm) {
                    listContainer.addView(Button(this@MainActivity).apply {
                        text = "Allow Contacts"; setTextColor(blue); setBackgroundColor(Color.TRANSPARENT)
                        setOnClickListener { dialog.dismiss(); if (Build.VERSION.SDK_INT >= 23) requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 102) }
                    })
                    return
                }
                if (allContactsCache.isEmpty()) allContactsCache = loadAllContacts()
                val filtered = if (query.isBlank()) allContactsCache else allContactsCache.filter { it.name.contains(query, true) || it.phone.contains(query, true) }
                for (entry in filtered.take(120)) {
                    val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt()) }
                    row.addView(TextView(this@MainActivity).apply { text = "${entry.name}
${entry.phone}"; textSize = 14f; setTextColor(Color.WHITE) }, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(Button(this@MainActivity).apply {
                        text = "CALL"; textSize = 11f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
                        background = key3DBackground(Color.rgb(34, 152, 88), Color.rgb(9, 48, 28), dp(12f), greenAccent)
                        attach3DTouchEffect(this)
                        setOnClickListener { playKeypadTick("5"); dialog.dismiss(); try { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(entry.phone)))) } catch (_: Exception) {} }
                    }, LinearLayout.LayoutParams(dp(64f).toInt(), dp(38f).toInt()))
                    row.setOnClickListener { playKeypadTick("3"); numberBox.setText(entry.phone); numberBox.setSelection(entry.phone.length) }
                    listContainer.addView(row)
                }
            }
            recentsTabBtn.setOnClickListener { playKeypadTick("1"); renderRecents() }
            contactsTabBtn.setOnClickListener { playKeypadTick("2"); renderContacts(contactSearch.text.toString().trim()) }
            contactSearch.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { renderContacts(s?.toString().orEmpty().trim()) }
                override fun afterTextChanged(s: Editable?) {}
            })
            renderRecents()

            val keypadWrap = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            val keys = listOf(
                listOf("1" to "∞", "2" to "ABC", "3" to "DEF"),
                listOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
                listOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
                listOf("*" to "", "0" to "+", "#" to "")
            )
            for (rowKeys in keys) {
                val r = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
                for ((idx, pair) in rowKeys.withIndex()) {
                    val (digit, letters) = pair
                    r.addView(Button(this@MainActivity).apply {
                        text = if (letters.isNotEmpty()) "$digit
$letters" else digit
                        textSize = if (letters.isNotEmpty()) 20f else 26f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                        background = key3DBackground(Color.rgb(36, 58, 98), Color.rgb(4, 9, 18), dp(26f)); attach3DTouchEffect(this)
                        setOnClickListener { playKeypadTick(digit); numberBox.append(digit) }
                    }, LinearLayout.LayoutParams(0, dp(68f).toInt(), 1f).apply { if (idx < 2) rightMargin = dp(10f).toInt() })
                }
                keypadWrap.addView(r, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f).toInt() })
            }

            val actionRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            actionRow.addView(Button(this@MainActivity).apply {
                text = "DEL"; setTextColor(Color.LTGRAY); background = key3DBackground(Color.rgb(32, 50, 82), Color.rgb(4, 9, 18), dp(22f)); attach3DTouchEffect(this)
                setOnClickListener { playKeypadTick("#"); val cur = numberBox.text.toString(); if (cur.isNotEmpty()) { numberBox.setText(cur.dropLast(1)); numberBox.setSelection(numberBox.text.length) } }
            }, LinearLayout.LayoutParams(0, dp(62f).toInt(), 1f).apply { rightMargin = dp(10f).toInt() })
            actionRow.addView(Button(this@MainActivity).apply {
                text = "CALL"; setTextColor(Color.WHITE); background = key3DBackground(Color.rgb(34, 168, 94), Color.rgb(8, 46, 26), dp(28f), greenAccent); attach3DTouchEffect(this)
                setOnClickListener { playKeypadTick("5"); val num = numberBox.text.toString().trim(); dialog.dismiss(); try { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(num)))) } catch (_: Exception) {} }
            }, LinearLayout.LayoutParams(0, dp(66f).toInt(), 1.35f).apply { rightMargin = dp(10f).toInt() })
            actionRow.addView(Button(this@MainActivity).apply {
                text = "CLOSE"; setTextColor(cyan); background = key3DBackground(Color.rgb(30, 68, 108), Color.rgb(4, 9, 18), dp(22f), blue); attach3DTouchEffect(this)
                setOnClickListener { playKeypadTick("1"); dialog.dismiss() }
            }, LinearLayout.LayoutParams(0, dp(62f).toInt(), 1f))
            keypadWrap.addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14f).toInt() })
            root.addView(keypadWrap, LinearLayout.LayoutParams(-1, -2))

            dialog.setContentView(root)
            dialog.show()
            dialog.window?.apply { setBackgroundDrawableResource(android.R.color.transparent); setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT); setGravity(Gravity.BOTTOM) }
        }

        private fun openSearch() {
            val root = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20f).toInt(), dp(18f).toInt(), dp(20f).toInt(), dp(14f).toInt()); background = roundedBackground(Color.rgb(13, 25, 48), dp(24f)) }
            val input = EditText(this@MainActivity).apply { hint = "Search apps..."; setSingleLine(true); textSize = 15f; setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(12f).toInt()); background = roundedBackground(Color.rgb(30, 47, 73), dp(16f)) }
            val dialog = AlertDialog.Builder(this@MainActivity).setView(root).create()
            val buttons = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            buttons.addView(Button(this@MainActivity).apply { text = "CANCEL"; setTextColor(Color.LTGRAY); setBackgroundColor(Color.TRANSPARENT); setOnClickListener { dialog.dismiss() } })
            buttons.addView(Button(this@MainActivity).apply {
                text = "SEARCH"; setTextColor(Color.rgb(80, 210, 255)); setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    val q = input.text.toString().trim()
                    if (q.isNotEmpty()) {
                        val match = apps.firstOrNull { it.name.contains(q, true) || it.pkg.contains(q, true) }
                        if (match != null) openApp(match) else openWebSearch(q)
                        dialog.dismiss()
                    }
                }
            })
            root.addView(TextView(this@MainActivity).apply { text = "SEARCH APPS"; textSize = 18f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER })
            root.addView(input, LinearLayout.LayoutParams(-1, dp(54f).toInt()).apply { topMargin = dp(18f).toInt(); bottomMargin = dp(10f).toInt() })
            root.addView(buttons)
            dialog.show()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            input.requestFocus()
            input.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }, 200)
        }

        private fun openWebSearch(query: String) {
            try {
                val uri = if (query.contains('.') && !query.contains(' ')) Uri.parse(if (query.startsWith("http")) query else "https://$query") else Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: Exception) { Toast.makeText(context, "No browser available", Toast.LENGTH_SHORT).show() }
        }

        private fun exportPrefsString(): String {
            val dockPart = (0..3).joinToString("|") { s -> "${prefs.getString("dock_pkg_$s", "").orEmpty()},${prefs.getString("dock_act_$s", "").orEmpty()}" }
            return "brand=$clockBrand;locked=$dockLocked;dock=$dockPart;hidden=${hiddenComponents.joinToString(",")}"
        }

        private fun importPrefsString(raw: String): Boolean {
            return try {
                val parts = raw.trim().split(";").associate { val idx = it.indexOf("="); if (idx > 0) it.substring(0, idx) to it.substring(idx + 1) else "" to "" }
                clockBrand = parts["brand"].orEmpty().uppercase(Locale.getDefault()).take(10)
                dockLocked = parts["locked"].equals("true", true)
                val editor = prefs.edit().putString("clock_brand", clockBrand).putBoolean("dock_locked", dockLocked)
                val dockSlots = parts["dock"].orEmpty().split("|")
                for (s in 0..3) {
                    val pair = dockSlots.getOrNull(s).orEmpty().split(",")
                    val p = pair.getOrNull(0).orEmpty(); val a = pair.getOrNull(1).orEmpty()
                    if (p.isBlank()) { editor.remove("dock_pkg_$s"); editor.remove("dock_act_$s") }
                    else { editor.putString("dock_pkg_$s", p); if (a.isBlank()) editor.remove("dock_act_$s") else editor.putString("dock_act_$s", a) }
                }
                val hiddenSet = parts["hidden"].orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                editor.putStringSet("hidden_apps", hiddenSet).apply()
                loadHiddenComponents(); rebuildVisibleApps(); true
            } catch (_: Exception) { false }
        }

        private fun showBackupRestoreDialog() {
            val box = EditText(this@MainActivity).apply { setText(exportPrefsString()); textSize = 12f; setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(24, 38, 62)); setPadding(dp(12f).toInt(), dp(12f).toInt(), dp(12f).toInt(), dp(12f).toInt()) }
            AlertDialog.Builder(this@MainActivity).setTitle("Backup / Restore Layout").setView(box)
                .setPositiveButton("Copy") { _, _ -> (context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("launcher_backup", box.text.toString())); Toast.makeText(context, "Backup copied", Toast.LENGTH_SHORT).show() }
                .setNeutralButton("Restore") { _, _ -> Toast.makeText(context, if (importPrefsString(box.text.toString())) "Restored" else "Invalid backup", Toast.LENGTH_SHORT).show() }
                .setNegativeButton("Close", null).show()
        }

        private fun openLauncherSettings() {
            val root = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18f).toInt(), dp(18f).toInt(), dp(18f).toInt(), dp(14f).toInt()); background = roundedBackground(Color.rgb(14, 24, 44), dp(24f)) }
            val nameInput = EditText(this@MainActivity).apply { setText(clockBrand); hint = "Optional clock label"; setSingleLine(true); textSize = 14f; setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(14f).toInt(), dp(10f).toInt()); background = roundedBackground(Color.rgb(30, 47, 73), dp(14f)) }
            val dialog = AlertDialog.Builder(this@MainActivity).setView(root).create()
            root.addView(TextView(this@MainActivity).apply { text = "LAUNCHER OPTIONS"; textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER })
            root.addView(nameInput, LinearLayout.LayoutParams(-1, dp(48f).toInt()).apply { topMargin = dp(14f).toInt() })
            root.addView(Button(this@MainActivity).apply { text = "Save Clock Label"; setTextColor(Color.rgb(80, 210, 255)); background = roundedBackground(Color.rgb(24, 38, 62), dp(14f)); setOnClickListener { clockBrand = nameInput.text.toString().trim().uppercase(Locale.getDefault()).take(10); prefs.edit().putString("clock_brand", clockBrand).apply(); invalidate(); dialog.dismiss() } }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(8f).toInt() })
            root.addView(Button(this@MainActivity).apply { text = "Lock Screen & Fingerprint Setup"; setTextColor(cyan); background = roundedBackground(Color.rgb(28, 44, 72), dp(14f)); setOnClickListener { dialog.dismiss(); openLockSettingsDialog() } }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(8f).toInt() })
            root.addView(Button(this@MainActivity).apply { text = if (dockLocked) "Unlock Dock Layout" else "Lock Dock Layout"; setTextColor(if (dockLocked) greenAccent else Color.WHITE); background = roundedBackground(Color.rgb(28, 44, 72), dp(14f)); setOnClickListener { dockLocked = !dockLocked; prefs.edit().putBoolean("dock_locked", dockLocked).apply(); dialog.dismiss() } }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(8f).toInt() })
            root.addView(Button(this@MainActivity).apply { text = "Backup / Restore Layout"; setTextColor(cyan); background = roundedBackground(Color.rgb(28, 44, 72), dp(14f)); setOnClickListener { dialog.dismiss(); showBackupRestoreDialog() } }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(8f).toInt() })
            root.addView(Button(this@MainActivity).apply { text = "Set Default Launcher"; setTextColor(Color.WHITE); background = roundedBackground(Color.rgb(28, 44, 72), dp(14f)); setOnClickListener { dialog.dismiss(); try { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) } catch (_: Exception) { openSettings() } } }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(10f).toInt() })
            root.addView(Button(this@MainActivity).apply { text = "Open System Settings"; setTextColor(Color.WHITE); background = roundedBackground(Color.rgb(28, 44, 72), dp(14f)); setOnClickListener { dialog.dismiss(); openSettings() } }, LinearLayout.LayoutParams(-1, dp(44f).toInt()).apply { topMargin = dp(8f).toInt() })
            dialog.show(); dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        }

        private fun openSettings() { try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {} }

        private fun openDrawer() {
            if (drawerDialog?.isShowing == true) return
            if (allApps.isEmpty()) loadApps()
            val dialog = Dialog(this@MainActivity)
            val root = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f).toInt(), dp(20f).toInt(), dp(16f).toInt(), dp(10f).toInt()); background = roundedBackground(Color.rgb(18, 29, 49), dp(20f)) }
            val headerRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4f).toInt(), dp(4f).toInt(), 0, dp(12f).toInt()) }
            headerRow.addView(TextView(this@MainActivity).apply { text = "ALL APPLICATIONS"; textSize = 18f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE) }, LinearLayout.LayoutParams(0, -2, 1f))
            val hiddenToggle = Button(this@MainActivity).apply { text = if (showHiddenInDrawer) "HIDE HIDDEN" else "HIDDEN (${hiddenComponents.size})"; textSize = 10f; setTextColor(cyan); background = roundedBackground(Color.rgb(28, 44, 72), dp(12f)) }
            headerRow.addView(hiddenToggle, LinearLayout.LayoutParams(-2, dp(34f).toInt()))
            val search = EditText(this@MainActivity).apply { hint = "Find an app..."; setSingleLine(true); textSize = 15f; setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); setPadding(dp(15f).toInt(), dp(10f).toInt(), dp(15f).toInt(), dp(10f).toInt()); background = roundedBackground(Color.rgb(39, 52, 75), dp(20f)) }
            val grid = GridView(this@MainActivity).apply { numColumns = 4; verticalSpacing = dp(10f).toInt(); horizontalSpacing = dp(6f).toInt(); stretchMode = GridView.STRETCH_COLUMN_WIDTH; isVerticalScrollBarEnabled = true; setPadding(0, dp(12f).toInt(), 0, dp(12f).toInt()); clipToPadding = false; cacheColorHint = Color.TRANSPARENT; isFocusable = true }
            val adapter = DrawerAdapter(); drawerAdapter = adapter; grid.adapter = adapter
            adapter.notifyDataSetChanged()
            hiddenToggle.setOnClickListener { showHiddenInDrawer = !showHiddenInDrawer; hiddenToggle.text = if (showHiddenInDrawer) "HIDE HIDDEN" else "HIDDEN (${hiddenComponents.size})"; rebuildVisibleApps() }
            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { adapter.filter = s?.toString().orEmpty(); adapter.notifyDataSetChanged() }
                override fun afterTextChanged(s: Editable?) {}
            })
            grid.setOnItemClickListener { _, _, idx, _ -> val item = adapter.itemAt(idx); if (item != null) { dialog.dismiss(); openApp(item) } }
            grid.setOnItemLongClickListener { _, _, idx, _ -> val item = adapter.itemAt(idx); if (item != null) { showAppOptions(item); true } else false }
            root.addView(headerRow); root.addView(search, LinearLayout.LayoutParams(-1, dp(50f).toInt())); root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(12f).toInt() })
            dialog.setContentView(root); dialog.setOnDismissListener { drawerDialog = null; drawerAdapter = null; showHiddenInDrawer = false; rebuildVisibleApps() }; dialog.show(); drawerDialog = dialog
            dialog.window?.apply { setBackgroundDrawableResource(android.R.color.transparent); setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT); setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
        }

        private inner class DrawerAdapter : BaseAdapter() {
            var filter = ""
            private var filteredCache: List<AppItem> = apps.toList()
            private fun updateFilter() { filteredCache = if (filter.isBlank()) apps.toList() else apps.filter { it.name.contains(filter, true) || it.pkg.contains(filter, true) } }
            override fun getCount(): Int = filteredCache.size
            override fun getItem(position: Int): AppItem = filteredCache[position]
            fun itemAt(position: Int): AppItem? = filteredCache.getOrNull(position)
            override fun getItemId(position: Int): Long = "${filteredCache[position].pkg}/${filteredCache[position].activityName}".hashCode().toLong()
            override fun notifyDataSetChanged() { updateFilter(); super.notifyDataSetChanged() }
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val item = getItem(position)
                val cell = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(4f).toInt(), dp(6f).toInt(), dp(4f).toInt(), dp(6f).toInt()) }
                cell.removeAllViews()
                val icon = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER; val bmp = item.iconBitmap; if (bmp != null && !bmp.isRecycled) setImageBitmap(bmp) else setImageDrawable(item.icon.mutate()) }
                cell.addView(icon, LinearLayout.LayoutParams(dp(58f).toInt(), dp(58f).toInt()))
                cell.addView(TextView(this@MainActivity).apply { text = item.name; textSize = 11f; gravity = Gravity.CENTER; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setTextColor(Color.WHITE); setPadding(0, dp(5f).toInt(), 0, 0) }, LinearLayout.LayoutParams(-1, dp(36f).toInt()))
                return cell
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val w = width.toFloat(); val h = height.toFloat()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y; lastX = event.x; lastTime = System.nanoTime()
                    dragging = true; moved = false; longPressTriggered = false; velocity = 0f
                    val slot = dockSlotAt(event.x, event.y)
                    if (slot >= 0) scheduleLongPressDock(slot) else cancelLongPressDock()
                    parent?.requestDisallowInterceptTouchEvent(true); return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (hypot(event.x - downX, event.y - downY) > dp(12f)) cancelLongPressDock()
                    val dx = event.x - lastX; val now = System.nanoTime(); val dt = ((now - lastTime) / 1_000_000_000f).coerceAtLeast(.008f)
                    if (abs(event.x - downX) > dp(5f) && abs(event.y - downY) < dp(65f)) {
                        moved = true; val change = -dx / (w * .28f)
                        position = (position + change).coerceIn(0f, (apps.size - 1).coerceAtLeast(0).toFloat())
                        velocity = (change / dt).coerceIn(-15f, 15f); checkTick(); invalidate()
                    }
                    lastX = event.x; lastTime = now; return true
                }
                MotionEvent.ACTION_UP -> {
                    cancelLongPressDock(); dragging = false
                    if (longPressTriggered) { longPressTriggered = false; parent?.requestDisallowInterceptTouchEvent(false); invalidate(); return true }
                    val dx = event.x - downX; val dy = event.y - downY
                    if (!moved && abs(dx) < dp(9f) && abs(dy) < dp(9f)) {
                        val hitR = dp(22f)
                        when {
                            hypot(event.x - lastGearCenter.x, event.y - lastGearCenter.y) <= hitR -> openLauncherSettings()
                            hypot(event.x - lastUserCenter.x, event.y - lastUserCenter.y) <= hitR -> openQuickCall()
                            lastWeatherRect.contains(event.x, event.y) -> openControlCenter()
                            event.y > h * .76f && event.y < h * .87f -> openSearch()
                            event.y > h - dp(115f) -> openDockAt(event.x, event.y)
                            else -> openCarouselAt(event.x, event.y)
                        }
                    } else if (dy > dp(75f) && downY < h * .38f && abs(dy) > abs(dx) * 1.15f) { openControlCenter(); velocity = 0f }
                    else if (dy < -dp(70f) && abs(dy) > abs(dx) * 1.15f) { openDrawer(); velocity = 0f }
                    else if (moved) velocity *= 1.12f
                    parent?.requestDisallowInterceptTouchEvent(false); invalidate(); return true
                }
                MotionEvent.ACTION_CANCEL -> { cancelLongPressDock(); longPressTriggered = false; dragging = false; parent?.requestDisallowInterceptTouchEvent(false); invalidate(); return true }
            }
            return true
        }
    }
}
