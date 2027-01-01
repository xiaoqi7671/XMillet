package io.github.univers629.millet.system

import android.os.SystemClock
import io.github.libxposed.api.XposedInterface
import io.github.univers629.millet.core.Logger
import io.github.univers629.millet.core.ModernHookInstaller
import io.github.univers629.millet.core.XReflect
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong

/**
 * 运行期探针：定位 HyperOS `DevicePolicyManagerService.isUidDeviceOwnerLocked(int)`
 * 对 `mOwners.getDeviceOwnerComponent()` 返回 null 调用 `getPackageName()` 导致的 NPE。
 *
 * 崩溃证据表明崩溃瞬间 `getDeviceOwnerComponent()` 为 null，但静态 owner 数据理应不可能为空。
 * 这里在 system_server 进程内直接读取 `mOwners` / `mData.mDeviceOwner` / `admin` 的真实运行期值：
 *  - 为空时把字段状态写入 XMillet 日志（限频，避免刷屏）；
 *  - 同时直接短路返回 false，阻止原方法进入必炸的 NPE 路径；
 *  - 非空时完全放行原实现，不改变设备所有者判断。
 */
object DeviceOwnerProbe {
    private const val ID = "S69_DPM_OWNER_PROBE"
    private const val NAME = "DevicePolicyManagerService#isUidDeviceOwnerLocked"
    private const val ID_OWNERS = "S70_OWNERS_COMPONENT_GUARD"
    private const val NAME_OWNERS = "Owners#getDeviceOwnerComponent"
    private const val NULL_LOG_INTERVAL_MS = 3_000L

    @Volatile private var getDeviceOwnerComponentMethod: Method? = null
    @Volatile private var hasDeviceOwnerMethod: Method? = null
    @Volatile private var reflectionUnavailableLogged = false

    private val nullHits = AtomicLong(0)
    private val lastNullLogAt = AtomicLong(0)
    private val lastExceptionLogAt = AtomicLong(0)

    fun install(xposed: XposedInterface, classLoader: ClassLoader) {
        installOwnersComponentGuard(xposed, classLoader)
        try {
            val dpmClass = XReflect.findClassIfExists(
                "com.android.server.devicepolicy.DevicePolicyManagerService",
                classLoader
            ) ?: run {
                Logger.alwaysWarn("设备所有者探测挂钩跳过: 未找到 DevicePolicyManagerService")
                return
            }
            val method = dpmClass.declaredMethods.firstOrNull { candidate ->
                candidate.name == "isUidDeviceOwnerLocked" &&
                    candidate.parameterCount == 1 &&
                    candidate.parameterTypes[0] == Int::class.javaPrimitiveType
            } ?: run {
                Logger.alwaysWarn("设备所有者探测挂钩跳过: 未找到 isUidDeviceOwnerLocked(int)")
                return
            }
            val installed = ModernHookInstaller.installOnExecutable(
                xposed,
                ID,
                NAME,
                method,
                onException = { t, param ->
                    val now = SystemClock.uptimeMillis()
                    if (now - lastExceptionLogAt.get() >= NULL_LOG_INTERVAL_MS &&
                        lastExceptionLogAt.compareAndSet(lastExceptionLogAt.get(), now)
                    ) {
                        val uid = (param.args.getOrNull(0) as? Int) ?: -1
                        Logger.alwaysWarn(
                            "DPM 设备所有者探测异常 uid=$uid ${t.javaClass.name}: ${t.message}\n" +
                                t.stackTraceToString()
                        )
                    }
                }
            ) { param ->
                val service = param.thisObject ?: return@installOnExecutable
                val component = runCatching { getDeviceOwnerComponent(service) }.getOrElse { t ->
                    if (!reflectionUnavailableLogged) {
                        reflectionUnavailableLogged = true
                        Logger.alwaysWarn(
                            "DPM 设备所有者探测反射失败 ${t.javaClass.simpleName}: ${t.message}"
                        )
                    }
                    return@installOnExecutable
                }
                if (component != null) return@installOnExecutable

                val uid = (param.args.getOrNull(0) as? Int) ?: -1
                val hit = nullHits.incrementAndGet()
                val now = SystemClock.uptimeMillis()
                val last = lastNullLogAt.get()
                if (now - last >= NULL_LOG_INTERVAL_MS && lastNullLogAt.compareAndSet(last, now)) {
                    Logger.alwaysWarn(buildNullReport(service, uid, hit, now))
                }
                // 没有有效的 DeviceOwner Component 时，原方法必然在 getPackageName() 处 NPE；
                // 返回 false 与“无有效 owner”语义一致，避免异常冒泡到通知投递链路。
                param.returnEarly(false)
            }
            if (!installed) {
                Logger.alwaysWarn("设备所有者探测挂钩安装失败: isUidDeviceOwnerLocked(int)")
            } else {
                Logger.alwaysWarn("设备所有者探测挂钩已安装: isUidDeviceOwnerLocked(int)")
            }
        } catch (t: Throwable) {
            Logger.alwaysWarn("设备所有者探测挂钩安装异常: ${t.javaClass.simpleName}: ${t.message}")
        }
    }


