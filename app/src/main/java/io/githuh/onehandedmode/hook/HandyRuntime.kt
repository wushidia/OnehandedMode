package io.githuh.onehandedmode.hook

import android.annotation.SuppressLint
import android.animation.ValueAnimator
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.KeyguardManager
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Choreographer
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.Surface
import android.view.SurfaceControl
import io.githuh.onehandedmode.HandySettings
import io.githuh.onehandedmode.ScaleMemory
import java.lang.reflect.Proxy
import kotlin.math.roundToInt

// This code runs inside the platform SystemUI process under LSPosed.
@SuppressLint("BlockedPrivateApi")
internal class HandyRuntime(
    private val controller: Any,
    private val preferences: SharedPreferences,
    private val navigation: HandyNavigation,
    private val backgroundParent: () -> SurfaceControl?,
) : DisplayManager.DisplayListener {
    private val context = controller.read("mContext") as Context
    private val handler = controller.read("mMainHandler") as Handler
    private val organizer = controller.read("mDisplayAreaOrganizer")!!
    private val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    private var screen = ScreenSpec.read(display)
    private val overlay = HandySurround(context, handler, ::requestExit, ::openSettings, ::switchSide, ::resize)
    private val background = HandyBackground()
    private val stateField = controller.read("mState")!!.javaClass
        .getDeclaredField("sCurrentState").apply { isAccessible = true }
    private val state: Int get() = stateField.getInt(null)
    private var right = true
    private var downX = screen.width / 2f
    private val scaleMemory = ScaleMemory(HandySettings.selection(preferences))
    private var scale: Float
        get() = scaleMemory.scale
        set(value) { scaleMemory.preview(value) }
    private var exitPending = false
    private var resizePending = false
    private var restartAt = 0L
    private var entryTime = 0L
    private var lastSurroundOffset = Float.NaN
    private var lastSurroundX = Float.NaN
    private var cornerRadius = 0f
    private var anchor = 1f
    private var sideAnimator: ValueAnimator? = null
    private var pendingScale = scale
    private var resizeFramePosted = false
    private var resizing = false
    private val resizeFrame = Choreographer.FrameCallback { applyResize() }
    private var blurWallpaper = preferences.getBoolean(HandySettings.BLUR_WALLPAPER, false)
    private lateinit var hiddenBarGesture: XiaomiHiddenBarGesture

    private val matrix = SurfaceControl.Transaction::class.java.getDeclaredMethod(
        "setMatrix", SurfaceControl::class.java,
        Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
        Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
    )
    private val corner = SurfaceControl.Transaction::class.java.getDeclaredMethod(
        "setCornerRadius", SurfaceControl::class.java, Float::class.javaPrimitiveType,
    )
    private val windowCrop = SurfaceControl.Transaction::class.java.getDeclaredMethod(
        "setWindowCrop", SurfaceControl::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
    )
    private val frameTimeline = SurfaceControl.Transaction::class.java.getDeclaredMethod(
        "setFrameTimelineVsync", Long::class.javaPrimitiveType,
    )
    private val frameVsync = Choreographer::class.java.getDeclaredMethod("getVsyncId")
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        handler.post { applySettings() }
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            resizePending = false
            requestExit()
        }
    }
    private val externalStartReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // START is idempotent: repeated requests must not toggle an active mode off.
            if (state != 0) return
            downX = if (intent.getStringExtra("side") == "left") 0f else screen.width.toFloat()
            controller.call("startOneHanded")
        }
    }

    fun attach() {
        navigation.attach(context)
        // The organizer is fully initialized here, including in R8-inlined factories.
        organizer.write("mEnterExitAnimationDurationMs", 200)
        val callbackType = Class.forName(
            "com.android.wm.shell.onehanded.OneHandedTransitionCallback", false, controller.javaClass.classLoader,
        )
        val callback = Proxy.newProxyInstance(callbackType.classLoader, arrayOf(callbackType)) { proxy, method, args ->
            when (method.name) {
                "onStartFinished" -> { onStateChanged(2); null }
                "onStopFinished" -> { onStateChanged(0); null }
                "onStartTransition" -> null
                "toString" -> "MIUI one-handed transition callback"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args!![0]
                else -> error("Unknown transition callback: ${method.name}")
            }
        }
        @Suppress("UNCHECKED_CAST")
        val callbacks = organizer.read("mTransitionCallbacks") as MutableList<Any>
        callbacks.add(callback)
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        context.getSystemService(DisplayManager::class.java).registerDisplayListener(this, handler)
        context.registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), null, handler)
        val startFilter = IntentFilter("io.githuh.onehandedmode.action.START")
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(externalStartReceiver, startFilter, null, handler, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(externalStartReceiver, startFilter, null, handler)
        }
        val pilfer = Class.forName("android.view.InputMonitor").getDeclaredMethod("pilferPointers")
        hiddenBarGesture = XiaomiHiddenBarGesture(
            context, handler,
            canStart = { state == 0 && canEnter() },
            pilferPointers = { pilfer.invoke(controller.read("mTouchHandler")!!.read("mInputMonitor")); Unit },
            startOneHanded = { controller.call("startOneHanded"); Unit },
        )
        handler.post { applySettings() }
    }

    private fun applySettings() {
        // Compare an atomic size snapshot rather than relying on a particular notification key.
        // Unchanged saved data cannot restore an older size while a drag save is still in flight.
        val saved = HandySettings.selection(preferences)
        if (scaleMemory.synchronize(saved, dragging = resizing)) {
            Log.i("OneHandedMode", "Scale settings applied: mode=${saved.mode}, percent=${saved.percent}")
            pendingScale = scale
            if (state == 2) {
                applyGeometry()
                overlay.update(scale, right)
            } else if (state == 1) {
                resizePending = true
                restartAt = SystemClock.uptimeMillis() + 300L
                requestExit()
            }
        }
        controller.write("mOffSetFraction", 1f - scale)
        val newBlur = preferences.getBoolean(HandySettings.BLUR_WALLPAPER, false)
        if (newBlur != blurWallpaper) {
            blurWallpaper = newBlur
            if (state == 2) {
                background.hide()
                prepareBackground()
                SurfaceControl.Transaction().use { tx ->
                    background.apply(tx)
                    tx.apply()
                }
            }
        }
        val resolver = context.contentResolver
        val user = controller.read("mUserId") as Int
        val get = Settings.Secure::class.java.getDeclaredMethod(
            "getStringForUser", android.content.ContentResolver::class.java,
            String::class.java, Int::class.javaPrimitiveType,
        )
        val put = Settings.Secure::class.java.getDeclaredMethod(
            "putIntForUser", android.content.ContentResolver::class.java,
            String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        for ((key, value) in listOf(
            "one_handed_mode_enabled" to 1,
            "swipe_bottom_to_notification_enabled" to 0,
            "one_handed_mode_timeout" to 0,
            "taps_app_to_exit" to 0,
        )) {
            if (get.invoke(null, resolver, key, user) != value.toString()) {
                put.invoke(null, resolver, key, value, user)
            }
        }
        if (controller.read("mIsOneHandedEnabled") != true) {
            controller.write("mIsOneHandedEnabled", true)
            controller.call("updateOneHandedEnabled")
        }
    }

    fun prepareEntry(): Boolean {
        if (!canEnter()) return false
        if (state == 2) {
            requestExit()
            return false
        }
        if (state != 0) return false
        // R8 inlines the tutorial's onStateChanged; remove its visual listener directly.
        val listeners = controller.read("mState")!!.read("mStateChangeListeners") as MutableList<*>
        listeners.remove(controller.read("mTutorialHandler"))
        screen = ScreenSpec.read(display)
        cornerRadius = listOf(
            RoundedCorner.POSITION_TOP_LEFT, RoundedCorner.POSITION_TOP_RIGHT,
            RoundedCorner.POSITION_BOTTOM_LEFT, RoundedCorner.POSITION_BOTTOM_RIGHT,
        ).minOf { display.getRoundedCorner(it)?.radius ?: 0 }.toFloat()
        // Pick up settings even if their notification is queued/missed. ScaleMemory keeps the
        // just-dragged live size when the saved snapshot still predates its asynchronous write.
        val saved = HandySettings.selection(preferences)
        scaleMemory.synchronize(saved)
        pendingScale = scale
        Log.i("OneHandedMode", "Scale entry: saved=${saved.percent}, live=${(scale * 100).roundToInt()}")
        controller.write("mOffSetFraction", 1f - scale)
        right = downX >= screen.width / 2f
        anchor = if (right) 1f else 0f
        return true
    }

    private fun canEnter(): Boolean = display.rotation == Surface.ROTATION_0 &&
        !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
        Settings.Global.getInt(context.contentResolver, Settings.Global.DEVICE_PROVISIONED, 0) != 0

    fun deferExit(): Boolean {
        if (state == 1) {
            exitPending = true
            return true
        }
        return false
    }

    fun isOneHandedActive(): Boolean = state == 2

    fun isSurroundLeash(leash: SurfaceControl): Boolean =
        (organizer.read("mDisplayAreaTokenMap") as Map<*, *>).containsValue(leash)

    fun displayToTaskMatrix(): Matrix {
        val visualScale = 1f - lastSurroundOffset / screen.height
        val x = screen.width * (1f - visualScale) * anchor
        return Matrix().apply {
            setValues(floatArrayOf(
                1f / visualScale, 0f, -x / visualScale,
                0f, 1f / visualScale, -lastSurroundOffset / visualScale,
                0f, 0f, 1f,
            ))
        }
    }

    fun freeformPointToDisplay(x: Float, y: Float): PointF {
        val visualScale = 1f - lastSurroundOffset / screen.height
        val offset = screen.width * (1f - visualScale) * anchor
        return PointF(x * visualScale + offset, y * visualScale + lastSurroundOffset)
    }

    @Suppress("DEPRECATION")
    fun hasVisibleFreeformTask(): Boolean {
        val taskInfo = Class.forName("android.app.TaskInfo")
        val configuration = taskInfo.getField("configuration")
        val visible = taskInfo.getField("isVisible")
        val windowConfiguration = Configuration::class.java.getField("windowConfiguration")
        val mode = Class.forName("android.app.WindowConfiguration").getDeclaredMethod("getWindowingMode")
        return context.getSystemService(ActivityManager::class.java).getRunningTasks(Int.MAX_VALUE).any { task ->
            visible.getBoolean(task) &&
                mode.invoke(windowConfiguration.get(configuration.get(task))) == 5
        }
    }

    private fun requestExit() {
        if (state == 1) {
            exitPending = true
        } else if (state == 2) {
            controller.call("stopOneHanded")
        }
    }

    var splitViewportChanged: ((Boolean) -> Unit)? = null

    fun onStateChanged(newState: Int) {
        when (newState) {
            1 -> {
                lastSurroundOffset = Float.NaN
                entryTime = SystemClock.elapsedRealtime()
                prepareBackground()
                overlay.show(screen, scale, right)
                publishMode(if (right) 2 else 1)
            }
            2 -> {
                overlay.onEntryFinished()
                splitViewportChanged?.invoke(true)
                if (exitPending) {
                    exitPending = false
                    handler.post { requestExit() }
                }
            }
            3 -> {
                sideAnimator?.cancel()
                if (resizing) finishResize(updateWindow = false) else cancelResizeFrame()
                overlay.onExitStarted()
            }
            0 -> {
                if (resizing) finishResize(updateWindow = false) else cancelResizeFrame()
                exitPending = false
                background.hide()
                overlay.hide()
                navigation.reset()
                splitViewportChanged?.invoke(false)
                publishMode(0)
                if (resizePending) {
                    resizePending = false
                    handler.postDelayed({
                        downX = if (right) screen.width.toFloat() else 0f
                        controller.call("startOneHanded")
                    }, (restartAt - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                }
            }
        }
    }

    private fun prepareBackground() {
        background.prepare(context, screen, backgroundColor(), backgroundParent(), blurWallpaper)
    }

    private fun switchSide() {
        if (state != 2 || sideAnimator?.isRunning == true) return
        right = !right
        sideAnimator = ValueAnimator.ofFloat(anchor, if (right) 1f else 0f).apply {
            duration = 200L
            interpolator = android.animation.TimeInterpolator { OneHandedModule.circularEaseOut(it) }
            addUpdateListener {
                anchor = it.animatedValue as Float
                applyGeometry()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (state == 2) {
                        overlay.update(scale, right)
                        publishMode(if (right) 2 else 1)
                    }
                }
            })
            start()
        }
    }

    private fun resize(newScale: Float, finished: Boolean) {
        if (state != 2 || sideAnimator?.isRunning == true) return
        pendingScale = newScale
        resizing = true
        if (finished) {
            finishResize(updateWindow = true)
        } else if (!resizeFramePosted) {
            resizeFramePosted = true
            Choreographer.getInstance().postFrameCallback(resizeFrame)
        }
    }

    private fun applyResize() {
        resizeFramePosted = false
        if (state != 2) return
        if (pendingScale != scale) {
            scale = pendingScale
            controller.write("mOffSetFraction", 1f - scale)
            applyGeometry(frameVsync.invoke(Choreographer.getInstance()) as Long)
        }
    }

    private fun cancelResizeFrame() {
        if (resizeFramePosted) {
            Choreographer.getInstance().removeFrameCallback(resizeFrame)
            resizeFramePosted = false
        }
    }

    private fun finishResize(updateWindow: Boolean) {
        cancelResizeFrame()
        resizing = false
        val percent = (pendingScale * 100).roundToInt()
        val newScale = percent / 100f
        if (newScale != scale) {
            scale = newScale
            controller.write("mOffSetFraction", 1f - scale)
            if (updateWindow) applyGeometry()
        }
        val saved = scaleMemory.finishDrag(percent, HandySettings.scaleWriteStamp(context))
        // Saving is gesture completion work, not a frame callback that an exit can cancel.
        if (updateWindow) {
            overlay.update(scale, right)
        }
        context.sendBroadcast(Intent(HandySettings.SAVE_SCALE_ACTION)
            .setClassName("io.githuh.onehandedmode", "io.githuh.onehandedmode.ScaleReceiver")
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            .putExtra(HandySettings.CUSTOM, saved.percent)
            .putExtra(HandySettings.SCALE_CHANGE_ID, saved.changeId)
            .putExtra(HandySettings.SCALE_CHANGE_BOOT, saved.stamp.boot)
            .putExtra(HandySettings.SCALE_CHANGE_TIME, saved.stamp.time))
    }

    private fun applyGeometry(vsync: Long? = null) {
        val offset = (screen.height * (1f - scale)).roundToInt().toFloat()
        val leashes = organizer.read("mDisplayAreaTokenMap") as Map<*, *>
        SurfaceControl.Transaction().use { tx ->
            if (vsync != null) frameTimeline.invoke(tx, vsync)
            leashes.values.forEach {
                val leash = it as SurfaceControl
                val point = transform(tx, leash, offset)
                tx.setPosition(leash, point.x, point.y)
            }
            tx.apply()
        }
        organizer.write("mLastVisualOffset", offset)
        val bounds = organizer.read("mLastVisualDisplayBounds") as Rect
        bounds.offsetTo(0, offset.toInt())
        (controller.read("mTouchHandler")!!.read("mLastUpdatedBounds") as Rect).set(bounds)
    }

    private fun publishMode(mode: Int) {
        Settings.Global.putInt(context.contentResolver, "handy_mode", mode)
        val intent = Intent("miui.action.handymode_change").putExtra("handymode", mode)
        if (mode == 0) intent.putExtra("handymodetime", SystemClock.elapsedRealtime() - entryTime)
        context.sendBroadcast(intent)
    }

    private fun backgroundColor(): Int {
        return if (Build.VERSION.SDK_INT >= 33) {
            controller.read("mTutorialHandler")!!.read("mBackgroundWindowManager")!!
                .call("getThemeColorForBackground") as Int
        } else {
            val color = controller.read("mBackgroundPanelOrganizer")!!.read("mThemeColor") as FloatArray
            Color.rgb((color[0] * 255).roundToInt(), (color[1] * 255).roundToInt(), (color[2] * 255).roundToInt())
        }
    }

    fun onMotionEvent(event: MotionEvent) {
        if (state == 0 && event.actionMasked == MotionEvent.ACTION_DOWN) downX = event.rawX
        hiddenBarGesture.onMotionEvent(event, screen.height)
    }

    fun transform(tx: SurfaceControl.Transaction, leash: SurfaceControl, offset: Float): PointF {
        val y = offset
        val currentScale = 1f - y / screen.height
        val x = screen.width * (1f - currentScale) * anchor
        background.apply(tx)
        matrix.invoke(tx, leash, currentScale, 0f, 0f, currentScale)
        windowCrop.invoke(tx, leash, screen.width, screen.height)
        // SurfaceFlinger scales this local radius with the same matrix as the content.
        corner.invoke(tx, leash, cornerRadius)
        if (y != lastSurroundOffset || x != lastSurroundX) {
            lastSurroundOffset = y
            lastSurroundX = x
            navigation.update(currentScale, x)
            if (state == 1 || state == 2) {
                val gap = screen.width * (1f - currentScale)
                overlay.moveSettings(screen.width * (1f - anchor) + gap * (anchor - .5f),
                    screen.height - gap / 2f)
            }
        }
        return PointF(x, y)
    }

    private fun openSettings() {
        context.startActivity(
            Intent().setClassName("io.githuh.onehandedmode", "io.githuh.onehandedmode.ui.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    override fun onDisplayChanged(displayId: Int) {
        if (displayId != Display.DEFAULT_DISPLAY) return
        val changed = ScreenSpec.read(display)
        if (state != 0 && (display.rotation != Surface.ROTATION_0 || changed != screen)) {
            resizePending = false
            exitPending = false
            organizer.call("finishOffset", 0, 2)
        }
        screen = changed
    }

    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit
}
