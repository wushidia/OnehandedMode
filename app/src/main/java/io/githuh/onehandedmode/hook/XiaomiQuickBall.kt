package io.githuh.onehandedmode.hook

import android.graphics.Matrix
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.View
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Modifier

internal class XiaomiQuickBall(private val module: OneHandedModule, private val loader: ClassLoader) {
    fun install(apkPath: String) {
        System.loadLibrary("dexkit")
        val (onTouch, select, trackSlide, nativeYOffset) = DexKitBridge.create(apkPath).use { bridge ->
            bridge.setThreadNum(1)
            findQuickBallMethods(bridge).map { it.getMethodInstance(loader) }
        }
        val touchPoint = ThreadLocal<FloatArray>()

        module.hook(onTouch).intercept { chain ->
            val view = chain.getArg(0) as View
            if (Settings.Global.getInt(view.context.contentResolver, "handy_mode", 0) == 0) {
                chain.proceed()
            } else {
                // The window has already mapped local input through the inverse surface transform.
                val event = chain.getArg(1) as MotionEvent
                val point = floatArrayOf(event.x, event.y)
                val toLayoutSpace = Matrix()
                view.transformMatrixToGlobal(toLayoutSpace)
                toLayoutSpace.mapPoints(point)
                touchPoint.set(point)
                try {
                    chain.proceed()
                } finally {
                    touchPoint.remove()
                }
            }
        }

        module.deoptimize(trackSlide)
        module.deoptimize(select)
        module.hook(select).intercept { chain ->
            val point = touchPoint.get()
            if (point == null) chain.proceed() else chain.proceed(arrayOf(point[0], point[1]))
        }
        // SlidingFocusLayout uses the stock 40% offset with physical raw coordinates.
        module.hook(nativeYOffset).intercept { chain ->
            if (touchPoint.get() != null) 0f else chain.proceed()
        }
        module.log(Log.INFO, "OneHandedMode", "Xiaomi Quick Ball gesture adapter installed")
    }
}

private fun findQuickBallMethods(bridge: DexKitBridge): List<MethodData> {
    val onTouch = bridge.findMethod {
        searchPackages("com.miui.touchassistant")
        matcher {
            name = "onTouch"
            paramTypes("android.view.View", "android.view.MotionEvent")
            returnType = "boolean"
            usingStrings("onTouchDown")
        }
    }.single()
    val select = bridge.findMethod {
        searchPackages("com.miui.touchassistant")
        matcher {
            paramTypes("float", "float")
            returnType = "int"
            addInvoke("Landroid/view/View;->setSelected(Z)V")
            addInvoke {
                modifiers = Modifier.STATIC
                paramCount = 0
                returnType = "float"
            }
        }
    }.single()
    val trackSlide = bridge.findMethod {
        searchInClass(listOf(select.declaredClass!!))
        matcher {
            paramTypes("android.view.MotionEvent")
            returnType = "int"
            addInvoke(select.descriptor)
        }
    }.single()
    val nativeYOffset = select.invokes.single {
        Modifier.isStatic(it.modifiers) && it.paramCount == 0 && it.returnTypeName == "float"
    }
    return listOf(onTouch, select, trackSlide, nativeYOffset)
}