    /**
     * `Owners#getDeviceOwnerComponent()` 在源码中只是返回 `mData.mDeviceOwner.admin`（无 owner 时返回 null），
     * 但运行期探针已证实：`mDeviceOwner.admin` 非空时该方法实际返回了 null，导致调用方 NPE。
     * 这里以最高优先级直接按原始语义返回 admin，绕过运行期对该方法的错误改写；
     * 这样既修复崩溃，又保留设备所有者的正常识别。
     */
    private fun installOwnersComponentGuard(xposed: XposedInterface, classLoader: ClassLoader) {
        try {
            val ownersClass = XReflect.findClassIfExists(
                "com.android.server.devicepolicy.Owners",
                classLoader
            ) ?: run {
                Logger.alwaysWarn("Owners 组件守卫跳过: 未找到 Owners")
                return
            }
            val method = ownersClass.declaredMethods.firstOrNull { candidate ->
                candidate.name == "getDeviceOwnerComponent" && candidate.parameterCount == 0
            } ?: run {
                Logger.alwaysWarn("Owners 组件守卫跳过: 未找到 getDeviceOwnerComponent()")
                return
            }
            val installed = ModernHookInstaller.installOnExecutable(
                xposed,
                ID_OWNERS,
                NAME_OWNERS,
                method,
                priority = XposedInterface.PRIORITY_HIGHEST
            ) { param ->
                val owners = param.thisObject ?: return@installOnExecutable
                val admin = try {
                    val data = XReflect.getObjectField(owners, "mData") ?: return@installOnExecutable
                    val ownerInfo = XReflect.getObjectField(data, "mDeviceOwner")
                    if (ownerInfo == null) null else XReflect.getObjectField(ownerInfo, "admin")
                } catch (t: Throwable) {
                    if (!reflectionUnavailableLogged) {
                        reflectionUnavailableLogged = true
                        Logger.alwaysWarn(
                            "Owners 组件守卫反射失败 ${t.javaClass.simpleName}: ${t.message}"
                        )
                    }
                    return@installOnExecutable
                }
                // 与 Owners#getDeviceOwnerComponent() 原始字节码一致：
                // mDeviceOwner.admin 为 null 时返回 null，否则返回 admin。
                param.returnEarly(admin)
            }
            if (!installed) {
                Logger.alwaysWarn("Owners 组件守卫安装失败: getDeviceOwnerComponent()")
            } else {
                Logger.alwaysWarn("Owners 组件守卫已安装: getDeviceOwnerComponent() 按 admin 字段强制返回")
            }
        } catch (t: Throwable) {
            Logger.alwaysWarn("Owners 组件守卫安装异常: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun getDeviceOwnerComponent(service: Any): Any? {
        val owners = XReflect.getObjectField(service, "mOwners") ?: return null
        val method = getDeviceOwnerComponentMethod ?: findMethod(owners, "getDeviceOwnerComponent")?.also {
            getDeviceOwnerComponentMethod = it
        } ?: return null
        return method.invoke(owners)
    }

    private fun findMethod(target: Any, name: String): Method? {
        var current: Class<*>? = target.javaClass
        while (current != null && current != Any::class.java) {
            try {
                val method = current.getDeclaredMethod(name)
                method.isAccessible = true
                return method
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return null
    }

    private fun buildNullReport(service: Any, uid: Int, hit: Long, now: Long): String = buildString {
        append("DPM 设备所有者探测命中空 ComponentName: uid=").append(uid)
        append(" pid=").append(android.os.Process.myPid())
        append(" thread=").append(Thread.currentThread().name)
        append(" hit=").append(hit)
        append(" uptime=").append(now)
        try {
            val owners = XReflect.getObjectField(service, "mOwners")
            append("\n  mOwners=").append(describe(owners))
            val data = XReflect.getObjectField(owners, "mData")
            append("\n  mData=").append(describe(data))
            val ownerInfo = XReflect.getObjectField(data, "mDeviceOwner")
            val ownerUserId = XReflect.getIntFieldOr(data, "mDeviceOwnerUserId", default = Int.MIN_VALUE)
            val admin = XReflect.getObjectField(ownerInfo, "admin")
            append("\n  mDeviceOwnerUserId=").append(ownerUserId)
            append("\n  mDeviceOwner=").append(describe(ownerInfo))
            append("\n  mDeviceOwner.admin=").append(describe(admin))
            val hasOwnerMethod = hasDeviceOwnerMethod ?: owners?.let { findMethod(it, "hasDeviceOwner") }?.also {
                hasDeviceOwnerMethod = it
            }
            append("\n  hasDeviceOwner()=").append(runCatching { hasOwnerMethod?.invoke(owners) }.getOrElse { "ERR:${it.javaClass.simpleName}:${it.message}" })
            val componentMethod = getDeviceOwnerComponentMethod ?: owners?.let { findMethod(it, "getDeviceOwnerComponent") }?.also {
                getDeviceOwnerComponentMethod = it
            }
            append("\n  getDeviceOwnerComponent()=").append(
                runCatching { componentMethod?.invoke(owners) }.getOrElse { "ERR:${it.javaClass.simpleName}:${it.message}" }
            )
        } catch (t: Throwable) {
            append("\n  fieldDumpError=").append(t.javaClass.name).append(": ").append(t.message)
        }
    }

    private fun describe(value: Any?): String {
        if (value == null) return "null"
        return "${value.javaClass.name}@${Integer.toHexString(System.identityHashCode(value))}"
    }
}
