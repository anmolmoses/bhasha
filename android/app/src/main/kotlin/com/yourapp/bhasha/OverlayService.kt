package com.yourapp.bhasha

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.*
import android.widget.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File

class OverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var floatingView: TextView? = null
    private var statusBubble: View? = null
    private var statusText: TextView? = null
    private var processingBubble: View? = null
    private var undoView: View? = null
    private var undoTimeout: Runnable? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    /** The language chip that rides under the bubble. */
    private var languageChip: TextView? = null
    private var chipParams: WindowManager.LayoutParams? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var statusParams: WindowManager.LayoutParams? = null
    private var undoParams: WindowManager.LayoutParams? = null

    /** Double-tap detection for screen translation. */
    private var lastTapAt = 0L
    private var pendingSingleTap: Runnable? = null

    private val voiceCapture by lazy { VoiceCaptureManager(this) }
    private var holdRunnable: Runnable? = null
    private var gestureConsumed = false

    companion object {
        private const val CHANNEL_ID = "BhashaOverlayChannel"
        private const val NOTIFICATION_ID = 1

        /** How long the button must be held before capture starts. */
        private const val HOLD_THRESHOLD_MS = 350L

        /** How long the undo pill stays available after a replacement. */
        private const val UNDO_WINDOW_MS = 8000L

        private var currentActionType: String = "translate"
        private var instance: OverlayService? = null

        fun updateActionType(actionType: String) {
            currentActionType = actionType
        }

        fun getCurrentActionType(): String {
            return currentActionType
        }

        fun setCaptureUiHidden(hidden: Boolean) {
            instance?.mainHandler?.post { instance?.applyCaptureUiHidden(hidden) }
        }

        /** Redraws the chip after the language pair changes anywhere. */
        fun refreshLanguageChip() {
            instance?.mainHandler?.post { instance?.updateLanguageChip() }
        }

        /** Applies a Settings change without restarting the running bubble. */
        fun updateHoldToSpeakEnabled(enabled: Boolean) {
            instance?.mainHandler?.post {
                instance?.applyHoldToSpeakEnabled(enabled)
            }
        }

        /** Confirms a pick made from the panel, over the app they are in. */
        fun announceLanguage() {
            val service = instance ?: return
            service.mainHandler.post {
                ScreenTranslationOverlayController.showMessage(
                    service,
                    service.languageSummary(),
                )
            }
        }

        fun onScreenCaptureReady(jpegBase64: String) {
            instance?.mainHandler?.post {
                instance?.applyCaptureUiHidden(false)
                instance?.translateCapturedScreen(jpegBase64)
            }
        }

        fun onScreenCaptureError(message: String) {
            instance?.mainHandler?.post {
                instance?.applyCaptureUiHidden(false)
                instance?.hideProcessingBubble()
                if (message != "Screen capture was cancelled.") {
                    ScreenTranslationOverlayController.showMessage(
                        instance ?: return@post,
                        message,
                    )
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            OverlayPreferences.setEnabled(this, false)
            stopSelf()
            return
        }
        instance = this
        createNotificationChannel()
        startAsOverlayService()
        createFloatingButton()
        createLanguageChip()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            OverlayPreferences.setEnabled(this, false)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // A successfully running service is authoritative. This also migrates
        // parents who enabled the bubble before the preference existed.
        OverlayPreferences.setEnabled(this, true)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Bhasha Quick Translate",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Tap to translate, hold to speak"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Bhasha Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    /**
     * The service runs as `specialUse` normally and adds the `microphone` type
     * only while recording.
     *
     * It has to be done in this order: declaring the microphone type up front
     * would make `startForeground` throw on a device where the parent has not
     * granted RECORD_AUDIO yet, killing the bubble before they ever reach the
     * permission prompt.
     */
    private fun startAsOverlayService() {
        val notificationKey = if (BhashaChannel.isHoldToSpeakEnabled()) {
            "notification_idle"
        } else {
            "notification_idle_no_voice"
        }
        val notification = createNotification(str(notificationKey))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun str(key: String): String = OverlayStrings.get(this, key)

    private fun addMicrophoneServiceType() {
        val notification = createNotification(str("notification_listening"))
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            else -> startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createFloatingButton() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val displayMetrics = resources.displayMetrics

        val button = TextView(this).apply {
            text = idleButtonLabel()
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = createCircleBackground()
            elevation = 10f
            setPadding(0, 0, 0, 0)
            contentDescription = "Bhasha quick translate"
        }

        val size = (60 * displayMetrics.density).toInt()
        val savedPosition = OverlayPreferences.position(this)
        val params = WindowManager.LayoutParams(
            size,
            size,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = savedPosition?.first ?: (16 * displayMetrics.density).toInt()
            y = savedPosition?.second ?: (160 * displayMetrics.density).toInt()
        }
        constrainBubble(params, size)
        bubbleParams = params

        // Make draggable. The bubble is never dismissed by a drag: a parent
        // can disable it explicitly in Bhasha settings.
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        val dragSlop = 10 * displayMetrics.density

        button.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    gestureConsumed = false
                    scheduleHold()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val movedX = kotlin.math.abs(event.rawX - initialTouchX)
                    val movedY = kotlin.math.abs(event.rawY - initialTouchY)

                    // While recording the button stays put: small hand movements
                    // during speech must not turn into a drag or a dismiss.
                    if (voiceCapture.isRecording) return@setOnTouchListener true

                    if (movedX > dragSlop || movedY > dragSlop) {
                        cancelHold()
                    }

                    params.x = initialX + (initialTouchX - event.rawX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    constrainBubble(params, size)

                    windowManager?.updateViewLayout(button, params)
                    positionAttachedViews()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    cancelHold()

                    // Reset visual state
                    view.alpha = 1f
                    view.scaleX = 1f
                    view.scaleY = 1f

                    if (voiceCapture.isRecording) {
                        finishVoiceCapture()
                        return@setOnTouchListener true
                    }
                    if (gestureConsumed) return@setOnTouchListener true

                    val deltaX = kotlin.math.abs(event.rawX - initialTouchX)
                    val deltaY = kotlin.math.abs(event.rawY - initialTouchY)

                    if (deltaX < dragSlop && deltaY < dragSlop) {
                        // It's a click, not a drag
                        handleTap()
                    } else {
                        snapBubbleToEdge(params, size)
                        windowManager?.updateViewLayout(button, params)
                        positionAttachedViews()
                        OverlayPreferences.setPosition(this, params.x, params.y)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelHold()
                    if (voiceCapture.isRecording) {
                        abortVoiceCapture(str("cancelled"))
                    }
                    true
                }
                else -> false
            }
        }

        windowManager?.addView(button, params)
        floatingView = button
    }

    private fun constrainBubble(params: WindowManager.LayoutParams, size: Int) {
        val metrics = resources.displayMetrics
        params.x = params.x.coerceIn(0, (metrics.widthPixels - size).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (metrics.heightPixels - size).coerceAtLeast(0))
    }

    private fun snapBubbleToEdge(params: WindowManager.LayoutParams, size: Int) {
        val maxX = (resources.displayMetrics.widthPixels - size).coerceAtLeast(0)
        params.x = if (params.x < maxX / 2) 0 else maxX
        constrainBubble(params, size)
    }

    private fun idleButtonLabel(): String = when (getCurrentActionType()) {
        "grammar" -> "G"
        else -> "T"
    }

    // ---------------------------------------------------------------------
    // Language chip
    // ---------------------------------------------------------------------

    /**
     * A second, smaller view pinned under the bubble.
     *
     * It carries its own touch target because the bubble's tap, double tap and
     * long press are already the three actions; there is no fourth gesture
     * left to spend on switching language. Being always visible also answers
     * the question that used to send parents into Settings in the first place,
     * which is simply *what language am I on right now*.
     */
    private fun createLanguageChip() {
        val density = resources.displayMetrics.density

        val chip = TextView(this).apply {
            text = languageChipLabel()
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12 * density
                setColor(Color.parseColor("#2D3748"))
            }
            elevation = 10f
            setPadding(
                (8 * density).toInt(),
                (4 * density).toInt(),
                (8 * density).toInt(),
                (4 * density).toInt(),
            )
            contentDescription = "Change translation language"
            setOnClickListener { LanguagePanelController.toggle(this@OverlayService) }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
        }

        chipParams = params
        windowManager?.addView(chip, params)
        languageChip = chip
        positionLanguageChip()
        chip.post { positionLanguageChip() }
    }

    /**
     * Keeps the chip beside the bubble and switches sides near a screen edge.
     * It never occupies the bubble's touch target.
     */
    private fun positionLanguageChip() {
        val chip = languageChip ?: return
        val params = chipParams ?: return
        val bubble = bubbleParams ?: return
        val density = resources.displayMetrics.density
        val bubbleSize = (60 * density).toInt()
        val chipWidth = chip.measuredWidth.takeIf { it > 0 } ?: (72 * density).toInt()
        val chipHeight = (22 * density).toInt()
        val gap = (8 * density).toInt()
        val screenWidth = resources.displayMetrics.widthPixels

        val bubbleIsOnRight = bubble.x < (screenWidth - bubbleSize) / 2
        params.x = if (bubbleIsOnRight) {
            bubble.x + bubbleSize + gap
        } else {
            (bubble.x - chipWidth - gap).coerceAtLeast(0)
        }
        params.y = (bubble.y + (bubbleSize - chipHeight) / 2).coerceAtLeast(0)

        try {
            windowManager?.updateViewLayout(chip, params)
        } catch (_: IllegalArgumentException) {
            // The chip was already torn down.
        }
    }

    private fun positionAttachedViews() {
        positionLanguageChip()
        statusBubble?.let { view ->
            statusParams?.let { params -> positionTransientView(view, params) }
        }
        undoView?.let { view ->
            undoParams?.let { params -> positionTransientView(view, params) }
        }
    }

    /** Places temporary feedback above or below the bubble without covering it. */
    private fun positionTransientView(view: View, params: WindowManager.LayoutParams) {
        val bubble = bubbleParams ?: return
        val density = resources.displayMetrics.density
        val bubbleSize = (60 * density).toInt()
        val gap = (10 * density).toInt()
        val estimatedHeight = view.measuredHeight.takeIf { it > 0 } ?: (48 * density).toInt()
        val screenHeight = resources.displayMetrics.heightPixels
        val below = bubble.y + bubbleSize + gap

        params.x = bubble.x
        params.y = if (below + estimatedHeight <= screenHeight) {
            below
        } else {
            (bubble.y - estimatedHeight - gap).coerceAtLeast(0)
        }
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (_: IllegalArgumentException) {
            // The transient view was already torn down.
        }
    }

    private fun updateLanguageChip() {
        languageChip?.text = languageChipLabel()
        positionLanguageChip()
    }

    /**
     * Takes every piece of Bhasha's own UI off screen for the duration of a
     * screen capture, so the screenshot is of the app underneath and not of us.
     */
    private fun applyCaptureUiHidden(hidden: Boolean) {
        val visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        floatingView?.visibility = visibility
        languageChip?.visibility = visibility
        if (hidden) {
            LanguagePanelController.dismiss()
            hideProcessingBubble()
        }
    }

    /** `KN⇄EN` while auto-flip is on, `→EN` when the direction is fixed. */
    private fun languageChipLabel(): String {
        val pair = BhashaChannel.languagePair()
        if (pair.isUnset) return "··"
        return if (pair.autoFlip) {
            "${shortLabelFor(pair.sourceName)}⇄${shortLabelFor(pair.targetName)}"
        } else {
            "→${shortLabelFor(pair.targetName)}"
        }
    }

    private fun shortLabelFor(name: String): String =
        BhashaChannel.languageCatalog()
            .firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?.shortLabel
            ?: name.take(2).uppercase()

    /** Parent-facing sentence for the pair, shown after a pick. */
    private fun languageSummary(): String {
        val pair = BhashaChannel.languagePair()
        if (pair.isUnset) return "Language updated."
        return if (pair.autoFlip) {
            "${pair.sourceName} ⇄ ${pair.targetName} · Bhasha picks the direction"
        } else {
            "Translating into ${pair.targetName}"
        }
    }

    private fun createCircleBackground(): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            colors = intArrayOf(
                Color.parseColor("#5E72E4"),  // Blue gradient
                Color.parseColor("#825EE4")
            )
            gradientType = GradientDrawable.LINEAR_GRADIENT
        }
    }

    private fun createRecordingBackground(): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            colors = intArrayOf(
                Color.parseColor("#F5365C"),  // Red: recording
                Color.parseColor("#F56036")
            )
            gradientType = GradientDrawable.LINEAR_GRADIENT
        }
    }

    // ---------------------------------------------------------------------
    // Hold to speak
    // ---------------------------------------------------------------------

    private fun scheduleHold() {
        cancelHold()
        val runnable = Runnable {
            if (BhashaChannel.isHoldToSpeakEnabled()) {
                beginVoiceCapture()
            } else {
                holdRunnable = null
                gestureConsumed = true
                showToast(str("hold_to_speak_disabled"))
            }
        }
        holdRunnable = runnable
        mainHandler.postDelayed(runnable, HOLD_THRESHOLD_MS)
    }

    private fun cancelHold() {
        holdRunnable?.let { mainHandler.removeCallbacks(it) }
        holdRunnable = null
    }

    /**
     * HOLD-TO-SPEAK WORKFLOW
     * 1. Record the parent's voice while the button is held
     * 2. Send the audio to Dart, which transcribes it and translates it into
     *    the language selected in the Bhasha app
     * 3. Insert the translation into the focused composer
     */
    private fun beginVoiceCapture() {
        holdRunnable = null
        hideUndo()

        if (!BhashaChannel.isHoldToSpeakEnabled()) {
            gestureConsumed = true
            showToast(str("hold_to_speak_disabled"))
            return
        }

        if (BhashaAccessibilityService.getInstance() == null) {
            gestureConsumed = true
            showToast(str("enable_accessibility"))
            openAccessibilitySettings()
            return
        }

        if (!hasMicPermission()) {
            gestureConsumed = true
            showToast(str("allow_microphone"))
            openAppForMicPermission()
            return
        }

        val started = voiceCapture.start(object : VoiceCaptureManager.Listener {
            override fun onElapsed(millis: Long) {
                updateRecordingStatus(millis)
            }

            override fun onMaxDurationReached() {
                // Never silently discard speech: stop and translate what we have.
                showToast(str("limit_reached"))
                finishVoiceCapture()
            }
        })

        if (!started) {
            gestureConsumed = true
            showToast(str("mic_failed"))
            return
        }

        addMicrophoneServiceType()
        vibrate(30)
        floatingView?.apply {
            text = "●"
            background = createRecordingBackground()
        }
        // Nothing but the recording state should be competing for attention
        // while they are speaking.
        languageChip?.visibility = View.GONE
        showStatus(str("listening_speak_now"), spinner = false)
    }

    private fun updateRecordingStatus(millis: Long) {
        val remaining = ((VoiceCaptureManager.MAX_DURATION_MS - millis) / 1000).coerceAtLeast(0)
        val message = if (millis >= VoiceCaptureManager.WARN_AFTER_MS) {
            str("listening_remaining").format(remaining)
        } else {
            str("listening_elapsed").format(millis / 1000)
        }
        statusText?.text = message
    }

    private fun finishVoiceCapture() {
        val audio = voiceCapture.stop()
        restoreIdleButton()
        vibrate(20)

        if (audio == null) {
            hideStatus()
            showToast(str("hold_while_speaking"))
            return
        }

        // Rebuild rather than retitle: the listening pill has no spinner, and
        // the parent needs to see that something is now in flight.
        hideStatus()
        showStatus(str("translating_speech"), spinner = true)
        BhashaChannel.processOverlayAction(
            action = "voice_translate",
            text = "",
            audioPath = audio.path
        ) { success, data, error ->
            mainHandler.post {
                // Delete on every path — success, failure, and malformed reply
                // alike. Recorded speech must never outlive the request.
                deleteQuietly(audio)
                hideStatus()

                val resultText = data?.get("resultText") as? String
                if (success && !resultText.isNullOrBlank()) {
                    val accessibilityService = BhashaAccessibilityService.getInstance()
                    // Snapshot what the field held before the insert, so undo
                    // can put exactly that back (possibly nothing).
                    val before = accessibilityService?.getTextFromFocusedField()
                    val inserted =
                        accessibilityService?.insertTextInFocusedField(resultText) == true
                    if (inserted) {
                        showToast(str("added_to_message"))
                        showUndo(before ?: "")
                    } else {
                        showToast(str("tap_message_box"))
                    }
                } else {
                    showToast("✗ ${error ?: str("voice_failed")}")
                }
            }
        }
    }

    private fun abortVoiceCapture(reason: String) {
        voiceCapture.cancel()
        restoreIdleButton()
        hideStatus()
        showToast(reason)
    }

    private fun applyHoldToSpeakEnabled(enabled: Boolean) {
        if (!enabled) {
            cancelHold()
            if (voiceCapture.isRecording) {
                abortVoiceCapture(str("hold_to_speak_disabled"))
                return
            }
        }
        startAsOverlayService()
    }

    private fun restoreIdleButton() {
        startAsOverlayService()
        floatingView?.apply {
            text = idleButtonLabel()
            background = createCircleBackground()
        }
        languageChip?.visibility = View.VISIBLE
        updateLanguageChip()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * A service cannot show a runtime-permission dialog, so send the parent to
     * the app, which asks for the microphone on resume.
     */
    private fun openAppForMicPermission() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(MainActivity.EXTRA_REQUEST_MIC_PERMISSION, true)
        }
        startActivity(intent)
    }

    private fun deleteQuietly(file: File) {
        try {
            if (file.exists()) file.delete()
        } catch (e: SecurityException) {
            // Cache files are cleaned up by the system if this ever fails.
        }
    }

    private fun vibrate(millis: Long) {
        val vibrator = ContextCompat.getSystemService(this, Vibrator::class.java) ?: return
        if (!vibrator.hasVibrator()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(
                VibrationEffect.createOneShot(millis, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(millis)
        }
    }

    // ---------------------------------------------------------------------
    // Tap to translate the field
    // ---------------------------------------------------------------------

    /**
     * ONE-CLICK ACTION WORKFLOW
     * 1. Get text from focused input field (via accessibility service)
     * 2. Send to Flutter for processing (translation or grammar check)
     * 3. Replace text back in the input field
     * 4. Show success toast
     */
    private fun performOverlayAction() {
        val accessibilityService = BhashaAccessibilityService.getInstance()

        if (accessibilityService == null) {
            showToast(str("enable_accessibility"))
            openAccessibilitySettings()
            return
        }

        val actionType = getCurrentActionType()
        hideUndo()

        // Step 1: Get text from focused field
        val originalText = accessibilityService.getTextFromFocusedField()

        if (originalText.isNullOrEmpty()) {
            showToast(str("no_text_found"))
            return
        }

        // Show loading state
        showStatus(
            if (actionType == "grammar") str("checking_grammar") else str("translating"),
            spinner = true
        )

        // Step 2: Send to Flutter for processing.
        // Routed through the process-scoped engine, so this works even though
        // MainActivity is almost certainly destroyed by now.
        BhashaChannel.processOverlayAction(
            action = actionType,
            text = originalText
        ) { success, data, error ->
            mainHandler.post {
                hideStatus()

                if (success && data != null) {
                    val resultText = data["resultText"] as? String
                    if (resultText != null) {
                        // Step 3: Replace text in field
                        val replaced = accessibilityService.replaceTextInFocusedField(resultText)
                        if (replaced) {
                            val successMsg = if (actionType == "grammar") str("grammar_checked") else str("translated")
                            showToast(successMsg)
                            // A replacement destroys what the parent typed;
                            // give them a window to take it back.
                            showUndo(originalText)
                        } else {
                            showToast(str("couldnt_replace"))
                        }
                    } else {
                        val failMsg = if (actionType == "grammar") str("grammar_failed") else str("translation_failed")
                        showToast("✗ $failMsg")
                    }
                } else {
                    val failMsg = if (actionType == "grammar") str("grammar_failed") else str("translation_failed")
                    showToast("✗ ${error ?: failMsg}")
                }
            }
        }
    }

    private fun openAccessibilitySettings() {
        try {
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            // Fallback - open main settings
            val intent = Intent(android.provider.Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------------
    // Status pill
    // ---------------------------------------------------------------------

    /** Shows, or updates in place, the pill next to the bubble. */
    private fun showStatus(message: String, spinner: Boolean) {
        if (statusBubble != null) {
            statusText?.text = message
            return
        }

        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 48f
                setColor(Color.parseColor("#2D3748"))
            }
            elevation = 8f
            setPadding(32, 24, 32, 24)
        }

        if (spinner) {
            val progressBar = ProgressBar(this).apply {
                val size = (24 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size)
                indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            }
            bubble.addView(progressBar)
        }

        val text = TextView(this).apply {
            this.text = message
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setPadding(if (spinner) 24 else 0, 0, 0, 0)
        }

        bubble.addView(text)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 180
            y = 200
        }

        windowManager?.addView(bubble, params)
        statusBubble = bubble
        statusText = text
        statusParams = params
        positionTransientView(bubble, params)
        bubble.post { positionTransientView(bubble, params) }
    }

    private fun hideStatus() {
        statusBubble?.let {
            windowManager?.removeView(it)
        }
        statusBubble = null
        statusText = null
        statusParams = null
    }

    // ---------------------------------------------------------------------
    // Undo pill
    // ---------------------------------------------------------------------

    /**
     * Offers to put [restoreText] back into the focused field.
     *
     * A tap-to-translate that replaced the wrong thing must be recoverable:
     * the pill sits under the bubble for [UNDO_WINDOW_MS], restores the exact
     * pre-action text on tap (including "nothing", after a voice insert into
     * an empty composer), and then gets out of the way.
     */
    private fun showUndo(restoreText: String) {
        hideUndo()

        val pill = Button(this).apply {
            text = str("undo")
            textSize = 13f
            isAllCaps = false
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 48f
                setColor(Color.parseColor("#2D3748"))
            }
            stateListAnimator = null
            elevation = 8f
            setPadding(40, 8, 40, 8)
            setOnClickListener {
                val service = BhashaAccessibilityService.getInstance()
                val restored = service?.replaceTextInFocusedField(restoreText) == true
                showToast(if (restored) str("restored") else str("restore_failed"))
                hideUndo()
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            // Touchable (unlike the status pill): the whole point is the tap.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 20
            // Just below the bubble's default spot so it reads as "about what
            // the bubble just did".
            y = 200 + (64 * resources.displayMetrics.density).toInt()
        }

        windowManager?.addView(pill, params)
        undoView = pill
        undoParams = params
        positionTransientView(pill, params)
        pill.post { positionTransientView(pill, params) }

        val timeout = Runnable { hideUndo() }
        undoTimeout = timeout
        mainHandler.postDelayed(timeout, UNDO_WINDOW_MS)
    }

    private fun hideUndo() {
        undoTimeout?.let { mainHandler.removeCallbacks(it) }
        undoTimeout = null
        undoView?.let {
            windowManager?.removeView(it)
        }
        undoView = null
        undoParams = null
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        cancelHold()
        if (voiceCapture.isRecording) {
            voiceCapture.cancel()
        }
        floatingView?.let {
            windowManager?.removeView(it)
        }
        floatingView = null
        languageChip?.let {
            windowManager?.removeView(it)
        }
        languageChip = null
        chipParams = null
        bubbleParams = null
        LanguagePanelController.dismiss()
        hideStatus()
        hideUndo()
    }

    // ---------------------------------------------------------------------
    // Double tap to translate the whole screen
    // ---------------------------------------------------------------------

    /**
     * A single tap runs the usual translate/grammar action, but only after the
     * double-tap window closes, so a double tap is not also seen as a tap.
     */
    private fun handleTap() {
        // With the picker open the bubble is a way out of it, not a way to
        // start an action the parent has not chosen a language for yet.
        if (LanguagePanelController.isVisible()) {
            LanguagePanelController.dismiss()
            return
        }

        val timeout = ViewConfiguration.getDoubleTapTimeout().toLong()
        val now = SystemClock.uptimeMillis()
        val pending = pendingSingleTap

        if (pending != null && now - lastTapAt <= timeout) {
            mainHandler.removeCallbacks(pending)
            pendingSingleTap = null
            lastTapAt = 0L
            performScreenTranslation()
            return
        }

        lastTapAt = now
        val runnable = Runnable {
            pendingSingleTap = null
            performOverlayAction()
        }
        pendingSingleTap = runnable
        mainHandler.postDelayed(runnable, timeout)
    }

    private fun performScreenTranslation() {
        if (!BhashaChannel.isScreenTranslationEnabled()) {
            showToast("Enable Double-tap screen translation in Bhasha Settings.")
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            return
        }
        if (ScreenTranslationOverlayController.isVisible()) {
            ScreenTranslationOverlayController.dismiss()
            return
        }

        // Prefer reading the screen through accessibility: it is exact, needs
        // no screen-capture prompt, and is the only path that works on a
        // WhatsApp chat, whose wallpaper defeats the OCR model's layout
        // detection. Fall back to Sarvam Vision when the tree gives us nothing.
        if (translateScreenViaAccessibility()) return

        try {
            startActivity(
                Intent(this, ScreenCapturePermissionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        } catch (_: Exception) {
            showToast("Could not open Android screen capture.")
        }
    }

    /**
     * Reads the foreground app's text from the accessibility tree and
     * translates it. Returns false when nothing usable was found, so the
     * caller can fall back to the screenshot path.
     */
    private fun translateScreenViaAccessibility(): Boolean {
        val service = BhashaAccessibilityService.getInstance() ?: return false
        val nodes = service.collectScreenTextNodes()
        if (nodes.isEmpty()) return false

        // Must be the full display bounds, matching what the overlay draws
        // against. displayMetrics excludes the system bars, and normalising
        // with it while denormalising with the window bounds shifts every
        // label down the screen.
        val metricsManager =
            getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                metricsManager.currentWindowMetrics.bounds
            } else {
                @Suppress("DEPRECATION")
                android.graphics.Rect(
                    0,
                    0,
                    resources.displayMetrics.widthPixels,
                    resources.displayMetrics.heightPixels,
                )
            }
        val screenWidth = bounds.width().toFloat()
        val screenHeight = bounds.height().toFloat()
        if (screenWidth <= 0f || screenHeight <= 0f) return false

        // The overlay draws against a 0-1000 canvas, matching the OCR path.
        val blocks = nodes.mapNotNull { node ->
            val bounds = node.bounds
            val width = bounds.width() / screenWidth * 1000f
            val height = bounds.height() / screenHeight * 1000f
            if (width <= 0f || height <= 0f) return@mapNotNull null
            hashMapOf<String, Any?>(
                "text" to node.text,
                "x" to (bounds.left / screenWidth * 1000f),
                "y" to (bounds.top / screenHeight * 1000f),
                "width" to width,
                "height" to height,
            )
        }
        if (blocks.isEmpty()) return false

        showProcessingBubble("screen")
        BhashaChannel.processScreenTextBlocks(blocks) { success, data, error ->
            mainHandler.post {
                hideProcessingBubble()
                showTranslatedScreen(success, data, error)
            }
        }
        return true
    }

    private fun translateCapturedScreen(jpegBase64: String) {
        showProcessingBubble("screen")
        BhashaChannel.processScreenTranslation(jpegBase64) {
                success, data, error ->
            mainHandler.post {
                hideProcessingBubble()
                showTranslatedScreen(success, data, error)
            }
        }
    }

    private fun showTranslatedScreen(
        success: Boolean,
        data: Map<String, Any?>?,
        error: String?,
    ) {
        if (!success || data == null) {
            ScreenTranslationOverlayController.showMessage(
                this,
                error ?: "Screen translation failed.",
            )
            return
        }
        val blocks =
            (data["blocks"] as? List<*>)
                ?.mapNotNull(::parseTranslatedScreenBlock)
                .orEmpty()
        if (blocks.isEmpty()) {
            ScreenTranslationOverlayController.showMessage(
                this,
                "No readable text was found on this screen.",
            )
            return
        }
        ScreenTranslationOverlayController.show(this, blocks)
    }

    private fun parseTranslatedScreenBlock(
        value: Any?,
    ): TranslatedScreenBlock? {
        val map = value as? Map<*, *> ?: return null
        val translatedText =
            map["translatedText"]?.toString()?.trim().orEmpty()
        if (translatedText.isEmpty()) return null
        fun number(key: String): Float =
            (map[key] as? Number)?.toFloat() ?: 0f
        val width = number("width")
        val height = number("height")
        if (width <= 0f || height <= 0f) return null
        return TranslatedScreenBlock(
            translatedText = translatedText,
            x = number("x"),
            y = number("y"),
            width = width,
            height = height,
        )
    }

    private fun showProcessingBubble(actionType: String = "translate") {
        if (processingBubble != null) return

        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 48f
                setColor(Color.parseColor("#2D3748"))
            }
            elevation = 8f
            setPadding(32, 24, 32, 24)
        }

        val progressBar = ProgressBar(this).apply {
            val size = (24 * resources.displayMetrics.density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size)
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        }

        val messageText = when (actionType) {
            "grammar" -> "Checking grammar..."
            "screen" -> "Reading and translating screen..."
            else -> "Translating..."
        }
        val text = TextView(this).apply {
            text = messageText
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setPadding(24, 0, 0, 0)
        }

        bubble.addView(progressBar)
        bubble.addView(text)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 180
            y = 200
        }

        windowManager?.addView(bubble, params)
        processingBubble = bubble
    }

    private fun hideProcessingBubble() {
        processingBubble?.let {
            windowManager?.removeView(it)
            processingBubble = null
        }
    }

}
