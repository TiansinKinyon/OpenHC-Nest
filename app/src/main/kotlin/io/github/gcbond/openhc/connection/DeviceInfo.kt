package io.github.gcbond.openhc.connection

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import io.github.gcbond.openhc.bridge.HyperCarLink
import io.github.gcbond.openhc.platform.media.DisplayRefreshRate
import io.github.gcbond.openhc.platform.media.FrameRatePolicy

/** 从系统读车机的蓝牙地址属性和屏幕参数。 */
internal object DeviceInfo {

    /**
     * 按顺序读系统属性 [BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS]，取第一个有效的地址，都读不到返回 null。
     * 系统属性的读取接口没有公开，只能反射。安卓 9 起非公开接口受限，这个接口属于允许调用、系统只记一行警告的那一类；
     * 将来的系统要是拦了，这里返回 null，退回手填地址。
     */
    @SuppressLint("PrivateApi")
    fun systemBluetoothAddress(): String? = try {
        val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        BluetoothAddressPolicy.firstValid(BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS.map { get.invoke(null, it) as? String })
    } catch (e: ReflectiveOperationException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** 桥接时按投屏窗口所在屏幕协商，避免混用手机主屏的 DPI。 */
    fun screen(context: Context): ScreenSpec {
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        @Suppress("DEPRECATION")
        val target = HyperCarLink.window?.get()?.windowManager?.defaultDisplay
        // 自动回连可能早于 Activity.onStart，此时从已绑定的虚拟屏获取参数。
        val projection = target?.takeIf { it.isValid && it.name == "hypercar-d1" }
            ?: if (HyperCarLink.attached && target == null) {
                manager?.displays?.singleOrNull { it.isValid && it.name == "hypercar-d1" }
            } else null
        val display = projection ?: manager?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        val size = Point()
        if (display != null) {
            // getRealSize/getRealMetrics 在安卓 12 被标为过时（新接口要界面 Context），但仍然返回整块屏幕的实际像素，
            // 应用 Context 上也能用。
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        }
        if (size.x <= 0 || size.y <= 0) {
            val fallback = (projection?.let { context.createDisplayContext(it) } ?: context).resources.displayMetrics
            size.set(fallback.widthPixels, fallback.heightPixels)
            metrics.densityDpi = fallback.densityDpi
        }
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
        return ScreenSpec(size.x, size.y, dpi, FrameRatePolicy.declaredFps(DisplayRefreshRate.of(display)))
    }
}
