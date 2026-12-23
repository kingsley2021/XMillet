package io.github.univers629.millet.core

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * LibXposed API 102 `XposedInterface#getInvoker(Method)`（`Invoker.Type.ORIGIN`）有界缓存封装。
 *
 * 用于热路径原生方法调用（如 `GreezeManagerService#isUidFrozen` / `thawUid` / `nAddConcernedUid`、
 * `AlarmManagerService$DeliveryTracker#deliverLocked` 回放等）：
 * - 通过 `ORIGIN` Invoker 直接调用原始实现，绕过模块自身或其他模块的 Hook 链并降低反射开销；
 * - 若框架未就绪或不支持 Invoker，自动回退到标准反射调用；
 * - 缓存严格有界（上限 128 项），热重载卸载前清空，防止旧代 ClassLoader 引用残留。
 */
object ModernInvokerCache {

    private const val MAX_ENTRIES = 128

    private val originInvokers = ConcurrentHashMap<Method, XposedInterface.Invoker<*, Method>>()
    private val failedMethods = ConcurrentHashMap.newKeySet<Method>()

    fun clear() {
        originInvokers.clear()
        failedMethods.clear()
    }

    /**
     * 以 `Invoker.Type.ORIGIN` 调用目标方法（支持静态方法 `receiver = null` 与实例方法）。
     * 调用失败时若异常源自目标方法本身则向上传播，仅在 Invoker 获取不支持时回退至普通反射。
     */
    fun invokeOrigin(method: Method, receiver: Any?, vararg args: Any?): Any? {
        val invoker = resolveOriginInvoker(method)
        if (invoker != null) {
            return invoker.invoke(receiver, *args)
        }
        if (!method.isAccessible) {
            method.isAccessible = true
        }
        return method.invoke(receiver, *args)
    }

    private fun resolveOriginInvoker(method: Method): XposedInterface.Invoker<*, Method>? {
        originInvokers[method]?.let { return it }
        if (method in failedMethods) return null
        val xposed = ModernBridge.xposedModule ?: return null
        return try {
            val invoker = xposed.getInvoker(method).setType(XposedInterface.Invoker.Type.ORIGIN)
            if (originInvokers.size >= MAX_ENTRIES && !originInvokers.containsKey(method)) {
                originInvokers.clear()
            }
            originInvokers[method] = invoker
            invoker
        } catch (_: Throwable) {
            if (failedMethods.size >= MAX_ENTRIES) {
                failedMethods.clear()
            }
            failedMethods.add(method)
            null
        }
    }
}
