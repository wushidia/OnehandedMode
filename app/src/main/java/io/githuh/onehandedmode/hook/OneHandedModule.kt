package io.githuh.onehandedmode.hook

import android.animation.ValueAnimator
import android.animation.Animator
import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.InputEvent
import android.view.MotionEvent
import android.view.SurfaceControl
import io.githuh.onehandedmode.HandySettings
import io.githuh.onehandedmode.BuildConfig
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import kotlin.math.sqrt
import kotlin.concurrent.thread

private class AnimationSurface(val leash: SurfaceControl, val offsetBias: Float)

class OneHandedModule : XposedModule() {
    private lateinit var runtime: HandyRuntime
    private var screenshotBackgroundParent: SurfaceControl? = null
    @Volatile private var freeformCoexistEnabled = false
    @Volatile private var hasOplusSidebar = false
    private var systemUiHooksInstalled = false
    private var platformSupportInstalled = false
    private lateinit var navigation: HandyNavigation

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, "OneHandedMode", "Module loaded: version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}), " +
            "process=${param.processName}, systemServer=${param.isSystemServer}")
        if (param.isSystemServer || param.processName == "com.android.systemui") enablePlatformSupport()
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        // Finish starting system services before probing optional vendor adapters. Reflection
        // and adapter installation run off the system_server main thread.
        val server = Class.forName("com.android.server.SystemServer", false, param.classLoader)
        val startOtherServices = server.declaredMethods.single { it.name == "startOtherServices" }
        deoptimize(startOtherServices)
        hook(startOtherServices).intercept { chain ->
            val result = chain.proceed()
            val context = chain.thisObject!!.read("mSystemContext") as Context
            thread(name = "OneHanded-adapters") {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                runCatching {
                    if (android.os.Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) {
                        installXiaomiTopSwipe(context, param.classLoader)
                        installXiaomiSplitFinish(context, param.classLoader)
                    }
                    if (OplusFreeformCoexist.isSystemServerAvailable(param.classLoader)) {
                        OplusFreeformCoexist(this, param.classLoader).installSystemServer(context)
                    }
                }.onFailure { error ->
                    log(Log.ERROR, "OneHandedMode", "Skipping OnePlus system-server adapter", error)
                }
            }
            result
        }
    }

    private fun installXiaomiSplitFinish(context: Context, loader: ClassLoader) {
        val owner = runCatching { Class.forName("com.android.server.wm.MiuiSoScManagerImpl", false, loader) }
            .getOrNull() ?: return
        val container = Class.forName("com.android.server.wm.WindowContainer", false, loader)
        val finish = owner.getDeclaredMethod("buildFinishTransaction", SurfaceControl.Transaction::class.java, container)
        val isSplitRoot = owner.getDeclaredMethod("isSoScRootTask", container)
        val leash = container.getDeclaredMethod("getSurfaceControl").apply { isAccessible = true }
        val radius = SurfaceControl.Transaction::class.java.getDeclaredMethod(
            "setCornerRadius", SurfaceControl::class.java, Float::class.javaPrimitiveType,
        )
        deoptimize(finish)
        hook(finish).intercept { chain ->
            val result = chain.proceed()
            val target = chain.getArg(1)
            if (isSplitRoot.invoke(chain.thisObject, target) == true &&
                Settings.Global.getInt(context.contentResolver, "handy_mode", 0) != 0) {
                radius.invoke(chain.getArg(0), leash.invoke(target), 0f)
            }
            result
        }
    }

    private fun installXiaomiTopSwipe(context: Context, loader: ClassLoader) {
        val listener = Class.forName("com.android.server.wm.SystemGesturesPointerEventListener", false, loader)
        val receive = listener.getDeclaredMethod("onPointerEvent", MotionEvent::class.java)
        val space = OplusHandySpace(context, getRemotePreferences(HandySettings.GROUP))
        val topInset = context.resources.getDimensionPixelSize(
            context.resources.getIdentifier("status_bar_height", "dimen", "android"),
        )
        var fromViewportTop = false
        deoptimize(receive)
        hook(receive).intercept { chain ->
            val event = chain.getArg(0) as MotionEvent
            if (!space.active) return@intercept chain.proceed()
            val logical = MotionEvent.obtain(event)
            try {
                space.mapGlobalInput(logical)
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    fromViewportTop = logical.y in 0f..topInset.toFloat() &&
                        logical.x in 0f..context.resources.displayMetrics.widthPixels.toFloat()
                }
                if (fromViewportTop) chain.proceed(arrayOf(logical)) else chain.proceed()
            } finally {
                logical.recycle()
            }
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.isFirstPackage && param.packageName == "com.oplus.pscanvas") {
            OplusFreeformCoexist(this, param.classLoader).installCanvasInput()
            return
        }
        if (param.isFirstPackage && param.packageName == "com.miui.touchassistant") {
            XiaomiQuickBall(this, param.classLoader).install(param.applicationInfo.sourceDir)
            return
        }
        if (param.isFirstPackage && param.packageName in taskbarPackages &&
            Application.getProcessName() == param.packageName) {
            AospTaskbarNavigation(this, param.classLoader).install()
            return
        }
        if (param.isFirstPackage && param.packageName == "com.coloros.smartsidebar" &&
            OplusFreeformCoexist.isSidebarAvailable(param.classLoader)) {
            runCatching {
                OplusFreeformCoexist(this, param.classLoader).installSidebar()
            }.onFailure { error ->
                log(Log.ERROR, "OneHandedMode", "Skipping OnePlus sidebar adapter", error)
            }
        }
        if (param.packageName != "com.android.systemui" || systemUiHooksInstalled) return
        val process = Application.getProcessName()
        log(Log.INFO, "OneHandedMode", "SystemUI package ready: process=$process, firstPackage=${param.isFirstPackage}")
        if (process != "com.android.systemui") return
        systemUiHooksInstalled = true
        navigation = HandyNavigation()
        enablePlatformSupport()

        val loader = param.classLoader
        val preferences = getRemotePreferences(HandySettings.GROUP)
        val prefix = "com.android.wm.shell.onehanded."
        fun type(name: String) = Class.forName(prefix + name, false, loader)
        fun intercept(type: Class<*>, name: String, vararg parameters: Class<*>, action: XposedInterface.Hooker) {
            hook(type.getDeclaredMethod(name, *parameters)).intercept(action)
        }
        val intType = Int::class.javaPrimitiveType!!
        val floatType = Float::class.javaPrimitiveType!!

        // R8 removes SettingsUtil getters. The framework settings boundary remains unchanged.
        intercept(Settings.Secure::class.java, "getIntForUser",
            ContentResolver::class.java, String::class.java, intType, intType) { chain ->
            when (chain.getArg(1) as String) {
                "one_handed_mode_enabled" -> 1
                "one_handed_mode_timeout", "taps_app_to_exit", "swipe_bottom_to_notification_enabled" -> 0
                else -> chain.proceed()
            }
        }
        val controller = type("OneHandedController")
        controller.declaredMethods.forEach { deoptimize(it) }
        type("OneHandedSettingsUtil").declaredMethods.forEach { deoptimize(it) }
        for (constructor in controller.declaredConstructors) {
            deoptimize(constructor)
            hook(constructor).intercept { chain ->
                val result = chain.proceed()
                runtime = HandyRuntime(chain.thisObject!!, preferences, navigation) { screenshotBackgroundParent }
                runtime.attach()
                val instance = chain.thisObject!!
                val handler = instance.read("mMainHandler") as Handler
                // Queue capability detection after controller initialization. Reflection runs
                // on a background thread and adapter installation returns to the shell thread.
                handler.post {
                    thread(name = "OneHanded-adapters") {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                        val hasOplusSystemUi = OplusFreeformCoexist.isSystemUiAvailable(loader)
                        val xiaomi = if (XiaomiFreeformCoexist.isAvailable(loader)) {
                            XiaomiFreeformCoexist(this, loader) { runtime }
                        } else null
                        val hasLinkageAnimation = xiaomi?.let { adapter ->
                            runCatching { adapter.hasLinkageAnimation() }
                                .onFailure { error ->
                                    log(Log.WARN, "OneHandedMode", "Xiaomi linkage detection failed", error)
                                }
                                .getOrDefault(false)
                        } == true
                        handler.post {
                            installFreeformHooks(
                                loader, instance, hasOplusSystemUi, xiaomi, hasLinkageAnimation,
                            )
                        }
                    }
                }
                log(Log.INFO, "OneHandedMode", "Controller attached")
                result
            }
        }
        intercept(controller, "startOneHanded") { chain ->
            if (!runtime.prepareEntry()) null else chain.proceed()
        }
        intercept(controller, "stopOneHanded", intType) { chain ->
            val reason = chain.getArg(0) as Int
            val shouldStop = when (reason) {
                2, 3, 6 -> false // The surround owns outside touches; keyboard/timeout keep the mode.
                // Coexistence keeps task/focus changes from terminating one-handed mode.
                5 -> !preferences.getBoolean(HandySettings.KEEP_NAVIGATION_GESTURES, false) &&
                    !freeformCoexistEnabled && runtime.hasVisibleFreeformTask()
                else -> true
            }
            if (hasOplusSidebar) {
                log(Log.DEBUG, "OneHandedMode", "OnePlus exit request: reason=$reason, accepted=$shouldStop")
            }
            if (!shouldStop || runtime.deferExit()) null else chain.proceed()
        }
        intercept(type("OneHandedState"), "setState", intType) { chain ->
            val result = chain.proceed()
            val state = chain.getArg(0) as Int
            if (state == 1 || state == 3) runtime.onStateChanged(state)
            result
        }

        // This framework override survives R8, unlike OneHandedTouchHandler.onMotionEvent.
        intercept(type("OneHandedTouchHandler\$EventReceiver"), "onInputEvent", InputEvent::class.java) { chain ->
            val event = chain.getArg(0)
            if (event is MotionEvent) runtime.onMotionEvent(event)
            chain.proceed()
        }
        intercept(type("OneHandedAnimationController\$OneHandedInterpolator"), "getInterpolation", floatType) { chain ->
            circularEaseOut(chain.getArg(0) as Float)
        }

        val animatorType = type("OneHandedAnimationController\$OneHandedTransitionAnimator")
        val leashField = animatorType.getDeclaredField("mLeash").apply { isAccessible = true }
        val currentSurface = ThreadLocal<AnimationSurface>()
        val springFrame = ThreadLocal<Boolean>()
        for ((callback, parameter) in listOf(
            "onAnimationUpdate" to ValueAnimator::class.java,
            "onAnimationStart" to Animator::class.java,
            "onAnimationEnd" to Animator::class.java,
        )) {
            val method = animatorType.getDeclaredMethod(callback, parameter)
            deoptimize(method)
            hook(method).intercept { chain ->
                // Frames round with +0.5f; vendor start/end transactions use the exact offset.
                currentSurface.set(AnimationSurface(
                    leashField.get(chain.thisObject) as SurfaceControl,
                    if (callback == "onAnimationUpdate") 0.5f else 0f,
                ))
                try {
                    chain.proceed()
                } finally {
                    currentSurface.remove()
                }
            }
        }
        // Flyme 12.7+ replaces the ValueAnimator path with a spring animator that has no
        // per-window leash field. Every animation frame walks the organizer's display area
        // token map and calls Transaction.setPosition for each leash; flagging the frame lets
        // the interceptor below rewrite those calls into runtime.transform().
        runCatching {
            val springAnimatorType = type("OneHandedSpringAnimationController\$OneHandedTransitionSpringAnimator")
            val dynamicAnimation = Class.forName(
                "com.android.internal.dynamicanimation.animation.DynamicAnimation", false, loader,
            )
            val booleanType = Boolean::class.javaPrimitiveType!!
            for ((callback, parameters) in listOf(
                "start" to emptyArray<Class<*>>(),
                "onAnimationUpdate" to arrayOf(dynamicAnimation, floatType, floatType),
                "onAnimationEnd" to arrayOf(dynamicAnimation, booleanType, floatType, floatType),
            )) {
                val method = springAnimatorType.getDeclaredMethod(callback, *parameters)
                deoptimize(method)
                hook(method).intercept { chain ->
                    springFrame.set(true)
                    try {
                        chain.proceed()
                    } finally {
                        springFrame.remove()
                    }
                }
            }
            log(Log.INFO, "OneHandedMode", "Spring animation hooks installed")
        }.onFailure { error ->
            log(Log.ERROR, "OneHandedMode", "Skipping spring animation adapter", error)
        }
        // Surface helpers and anonymous applySurfaceControlTransaction are also inlined by R8.
        // Amend the original transaction inside the original frame, before it is submitted.
        intercept(SurfaceControl.Transaction::class.java, "setPosition",
            SurfaceControl::class.java, floatType, floatType) { chain ->
            val surface = currentSurface.get()
            val leash = chain.getArg(0) as SurfaceControl
            val offsetBias = when {
                surface != null && surface.leash === leash -> surface.offsetBias
                // Spring frames pass the exact animated offset; no rounding bias to remove.
                springFrame.get() == true && runtime.isSurroundLeash(leash) -> 0f
                else -> null
            }
            if (offsetBias != null) {
                val position = runtime.transform(
                    chain.thisObject as SurfaceControl.Transaction, leash,
                    (chain.getArg(2) as Float) - offsetBias,
                )
                chain.proceed(arrayOf(leash, position.x, position.y))
            } else {
                chain.proceed()
            }
        }
        intercept(type("OneHandedDisplayAreaOrganizer"), "resetWindowsOffset") { chain ->
            val result = chain.proceed()
            val leashes = chain.thisObject!!.read("mDisplayAreaTokenMap") as Map<*, *>
            val matrix = SurfaceControl.Transaction::class.java.getDeclaredMethod(
                "setMatrix", SurfaceControl::class.java, floatType, floatType, floatType, floatType,
            )
            SurfaceControl.Transaction().use { tx ->
                leashes.values.forEach { matrix.invoke(tx, it as SurfaceControl, 1f, 0f, 0f, 1f) }
                tx.apply()
            }
            result
        }
        val root = Class.forName("com.android.wm.shell.RootDisplayAreaOrganizer", false, loader)
        val info = Class.forName("android.window.DisplayAreaInfo", false, loader)
        val displayId = info.getField("displayId")
        root.declaredConstructors.forEach { deoptimize(it) }
        root.declaredMethods.forEach { deoptimize(it) }
        intercept(root, "onDisplayAreaAppeared", info, SurfaceControl::class.java) { chain ->
            val result = chain.proceed()
            if (displayId.getInt(chain.getArg(0)) == 0) {
                screenshotBackgroundParent = chain.getArg(1) as SurfaceControl
            }
            result
        }
        log(Log.INFO, "OneHandedMode", "Hooks installed at framework and callback boundaries")
        // Optional navigation ABIs must not abort the remaining module initialization.
        runCatching { navigation.install(this, loader) }.onFailure { error ->
            log(Log.ERROR, "OneHandedMode", "Skipping navigation bar geometry adapter", error)
        }
        runCatching { NavigationGestureMode(this, loader, preferences).install() }
            .onSuccess { log(Log.INFO, "OneHandedMode", "Navigation gesture hooks installed") }
            .onFailure { error ->
                log(Log.ERROR, "OneHandedMode", "Skipping navigation gesture adapter", error)
            }
    }

    private fun installFreeformHooks(
        loader: ClassLoader,
        controller: Any,
        hasOplusSystemUi: Boolean,
        xiaomi: XiaomiFreeformCoexist?,
        hasLinkageAnimation: Boolean,
    ) {
        if (xiaomi != null) {
            runCatching {
                xiaomi.install(hasLinkageAnimation)
            }.onSuccess {
                freeformCoexistEnabled = true
            }.onFailure { error ->
                log(Log.ERROR, "OneHandedMode", "Skipping Xiaomi freeform adapter", error)
            }
        }
        if (hasOplusSystemUi) {
            runCatching {
                controller.read("mTaskStackListenerCallback")!!.javaClass.declaredMethods
                    .forEach { deoptimize(it) }
                OplusFreeformCoexist(this, loader).installSystemUi()
            }.onSuccess {
                hasOplusSidebar = true
                freeformCoexistEnabled = true
            }.onFailure { error ->
                log(Log.ERROR, "OneHandedMode", "Skipping OnePlus SystemUI adapter", error)
            }
            val observer = Class.forName(controller.javaClass.name + "\$SplitScreenStateObserver", false, loader)
            val changed = observer.getDeclaredMethod("onStateChanged", String::class.java, Bundle::class.java)
            val handler = controller.read("mMainHandler") as Handler
            val preferences = getRemotePreferences(HandySettings.GROUP)
            hook(changed).intercept { chain ->
                val split = chain.getArg(1) as Bundle?
                if (chain.getArg(0) == "splitScreenModeChange" && split != null &&
                    preferences.getBoolean(HandySettings.KEEP_NAVIGATION_GESTURES, false)) {
                    // Keep the task listener's split state on the shell thread without
                    // running the vendor callback's unconditional one-handed exit.
                    val active = split.getBoolean("isInSplitScreenMode")
                    handler.post { controller.write("mIsInSplitScreenMode", active) }
                    null
                } else chain.proceed()
            }
        }
    }

    private fun enablePlatformSupport() {
        if (platformSupportInstalled) return
        val properties = Class.forName("android.os.SystemProperties")
        hook(properties.getDeclaredMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType))
            .intercept { chain ->
                if (chain.getArg(0) == "ro.support_one_handed_mode") true else chain.proceed()
            }
        platformSupportInstalled = true
    }

    companion object {
        fun circularEaseOut(fraction: Float): Float = sqrt(1f - (fraction - 1f) * (fraction - 1f))
    }
}
