package tk.glucodata.accessibility

import android.accessibilityservice.AccessibilityService
import android.app.WallpaperManager
import android.app.WallpaperColors
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.ImageView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import tk.glucodata.Applic
import tk.glucodata.BatteryTrace
import tk.glucodata.DisplayTrendSource
import tk.glucodata.GlucosePoint
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.NotificationHistorySource
import tk.glucodata.NotificationChartDrawer
import tk.glucodata.NotificationMultiSensorSource
import tk.glucodata.Notify
import tk.glucodata.R
import tk.glucodata.SensorBluetooth
import tk.glucodata.UiRefreshBus
import java.util.Locale

class AODOverlayService : AccessibilityService(), SensorEventListener {
    companion object {
        private const val TAG = "AODOverlayService"
        private const val PERIODIC_REFRESH_MS = 60_000L
        /**
         * One reading announces itself several times: the broadcast, the refresh bus, then the
         * bus again once Room holds it. The first is drawn at once, the rest together after this.
         */
        private const val EVENT_MIN_INTERVAL_MS = 400L
        /** Unchanged readings are drawn again only once the chart's time axis has moved. */
        private const val UNCHANGED_REDRAW_MS = 60_000L
        /** Two periodic drivers feed one refresh; anything sooner than this is the other one. */
        private const val PERIODIC_MIN_INTERVAL_MS = 30_000L
        const val ACTION_IMMEDIATE_REFRESH = "tk.glucodata.action.AOD_IMMEDIATE_REFRESH"
        /** Whether the overlay is also shown while the screen is on and locked. */
        const val PREF_SHOW_ON_LOCKSCREEN = "aod_show_on_lockscreen"
        const val DEFAULT_SHOW_ON_LOCKSCREEN = true

        /**
         * A slow ellipse for burn-in, in dp. Consecutive entries always differ, so every
         * tick produces a window layout the compositor has to act on — content-only
         * invalidates can be swallowed by panels that self-refresh in ambient mode.
         */
        private val BURN_IN_STEPS_DP = arrayOf(
            0 to 0, 3 to -2, 4 to 0, 3 to 2,
            0 to 3, -3 to 2, -4 to 0, -3 to -2,
        )
    }

    private var windowManager: WindowManager? = null
    private var windowHost: AodDozeWindowReattacher.WindowHost<View, WindowManager.LayoutParams>? = null
    private val windowReattacher = AodDozeWindowReattacher.forService()
    private var sensorManager: SensorManager? = null
    private var lightSensor: Sensor? = null
    private var overlayView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var isReceiverRegistered = false
    private var isShuttingDown = false
    private val handler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var currentLuxAlpha = 1.0f // Default to full brightness
    private var cachedBaseOpacity = 1.0f // Cached from preferences

    // State for AOD behavior
    private var isScreenOn = true
    private var isLocked = false
    
    // Keep lock-screen position stable for the whole visible session.
    private var xOffset = 0
    private var yOffset = 0
    private var burnInStep = 0
    private var lastPeriodicRefreshElapsed = 0L
    private var currentOverlayPosition = "TOP"
    private var currentChartAnchorFraction = 0.5f

    private val eventGate = AodRefreshGate(EVENT_MIN_INTERVAL_MS)
    private var drawnInputs = 0L
    private var drawnAtElapsed = 0L
    /** [isScreenOn] the overlay was last shown for; ambient and lock screen differ in palette. */
    private var shownInteractive = false

    private val eventRefreshRunnable = Runnable {
        if (isShuttingDown) return@Runnable
        eventGate.onRefresh(SystemClock.uptimeMillis())
        if (overlayView?.visibility == View.VISIBLE) {
            BatteryTrace.bump("aod.overlay.refresh.event", logEvery = 20L)
            updateOverlayContent()
        }
    }

