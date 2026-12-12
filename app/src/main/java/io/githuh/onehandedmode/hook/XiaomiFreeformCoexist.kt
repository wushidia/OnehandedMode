package io.githuh.onehandedmode.hook

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.provider.Settings
import android.util.Log
import android.view.InputEvent
import android.view.MotionEvent
import android.view.View
import dalvik.system.BaseDexClassLoader
import dalvik.system.DexFile
import io.github.libxposed.api.XposedModule

/** Adapter for Xiaomi's multitasking shell implementation. */
internal class XiaomiFreeformCoexist(
    private val module: XposedModule,
    private val loader: ClassLoader,
    private val runtime: () -> HandyRuntime,
) {
    private val abi = XiaomiShellAbi.detect(loader) ?: error("Xiaomi shell settings owner not found")
    private val multitaskingSettingsRead = ThreadLocal<Boolean>()
    private val logicalInputDispatch = ThreadLocal<Boolean>()
    private val sidebarCoverInit = ThreadLocal<Boolean>()

    // This adapter runs in the platform SystemUI process under LSPosed, not in the app.
    @SuppressLint("BlockedPrivateApi")
    fun install(hasLinkageAnimation: Boolean) {
        // Resolve every required base target before mutating the process. An incomplete or
        // third-party Xiaomi package must not leave a partially installed adapter behind.
        val settings = platformType(abi.settingsOwner)
        val settingsCallbacks = platformType(abi.settingsCallbackOwner).declaredMethods
        val changed = if (abi == XiaomiShellAbi.MULTITASKING) {
            settings.getDeclaredMethod("onOneHandleModeChanged")
        } else {
            // HyperOS 1 reads the activation setting directly in this ContentObserver.
            platformType(abi.settingsCallbackOwner).getDeclaredMethod(
                "onChange", Boolean::class.javaPrimitiveType!!, android.net.Uri::class.java,
            )
        }
        val intType = Int::class.javaPrimitiveType!!
        val secureRead = Settings.Secure::class.java.getDeclaredMethod(
            "getIntForUser", ContentResolver::class.java, String::class.java, intType, intType,
        )
        val receiver = platformType(abi.receiverOwner)
        val receive = receiver.getDeclaredMethod("onInputEvent", InputEvent::class.java)
        val eventDisplay = InputEvent::class.java.getDeclaredMethod("getDisplayId")
        val floatType = Float::class.javaPrimitiveType!!
        val exclusionQueries = abi.exclusionOwners.map { name ->
            platformType(name).getDeclaredMethod("isInExcludeRegion", floatType, floatType)
        }
        val gestureHandler = platformType(abi.gestureOwner)
        val inputMonitor = Class.forName("android.view.InputMonitor")
        val handleMotionEvents = gestureHandler.getDeclaredMethod(
            "handleMotionEvents", MotionEvent::class.java, inputMonitor,
        )
        val switchEventHandlerMethods = platformType(abi.inputHandlerOwner).declaredMethods
        val legacyTouchDispatch = if (abi == XiaomiShellAbi.LEGACY) {
            platformType("com.android.wm.shell.miuifreeform.MiuiFreeformModeController")
                .getDeclaredMethod("handleTouchEvent", MotionEvent::class.java, inputMonitor)
        } else null

        module.deoptimize(changed)
        // This is the exact observer that reads the one-handed activation setting on this platform.
        settingsCallbacks.forEach { module.deoptimize(it) }
        module.hook(changed).intercept { chain ->
            multitaskingSettingsRead.set(true)
            try {
                chain.proceed()
            } finally {
                multitaskingSettingsRead.remove()
            }
        }
        module.hook(secureRead).intercept { chain ->
            if (chain.getArg(1) == "one_handed_mode_activated" && multitaskingSettingsRead.get() == true) {
                // Only Xiaomi's multitasking subsystem sees coexistence; the actual setting and
                // Google's one-handed state, launcher flags and gesture lifecycle remain active.
                0
            } else chain.proceed()
        }
        module.deoptimize(receive)
        module.hook(receive).intercept { chain ->
            val event = chain.getArg(0)
            if (event is MotionEvent && eventDisplay.invoke(event) == android.view.Display.DEFAULT_DISPLAY &&
                runtime().isOneHandedActive()) {
                // Preserve the input sequence number: the original receiver finishes and recycles
                // this private event after its handlers consume the transformed coordinates.
                event.transform(runtime().displayToTaskMatrix())
                logicalInputDispatch.set(true)
                try {
                    chain.proceed()
                } finally {
                    logicalInputDispatch.remove()
                }
            } else chain.proceed()
        }

        // WindowManager publishes exclusion regions in physical display space. Query those
        // regions using physical points while the gesture handlers operate in task space.
        for (query in exclusionQueries) {
            module.deoptimize(query)
            module.hook(query).intercept { chain ->
                if (logicalInputDispatch.get() == true) {
                    val point = runtime().freeformPointToDisplay(chain.getArg(0) as Float, chain.getArg(1) as Float)
                    chain.proceed(arrayOf(point.x, point.y))
                } else chain.proceed()
            }
        }
        module.deoptimize(handleMotionEvents)
        switchEventHandlerMethods.forEach { module.deoptimize(it) }
        legacyTouchDispatch?.let { module.deoptimize(it) }

        // Older multitasking shells have no linkage animation subsystem. A changed optional
        // animation API must not disable the already validated common settings/input adapter.
        if (abi == XiaomiShellAbi.MULTITASKING) {
            val owner = runCatching { platformType("com.android.wm.shell.sosc.SoScUtilsImpl") }.getOrNull()
            if (owner != null) {
                installSplitCorners(owner)
                installDividerResize()
            }
        }
        val linkageInstalled = hasLinkageAnimation && runCatching {
            installSidebarAnimation()
        }.onFailure { error ->
            module.log(Log.WARN, "OneHandedMode", "Skipping Xiaomi linkage animation adapter", error)
        }.isSuccess
        module.log(
            Log.INFO,
            "OneHandedMode",
            "Xiaomi freeform coexistence adapter installed, shell=$abi, linkageAnimation=$linkageInstalled",
        )
    }

    @SuppressLint("BlockedPrivateApi") // Runs in SystemUI under LSPosed, like the other shell input hooks.
    private fun installDividerResize() {
        val policy = platformType("com.android.wm.shell.sosc.SoScResizingEffectPolicy")
        val normalRatio = policy.getDeclaredMethod("getNormalScaledRatio", Boolean::class.javaPrimitiveType, Rect::class.java)
        val edgeRatio = policy.getDeclaredMethod("getMinimizedMinScaledRatio")
        val position = policy.getDeclaredMethod("applyDividerPosition", Int::class.javaPrimitiveType)
        val divider = platformType("com.android.wm.shell.sosc.common.split.DividerView")
        val touch = divider.getDeclaredMethod("onTouch", View::class.java, MotionEvent::class.java)
        val applyTransform = MotionEvent::class.java.getDeclaredMethod("applyTransform", Matrix::class.java)
        // Past the outer snap targets, Xiaomi interpolates the smaller stage
        // from the normal drag scale toward a separate minimum scale.
        module.deoptimize(position)
        for (ratio in listOf(normalRatio, edgeRatio)) {
            module.hook(ratio).intercept { chain ->
                if (runtime().isOneHandedActive()) 1f else chain.proceed()
            }
        }
        module.hook(touch).intercept { chain ->
            if (!runtime().isOneHandedActive()) return@intercept chain.proceed()
            // DividerView computes movement and fling velocity from raw display coordinates.
            val event = MotionEvent.obtain(chain.getArg(1) as MotionEvent)
            try {
                val x = event.x
                val y = event.y
                applyTransform.invoke(event, runtime().displayToTaskMatrix())
                event.setLocation(x, y)
                chain.proceed(arrayOf(chain.getArg(0), event))
            } finally {
                event.recycle()
            }
        }
    }

    private fun installSplitCorners(owner: Class<*>) {
        val utils = owner.getDeclaredMethod("getInstance").invoke(null)
        val active = owner.getDeclaredMethod("isSoScActive")
        val reset = owner.getDeclaredMethod("resetSoScRadius")
        val coordinator = platformType("com.android.wm.shell.sosc.SoScStageCoordinator")
        val first = coordinator.getDeclaredMethod("getLeftOrTopRootTaskLeash")
        val second = coordinator.getDeclaredMethod("getRightOrBottomRootTaskLeash")
        val radius = android.view.SurfaceControl.Transaction::class.java.getDeclaredMethod(
            "setCornerRadius", android.view.SurfaceControl::class.java, Float::class.javaPrimitiveType,
        )
        fun inherit(transaction: android.view.SurfaceControl.Transaction) {
            val stages = utils!!.read("mStageCoordinator")
            first.invoke(stages)?.let { radius.invoke(transaction, it, 0f) }
            second.invoke(stages)?.let { radius.invoke(transaction, it, 0f) }
        }
        fun inheritNow() {
            android.view.SurfaceControl.Transaction().use { tx ->
                inherit(tx)
                tx.apply()
            }
        }
        runtime().splitViewportChanged = { entered ->
            if (active.invoke(utils) == true) {
                if (entered) inheritNow() else reset.invoke(utils)
            }
        }
        for (method in listOf(reset, owner.getDeclaredMethod("updateSoScRadius"))) {
            module.deoptimize(method)
            module.hook(method).intercept { chain ->
                if (runtime().isOneHandedActive() && active.invoke(utils) == true) {
                    inheritNow()
                    null
                } else chain.proceed()
            }
        }
        val bounds = coordinator.declaredMethods.single { it.name == "updateSurfaceBounds" }
        module.deoptimize(bounds)
        module.hook(bounds).intercept { chain ->
            val result = chain.proceed()
            if (runtime().isOneHandedActive()) inherit(chain.getArg(1) as android.view.SurfaceControl.Transaction)
            result
        }
    }

    @Suppress("DEPRECATION")
    fun hasLinkageAnimation(): Boolean {
        if (abi == XiaomiShellAbi.LEGACY) return false
        // Inspect the defining shell loader's existing dex files without loading an absent
        // class. This runs during background capability detection, before installing hooks.
        val shellLoader = type("common.MultiTaskingSettingsObserver").classLoader
        val pathList = BaseDexClassLoader::class.java.getDeclaredField("pathList")
            .apply { isAccessible = true }.get(shellLoader)!!
        val elements = pathList.read("dexElements") as Array<*>
        val name = "com.android.wm.shell.multitasking.common.linkage.MultiTaskingLinkageTransition"
        return elements.any { element ->
            val dex = element!!.read("dexFile") as DexFile?
            dex?.entries()?.asSequence()?.any { it == name } == true
        }
    }

    private fun installSidebarAnimation() {
        val intType = Int::class.javaPrimitiveType!!
        val booleanType = Boolean::class.javaPrimitiveType!!
        val transition = type("common.linkage.MultiTaskingLinkageTransition")
        val session = type("common.linkage.MultiTaskingLinkageSession\$LinkageSession")
        val initCover = transition.getDeclaredMethod(
            "initCoverLayerCommon", session, Bitmap::class.java, intType, booleanType, booleanType,
        )
        val parent = type("common.cover.MultiTaskingCoverLayerParent")
        val taskParent = parent.getDeclaredMethod("getCoverLayerParent")
        val taskTopParent = parent.getDeclaredMethod("getCoverLayerTopParent")
        val initIconShape = type("common.cover.MultiTaskingCoverLayerController").getDeclaredMethod(
            "initIconShape", type("common.cover.MultiTaskingShapeAnimInfo"), Float::class.javaPrimitiveType!!,
        )
        val animationCallback = type("common.IMultiTaskingAnimationStateCallback")
        // Deoptimize the caller so ART's inlined private initialization reaches the scoped hook.
        val startSidebar = transition.getDeclaredMethod(
            "startSidebarLaunchFreeform", android.app.PendingIntent::class.java, intType,
            String::class.java, String::class.java, Bitmap::class.java, android.graphics.Rect::class.java,
            Float::class.javaPrimitiveType!!, intType, intType, animationCallback,
        )

        // All optional targets are resolved above before any linkage hooks are installed.
        module.deoptimize(initCover)
        module.hook(initCover).intercept { chain ->
            val linkageSession = chain.getArg(0)!!
            if (linkageSession.read("linkageWay") == "SidebarFreeForm" && runtime().isOneHandedActive()) {
                sidebarCoverInit.set(true)
                try {
                    chain.proceed()
                } finally {
                    sidebarCoverInit.remove()
                }
            } else chain.proceed()
        }

        // initIconShape normally lifts only the icon to MaskTopParent, outside the one-handed
        // display area. Keep this sidebar icon with its snapshot and dark layers in MaskParent;
        // their native animation coordinates then inherit the same display transform throughout.
        module.hook(taskTopParent).intercept { chain ->
            if (sidebarCoverInit.get() == true) taskParent.invoke(chain.thisObject) else chain.proceed()
        }
        module.deoptimize(initIconShape)
        module.deoptimize(startSidebar)
    }

    private fun platformType(name: String): Class<*> = Class.forName(name, false, loader)

    private fun type(name: String): Class<*> =
        platformType("com.android.wm.shell.multitasking.$name")

    companion object {
        fun isAvailable(loader: ClassLoader): Boolean = XiaomiShellAbi.detect(loader) != null
    }
}