    /** Something readings depend on changed; draws soon, and only if it shows. */
    private fun requestEventRefresh() {
        if (isShuttingDown || overlayView?.visibility != View.VISIBLE) return
        val delay = eventGate.delayForRequest(SystemClock.uptimeMillis()) ?: return
        handler.postDelayed(eventRefreshRunnable, delay)
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isShuttingDown) return
            when (intent?.action) {
                ACTION_IMMEDIATE_REFRESH -> {
                    if (overlayView?.visibility == View.VISIBLE) {
                        BatteryTrace.bump("aod.overlay.refresh.immediate", logEvery = 20L)
                        updateOverlayContent(force = true)
                    }
                }
                "tk.glucodata.action.GLUCOSE_UPDATE" -> requestEventRefresh()
                Intent.ACTION_TIME_TICK -> refreshPeriodic("aod.overlay.refresh.tick")
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOn = false
                    showOverlay()
                }
                Intent.ACTION_SCREEN_ON -> {
                    // Immediately check keyguard state - faster than waiting for USER_PRESENT
                    checkAndUpdateLockState()
                    // Also schedule quick rechecks to catch unlock faster
                    scheduleQuickLockCheck()
                }
                Intent.ACTION_USER_PRESENT -> {
                    // User fully unlocked - guaranteed hide
                    isLocked = false
                    updateVisibility()
                    cancelQuickLockCheck()
                }
            }
        }
    }
    
    private val quickLockCheckRunnable = object : Runnable {
        private var checkCount = 0
        override fun run() {
            if (isShuttingDown) {
                checkCount = 0
                return
            }
            checkAndUpdateLockState()
            checkCount++
            // Keep checking for up to 2 seconds after screen on (20 checks @ 100ms)
            if (isLocked && checkCount < 20) {
                handler.postDelayed(this, 100L)
            } else {
                checkCount = 0
            }
        }
        fun reset() { checkCount = 0 }
    }
    
    private fun scheduleQuickLockCheck() {
        quickLockCheckRunnable.reset()
        handler.removeCallbacks(quickLockCheckRunnable)
        handler.postDelayed(quickLockCheckRunnable, 100L)
    }
    
    private fun cancelQuickLockCheck() {
        handler.removeCallbacks(quickLockCheckRunnable)
    }

    private fun resolveDeviceLocked(): Boolean {
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        return keyguardManager.isDeviceLocked || keyguardManager.isKeyguardLocked
    }

    private fun resolveScreenOn(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true

    private fun isCurrentlyInteractive(): Boolean = isScreenOn || resolveScreenOn()

    private fun checkAndUpdateLockState() {
        isLocked = resolveDeviceLocked()
        updateVisibility()
    }

    private val updateRunnable = Runnable { refreshPeriodic("aod.overlay.refresh.periodic") }

    /**
     * The handler leg runs on the uptime clock, which stops advancing while the SoC is
     * suspended, so on its own it can stall for the whole ambient session. ACTION_TIME_TICK
     * gives us a wall-clock minute the system delivers instead. Whichever arrives first wins
     * and re-arms the other.
     */
    private fun refreshPeriodic(trace: String) {
        if (isShuttingDown) return
        val view = overlayView ?: return
        if (view.visibility != View.VISIBLE) return
        val now = SystemClock.elapsedRealtime()
        if (lastPeriodicRefreshElapsed == 0L ||
            now - lastPeriodicRefreshElapsed >= PERIODIC_MIN_INTERVAL_MS
        ) {
            lastPeriodicRefreshElapsed = now
            BatteryTrace.bump(trace, logEvery = 20L)
            advanceBurnInOffset()
            updateOverlayContent(force = true)
        } else if (windowReattacher.isPendingRecovery(view)) {
            applyBurnInProtection(allowDozeReattach = false)
        }
        handler.removeCallbacks(updateRunnable)
        handler.postDelayed(updateRunnable, PERIODIC_REFRESH_MS)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isShuttingDown = false
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        windowHost = AodDozeWindowReattacher.androidHost(wm)
        createOverlay()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_TIME_TICK)
            addAction(ACTION_IMMEDIATE_REFRESH)
            addAction("tk.glucodata.action.GLUCOSE_UPDATE")
        }
        androidx.core.content.ContextCompat.registerReceiver(this, screenStateReceiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        isReceiverRegistered = true
        
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

        serviceScope.launch {
            UiRefreshBus.revision.collect { requestEventRefresh() }
        }
        serviceScope.launch {
            tk.glucodata.JournalSnapshotAccess.forecastJournalReady.collect { requestEventRefresh() }
        }
        
        isScreenOn = resolveScreenOn()
        isLocked = resolveDeviceLocked()
        updateVisibility()
    }

    private fun createOverlay() {
        // View creation is handled by showOverlay() when needed.
    }

    private fun showOnLockscreen(): Boolean =
        getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .getBoolean(PREF_SHOW_ON_LOCKSCREEN, DEFAULT_SHOW_ON_LOCKSCREEN)

    private fun updateVisibility() {
        // SCREEN_ON can also be sent while entering ambient mode on some devices.
        // isInteractive distinguishes that non-interactive AOD state from the lock screen.
        isScreenOn = resolveScreenOn()
        // Ambient mode always shows. The interactive lock screen is opt-out, because the
        // overlay sits on top of the keyguard's own notification UI there.
        val shouldShow = !isScreenOn || (isLocked && showOnLockscreen())
        if (shouldShow) {
            showOverlay()
        } else {
            hideOverlay()
        }
    }

    /**
     * The palette the overlay draws with. Ambient mode is black, so it is always light there.
     * On the interactive lock screen the overlay sits on the wallpaper instead, so it asks
     * Android what that wallpaper wants — the same signal that decides the keyguard clock.
     */
    private fun resolveUsesLightPalette(): Boolean {
        if (!isScreenOn) return true
        var supportsDarkText: Boolean? = null
        var primaryColor: Int? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            try {
                val colors = (getSystemService(Context.WALLPAPER_SERVICE) as? WallpaperManager)
                    ?.getWallpaperColors(WallpaperManager.FLAG_LOCK)
                if (colors != null) {
                    primaryColor = colors.primaryColor.toArgb()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        supportsDarkText =
                            (colors.colorHints and WallpaperColors.HINT_SUPPORTS_DARK_TEXT) != 0
                    }
                }
            } catch (e: Exception) {
            }
        }
        return AodPalette.usesLightPalette(isScreenOn, supportsDarkText, primaryColor)
    }
    


    override fun onSensorChanged(event: SensorEvent?) {
        if (isShuttingDown) return
        if (event?.sensor?.type == Sensor.TYPE_LIGHT) {
            val lux = event.values[0]
            
            // Logarithmic curve for natural brightness perception
            // Similar to how Android system AOD handles it
            // log10(1) = 0, log10(100) = 2, log10(1000) = 3
            val minLux = 1f
            val maxLux = 200f
            val minAlpha = 0.3f
            val maxAlpha = 1.0f
            
            val clampedLux = lux.coerceIn(minLux, maxLux)
            // Logarithmic mapping: more sensitive at low light
            val logMin = Math.log(minLux.toDouble())
            val logMax = Math.log(maxLux.toDouble())
            val logLux = Math.log(clampedLux.toDouble())
            val normalized = ((logLux - logMin) / (logMax - logMin)).toFloat()
            
            val targetLuxAlpha = minAlpha + normalized * (maxAlpha - minAlpha)
            
            // Smoothing factor (0.15 = ~2-3 seconds to reach target)
            val smoothingFactor = 0.15f
            currentLuxAlpha = (currentLuxAlpha * (1 - smoothingFactor)) + (targetLuxAlpha * smoothingFactor)
            
            // Only update view if alpha changed significantly (> 3%)
            val newAlpha = cachedBaseOpacity * currentLuxAlpha
            val currentViewAlpha = overlayView?.alpha ?: -1f
            
            if (kotlin.math.abs(newAlpha - currentViewAlpha) > 0.03f) {
                updateAlpha()
            }
        }
    }
    
    @Suppress("DEPRECATION")
    private fun showOverlay() {
        if (isShuttingDown) return
        val created = overlayView == null
        if (!created && shownInteractive == isScreenOn) {
            // Asked again by the lock-state rechecks after screen-on (ten a second) and by
            // every System UI window event: already showing, and readings bring their own events.
            return
        }
        if (created) {
            val wm = windowManager ?: return
            val inflater = LayoutInflater.from(this)
            val newView = inflater.inflate(R.layout.aod_overlay, null)
            newView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            // The overlay always draws a light-on-transparent palette, so an
            // automatic dark conversion (platform force-dark, or a vendor
            // "expanded dark mode") only inverts the value into black on the
            // always-on display. Opt the whole hierarchy out of it.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                newView.isForceDarkAllowed = false
            }

            val newParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
            )
            newParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            newParams.y = 100

            try {
                wm.addView(newView, newParams)
            } catch (e: Exception) {
                Log.stack(TAG, "overlay addView failed", e)
                return
            }
            overlayView = newView
            params = newParams
            windowReattacher.reset()
            chooseOverlayPosition()
        }
        shownInteractive = isScreenOn
        val prefs = getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        cachedBaseOpacity = prefs.getFloat("aod_opacity", 1.0f)
        val drew = updateOverlayContent(force = created, allowDozeReattach = !created && !isScreenOn)
        if (!drew) {
            applyBurnInProtection(force = true, allowDozeReattach = false)
        }
        lastPeriodicRefreshElapsed = SystemClock.elapsedRealtime()
        handler.removeCallbacks(updateRunnable)
        handler.postDelayed(updateRunnable, PERIODIC_REFRESH_MS)

        // Register light sensor with batching (reduces wakeups)
        lightSensor?.let {
            if (android.os.Build.VERSION.SDK_INT >= 19) {
                // Batch events for up to 1 second to reduce CPU wakeups
                sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL, 1000000)
            } else {
                sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
    }
    
    private fun hideOverlay() {
        // Unregister light sensor
        sensorManager?.unregisterListener(this)
        handler.removeCallbacks(updateRunnable)
        handler.removeCallbacks(eventRefreshRunnable)
        eventGate.cancel()
        windowReattacher.reset()
        drawnInputs = 0L
        lastPeriodicRefreshElapsed = 0L

        // Remove the view entirely - instant disappearance like xDrip
        val view = overlayView
        if (view != null) {
            if (view.isAttachedToWindow || view.parent != null) {
                try {
                    windowManager?.removeView(view)
                } catch (e: Exception) {}
            }
            overlayView = null
            params = null
            currentOverlayPosition = "TOP"
        }
    }

    private fun chooseOverlayPosition() {
        val prefs = getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val positions = prefs.getStringSet("aod_positions", setOf("TOP")) ?: setOf("TOP")
        val activePositions = if (positions.isNotEmpty()) positions.toList() else listOf("TOP")
        currentOverlayPosition = activePositions.random()
        burnInStep = 0
        applyBurnInOffset()
    }

    /** Walk one step around the burn-in ellipse. Called once per periodic refresh. */
    private fun advanceBurnInOffset() {
        burnInStep = (burnInStep + 1) % BURN_IN_STEPS_DP.size
        applyBurnInOffset()
    }

    private fun applyBurnInOffset() {
        val (dx, dy) = BURN_IN_STEPS_DP[burnInStep]
        val density = resources.displayMetrics.density
        xOffset = (dx * density).toInt()
        yOffset = (dy * density).toInt()
    }
    
    // Polling removed as requested
    
    private fun applyBurnInProtection(force: Boolean = false, allowDozeReattach: Boolean = false) {
        if (isShuttingDown) return
        val view = overlayView ?: return
        val p = params ?: return
        
        val prefs = getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val opacity = prefs.getFloat("aod_opacity", 1.0f)
        val textScale = prefs.getFloat("aod_text_scale", 1.0f)
        val chartScale = prefs.getFloat("aod_chart_scale", 1.5f)
        
        // Read "Positions" Set (Multi-select)
        // Default to TOP if empty or missing
        // Alignment logic
        val alignment = prefs.getString("aod_alignment", "CENTER") ?: "CENTER"
        val showChart = prefs.getBoolean("aod_show_chart", true)
        
        // Apply Opacity (combined with light sensor)
        updateAlpha()
        
        // Apply Scaling
        val glucoseImg = view.findViewById<ImageView>(R.id.notification_glucose)
        val arrowImg = view.findViewById<ImageView>(R.id.notification_arrow)
        val chartImg = view.findViewById<ImageView>(R.id.notification_chart)
        val statusText = view.findViewById<TextView>(R.id.notification_status)

        // Text/Arrow scaling is now handled during bitmap generation/textSize setting
        // to ensure high resolution. We do not scale X/Y here.
        
        // Remove View scaling to prevent blur. Dimensions are handled in bitmap generation.
        chartImg?.scaleX = 1.0f
        chartImg?.scaleY = 1.0f
        
        // Keep the root centered and only move content inside it. This avoids visible
        // whole-overlay shifting when the value width changes on the lock screen.
        val rootLayout = view.findViewById<android.widget.LinearLayout>(R.id.aod_root)
        val textContainer = view.findViewById<android.widget.LinearLayout>(R.id.aod_text_container)
        var alignGravity = Gravity.CENTER_HORIZONTAL
        val effectiveAlignment = if (showChart && alignment == "CENTER") {
            when {
                currentChartAnchorFraction < 0.38f -> "LEFT"
                currentChartAnchorFraction > 0.62f -> "RIGHT"
                else -> "CENTER"
            }
        } else {
            alignment
        }
        when(effectiveAlignment) {
            "LEFT" -> alignGravity = Gravity.START
            "CENTER" -> alignGravity = Gravity.CENTER_HORIZONTAL
            "RIGHT" -> alignGravity = Gravity.END
        }
        if (rootLayout != null) {
             rootLayout.gravity = Gravity.CENTER_HORIZONTAL
        }
        if (textContainer != null) {
            textContainer.gravity = alignGravity
        }

        // Apply Vertical Position
        var baseGravity = Gravity.CENTER_HORIZONTAL // This is WindowManager gravity
        var baseY = 0
        
        when(currentOverlayPosition) {
            "TOP" -> {
                baseGravity = baseGravity or Gravity.TOP
                baseY = 100 // Status bar clearance
            }
            "CENTER" -> {
                baseGravity = baseGravity or Gravity.CENTER_VERTICAL
                baseY = 0
            }
            "BOTTOM" -> {
                baseGravity = baseGravity or Gravity.BOTTOM
                baseY = 100 // Nav bar clearance
            }
        }
        
        p.gravity = baseGravity
        p.x = xOffset
        p.y = baseY + yOffset

        val host = windowHost ?: return
        windowReattacher.commit(
            host = host,
            view = view,
            params = p,
            isInteractive = isCurrentlyInteractive(),
            allowDozeReattach = allowDozeReattach,
            nowElapsed = SystemClock.elapsedRealtime(),
        )
    }

    /**
     * [force] draws even when the readings on screen would not change.
     * Returns true if the overlay window was committed during this call.
     */
    private fun updateOverlayContent(
        force: Boolean = false,
        allowDozeReattach: Boolean = true,
    ): Boolean {
        if (isShuttingDown) return false
        val view = overlayView ?: return false
        val usesLightPalette = resolveUsesLightPalette()
        NotificationChartDrawer.setAodUsesLightPalette(usesLightPalette)

        // 1. Fetch Data
        val endT = System.currentTimeMillis()
        val startT = endT - 3 * 60 * 60 * 1000L
        val isMmol = Applic.unit == 1
        val activeSensorSerial = NotificationHistorySource.resolveSensorSerial(
            tk.glucodata.SensorIdentity.resolveMainSensor()
        )

        var chartPoints: List<GlucosePoint>
        try {
            chartPoints = NotificationHistorySource.getDisplayHistory(startT, isMmol, activeSensorSerial)
        } catch (e: Exception) {
            chartPoints = ArrayList()
        }

        // ViewMode & Status
        var viewMode = 0
        var statusText = ""

        if (activeSensorSerial != null && SensorBluetooth.blueone != null) {
            for (cb in SensorBluetooth.mygatts()) {
                if (cb.SerialNumber != null && cb.SerialNumber == activeSensorSerial) {
                    statusText = cb.constatstatusstr
                    viewMode = tk.glucodata.CurrentDisplaySource.resolveViewModeForSensor(activeSensorSerial)
                    break
                }
            }
        }

        val prefs = getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val showSecondary = prefs.getBoolean("aod_show_secondary", false)
        // Current Value
        var glvalue = 0f
        var valStr = "---"
        var time = 0L

        val resolvedDisplay = tk.glucodata.CurrentDisplaySource.resolveCurrent(
            maxAgeMillis = tk.glucodata.Notify.glucosetimeout,
            preferredSensorId = activeSensorSerial,
            historyWindowMs = DisplayTrendSource.TREND_WINDOW_MS
        )
        if (viewMode == 0 && resolvedDisplay != null) {
            viewMode = resolvedDisplay.viewMode
        }
        val overlayChartPoints = DisplayTrendSource.augmentHistory(chartPoints, resolvedDisplay, activeSensorSerial, startT)
        currentChartAnchorFraction = estimateChartAnchorFraction(overlayChartPoints, startT, endT)
        val hasCalibration = tk.glucodata.NightscoutCalibration.hasCalibrationForViewMode(activeSensorSerial, viewMode)
        // Same freshness rule as the dashboard hero and the ongoing notification: past
        // glucosetimeout the number and arrow give way to "No new value since …", while
        // the chart keeps the history.
        val dataState = tk.glucodata.DisplayDataState.resolve(
            sensorPresent = !activeSensorSerial.isNullOrBlank(),
            currentTimestampMillis = resolvedDisplay?.timeMillis ?: 0L,
            latestHistoryTimestampMillis = overlayChartPoints.lastOrNull()?.timestamp ?: 0L
        )
        if (dataState.isFresh) {
            tk.glucodata.GlucoseUpdateBroadcaster.armFreshnessDeadline(dataState.latestTimestampMillis)
        }
        if (dataState.isFresh && resolvedDisplay != null) {
            time = resolvedDisplay.timeMillis
            glvalue = resolvedDisplay.primaryValue
            valStr = if (showSecondary) resolvedDisplay.fullFormatted else resolvedDisplay.primaryStr
        } else if (dataState.isFresh && overlayChartPoints.isNotEmpty()) {
            val p = overlayChartPoints[overlayChartPoints.size - 1]
            glvalue = p.value
            valStr = if (isMmol) String.format(Locale.getDefault(), "%.1f", glvalue)
            else String.format(Locale.getDefault(), "%.0f", glvalue)
        }

        // The chart keeps every reading; the arrow ends at the one shown.
        val displayRate = DisplayTrendSource.resolveArrowRate(
            DisplayTrendSource.endingAtShown(overlayChartPoints, resolvedDisplay), resolvedDisplay, viewMode, isMmol
        )

        val glucoseColor = NotificationChartDrawer.getGlucoseColor(this, glvalue, isMmol)
        val peerCurrents = NotificationMultiSensorSource.peerCurrents(
            tk.glucodata.Notify.glucosetimeout,
            activeSensorSerial
        )
        peerCurrents.forEach { peer ->
            peer.snapshot?.let { tk.glucodata.GlucoseUpdateBroadcaster.armFreshnessDeadline(it.timeMillis) }
        }
        val peerValueItems = NotificationMultiSensorSource.valueItems(peerCurrents)
        val leadingPeer = peerValueItems.firstOrNull().takeUnless { dataState.isFresh }
        val trailingPeers = if (leadingPeer == null) peerValueItems else peerValueItems.drop(1)
        // The large value and arrow now belong to the peer. An unqualified stale
        // message underneath would appear to be about that fresh reading.
        val staleStatus = if (dataState.isStale && leadingPeer == null) {
            Notify.staleReadingStatus(dataState.latestTimestampMillis)
        } else {
            null
        }
        // Match the dashboard: tint the primary value/arrow with its identity color.
        val primaryDisplayColor = if (leadingPeer != null) {
            leadingPeer.color
        } else if (peerValueItems.isNotEmpty()) {
            tk.glucodata.SensorVisuals.blendArgb(
                glucoseColor,
                tk.glucodata.SensorVisuals.colorArgb(activeSensorSerial),
                tk.glucodata.SensorVisuals.PRIMARY_TEXT_BLEND
            )
        } else {
            glucoseColor
        }

        // Draw Components
        val fontSource = prefs.getString("aod_font_source", "APP") ?: "APP"
        val fontWeight = prefs.getInt("aod_font_weight", 400)
        val textScale = prefs.getFloat("aod_text_scale", 1.5f)
        val chartScale = prefs.getFloat("aod_chart_scale", 1.5f) // Fetch chart scale too
        val useSystemFont = fontSource == "SYSTEM"
        
        // Arrow Settings
        val showArrow = prefs.getBoolean("aod_show_arrow", true)
        val arrowScale = prefs.getFloat("aod_arrow_scale", 2.0f)
        // Multi-sensor: arrows render inline next to each value; the external
        // arrow view would visually attach to the last peer value otherwise.
        val inlineMultiArrows = showArrow && trailingPeers.isNotEmpty()
        val leadingRate = leadingPeer?.rate ?: displayRate

        val deltaText = tk.glucodata.DisplayDeltaSource.format(
            dataState.isFresh && prefs.getBoolean(tk.glucodata.DisplayDeltaSource.AOD_ENABLED, false),
            chartPoints, activeSensorSerial, resolvedDisplay?.timeMillis ?: 0L, viewMode, isMmol,
            prefs.getInt(tk.glucodata.DisplayDeltaSource.INTERVAL, tk.glucodata.GlucoseDelta.DEFAULT_INTERVAL_MINUTES),
            endT, Notify.glucosetimeout
        )
        val showChart = prefs.getBoolean("aod_show_chart", true)
        val peerChartSeries = if (showChart) {
            NotificationMultiSensorSource.peerSeries(peerCurrents, startT, isMmol)
        } else {
            emptyList()
        }
        // The same resolved model as the notification and the dashboard —
        // values, ownership, lanes decided once — so the always-on display
        // cannot disagree with them about a minute already shown.
        val chartModel = if (showChart) {
            tk.glucodata.NotificationChartModelSource.build(
                this, overlayChartPoints, activeSensorSerial, viewMode, hasCalibration, peerChartSeries, startT
            )
        } else {
            null
        }

        // Everything below is drawing: text bitmaps, a chart larger than the screen, its
        // upload and a window relayout. Settings are not compared; they redraw by force.
        val inputs = tk.glucodata.NotificationFingerprint()
            .add(valStr).add(primaryDisplayColor.toLong()).add(glucoseColor.toLong())
            .add(leadingRate).add(usesLightPalette).add(isMmol).add(viewMode.toLong())
            .add(hasCalibration).add(dataState.isFresh).add(staleStatus).add(deltaText)
            .add(activeSensorSerial).add(tk.glucodata.JournalSnapshotAccess.revision)
            .add(tk.glucodata.JournalSnapshotAccess.forecastJournalReady.value)
            .also { hash ->
                peerValueItems.forEach { hash.add(it.text).add(it.color.toLong()).add(it.rate) }
                if (showChart) {
                    hash.addPoints(overlayChartPoints, isMmol).addModel(chartModel, isMmol)
                    peerChartSeries.forEach { hash.add(it.sensorId).addPoints(it.points, isMmol) }
                }
            }.value()
        val drawNow = SystemClock.elapsedRealtime()
        if (!force && inputs == drawnInputs && drawNow - drawnAtElapsed < UNCHANGED_REDRAW_MS) {
            if (windowReattacher.isPendingRecovery(view)) {
                applyBurnInProtection(allowDozeReattach = false)
                return true
            }
            return false
        }
        drawnInputs = inputs
        drawnAtElapsed = drawNow
        BatteryTrace.bump("aod.overlay.draw", logEvery = 20L)

        // Use textScale here for high-res bitmap generation
        val textBitmap = NotificationChartDrawer.drawMultiGlucoseText(
            this,
            leadingPeer?.text ?: valStr,
            primaryDisplayColor,
            trailingPeers,
            textScale,
            fontWeight,
            useSystemFont,
            if (inlineMultiArrows) leadingRate else Float.NaN,
            isMmol,
            1.0f
        )
        val textImg = view.findViewById<ImageView>(R.id.notification_glucose)
        textImg?.setImageBitmap(textBitmap)
        textImg?.visibility = if (staleStatus == null) View.VISIBLE else View.GONE

        val deltaImg = view.findViewById<ImageView>(R.id.aod_delta)
        deltaImg?.visibility = if (deltaText.isNotEmpty()) View.VISIBLE else View.GONE
        if (deltaText.isNotEmpty()) {
            deltaImg?.setImageBitmap(NotificationChartDrawer.drawGlucoseText(
                this, "Δ $deltaText", primaryDisplayColor, textScale * 0.5f, fontWeight, useSystemFont
            ))
        }

        // Pass combined scale to arrow
        val arrowImg = view.findViewById<ImageView>(R.id.notification_arrow)
        if (showArrow && !inlineMultiArrows && (dataState.isFresh || leadingPeer != null)) {
            val arrowBitmap = NotificationChartDrawer.drawArrow(
                this,
                leadingRate,
                isMmol,
                if (leadingPeer != null) primaryDisplayColor else glucoseColor,
                textScale * arrowScale
            )
            arrowImg?.setImageBitmap(arrowBitmap)
            // Space before the arrow follows the value's size (a fixed 8dp shrank to a
            // sliver at large AOD text): the same em as inline arrows.
            (arrowImg?.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                val gap = Math.round(textBitmap.height * 22f / 28f * NotificationChartDrawer.ARROW_GAP_EM)
                if (lp.marginStart != gap) {
                    lp.marginStart = gap
                    arrowImg.layoutParams = lp
                }
            }
            arrowImg?.visibility = View.VISIBLE
        } else {
            arrowImg?.visibility = View.GONE
        }

        val chartImg = view.findViewById<ImageView>(R.id.notification_chart)

        if (showChart) {
            val dm = resources.displayMetrics
            val baseChartHeightPx = (200 * dm.density).toInt()
            val renderWidth = (dm.widthPixels * 1.5f).toInt()
            val renderHeight = (baseChartHeightPx * 1.5f).toInt()
            val chartBitmap = NotificationChartDrawer.drawChartWithPrediction(
                this,
                overlayChartPoints,
                renderWidth,
                renderHeight,
                isMmol,
                viewMode,
                true,
                hasCalibration,
                false,
                activeSensorSerial,
                peerChartSeries,
                chartModel
            )
            if (chartImg != null) {
                chartImg.layoutParams = chartImg.layoutParams?.also { params ->
                    params.height = (baseChartHeightPx * chartScale).toInt()
                }
                chartImg.setImageBitmap(chartBitmap)
                chartImg.visibility = View.VISIBLE
            }
        } else {
             chartImg?.visibility = View.GONE
        }

        val statusView = view.findViewById<TextView>(R.id.notification_status)
        if (statusView != null) {
            // Apply Scaling
            statusView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f * textScale)

            if (staleStatus != null) {
                statusView.text = staleStatus
                statusView.setTextColor(
                    if (usesLightPalette) android.graphics.Color.WHITE else android.graphics.Color.BLACK
                )
                statusView.visibility = View.VISIBLE
            } else {
                statusView.visibility = View.GONE
                statusView.text = statusText
            }
        }
        applyBurnInProtection(allowDozeReattach = allowDozeReattach)
        return true
    }

    private fun estimateChartAnchorFraction(points: List<GlucosePoint>, startT: Long, endT: Long): Float {
        if (points.isEmpty() || endT <= startT) {
            return 0.5f
        }
        val latestTimestamp = points.maxOf { it.timestamp }
        return ((latestTimestamp - startT).toFloat() / (endT - startT).toFloat()).coerceIn(0f, 1f)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (isShuttingDown) return
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val packageName = event.packageName?.toString()
            if (isScreenOn && packageName != null && !isLockscreenPackage(packageName)) {
                isLocked = false
                cancelQuickLockCheck()
                updateVisibility()
            } else {
                checkAndUpdateLockState()
            }
        }
    }

    private fun teardown() {
        isShuttingDown = true
        cancelQuickLockCheck()
        hideOverlay()
        serviceScope.cancel()
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(screenStateReceiver)
            } catch (e: Exception) {}
            isReceiverRegistered = false
        }
    }

    override fun onInterrupt() {
        // Android can interrupt accessibility feedback while keeping the service bound.
        // Hide the current overlay and clear transient timers/recovery state, but keep
        // receivers and coroutines active so the overlay can resume on the next lock/event.
        cancelQuickLockCheck()
        hideOverlay()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun isLockscreenPackage(packageName: String): Boolean {
        return packageName == "com.android.systemui" || packageName.contains("systemui")
    }
    
    private fun updateAlpha() {
        val view = overlayView ?: return
        view.alpha = cachedBaseOpacity * currentLuxAlpha
    }
    


    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
