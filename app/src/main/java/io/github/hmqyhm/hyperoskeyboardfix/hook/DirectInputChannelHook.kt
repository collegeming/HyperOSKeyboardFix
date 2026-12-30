package io.github.hmqyhm.hyperoskeyboardfix.hook

import android.os.IBinder
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import io.github.hmqyhm.hyperoskeyboardfix.config.ConfigKeys
import io.github.hmqyhm.hyperoskeyboardfix.utils.HookLog
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method

/**
 * Direct channel. On this Android the two methods below only forward to
 * WindowManagerPolicy.interceptKeyBeforeQueueing / BeforeDispatching, so returning a value here
 * skips the whole policy (HyperOS included) while the normal native dispatch still happens.
 *
 * Android 17 signatures:
 *   interceptKeyBeforeDispatching(IBinder, KeyEvent): boolean   (used to be (…, int): long)
 *   interceptKeyBeforeQueueing(KeyEvent, int): int
 */
object DirectInputChannelHook {
    private const val CALLBACK_CLASS = "com.android.server.wm.InputManagerCallback"
    private const val ACTION_PASS_TO_USER = 1
    private const val FOREGROUND_GRACE_MS = 2000L

    /** Packages that only appear while MIUI shows its own shortcut panel, not a real target app. */
    private val SYSTEM_PACKAGES = setOf(
        "com.android.systemui",
        "com.miui.home",
        "com.android.launcher3",
        "com.miui.securitycenter",
    )

    @Volatile private var lastAppPackage: String? = null
    @Volatile private var lastAppAt = 0L

    fun install(classLoader: ClassLoader) {
        try {
            val callbackClass = XposedHelpers.findClass(CALLBACK_CLASS, classLoader)
            var installed = 0
            installed += installQueueing(callbackClass)
            installed += installDispatching(callbackClass)
            HookLog.i(
                "DIRECT_CHANNEL_HOOKS installed=$installed class=$CALLBACK_CLASS " +
                    "queueing=${findQueueing(callbackClass)?.let { signature(it) } ?: "none"} " +
                    "dispatching=${findDispatching(callbackClass)?.let { signature(it) } ?: "none"}",
            )
        } catch (error: Throwable) {
            HookLog.i(
                "DIRECT_CHANNEL_HOOKS failed class=$CALLBACK_CLASS " +
                    "reason=${error.javaClass.simpleName}: ${error.message}",
            )
        }
    }

    // ---- queueing ----

    private fun findQueueing(clazz: Class<*>): Method? = clazz.declaredMethods.firstOrNull { m ->
        m.name == "interceptKeyBeforeQueueing" &&
            m.returnType == Integer.TYPE &&
            m.parameterTypes.size == 2 &&
            m.parameterTypes[0] == KeyEvent::class.java &&
            m.parameterTypes[1] == Integer.TYPE
    }

    private fun installQueueing(clazz: Class<*>): Int {
        val method = findQueueing(clazz)
        if (method == null) {
            HookLog.i("DIRECT_CHANNEL_HOOK_SKIPPED method=interceptKeyBeforeQueueing reason=not_found")
            return 0
        }
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    val event = param.args.getOrNull(0) as? KeyEvent ?: return
                    if (!isPhysicalKeyboard(event)) return
                    if (MacroExecutor.consumeInjectedEvent(event)) {
                        param.result = ACTION_PASS_TO_USER
                        return
                    }
                    val context = directChannelContext(event) ?: return
                    if (MacroExecutor.handle(
                            event,
                            context.foregroundPackage,
                            context.config.keyboardMacros,
                        )
                    ) {
                        param.result = 0
                        return
                    }
                    param.result = ACTION_PASS_TO_USER
                } catch (error: Throwable) {
                    logException("interceptKeyBeforeQueueing", error)
                }
            }
        })
        HookLog.i("DIRECT_CHANNEL_HOOK_INSTALLED signature=${signature(method)} action=pass_to_user")
        return 1
    }

    // ---- dispatching ----

    private fun findDispatching(clazz: Class<*>): Method? = clazz.declaredMethods.firstOrNull { m ->
        m.name == "interceptKeyBeforeDispatching" &&
            m.parameterTypes.size == 2 &&
            m.parameterTypes[0] == IBinder::class.java &&
            m.parameterTypes[1] == KeyEvent::class.java
    }

    private fun installDispatching(clazz: Class<*>): Int {
        val method = findDispatching(clazz)
        if (method == null) {
            HookLog.i("DIRECT_CHANNEL_HOOK_SKIPPED method=interceptKeyBeforeDispatching reason=not_found")
            return 0
        }
        val booleanResult = method.returnType == java.lang.Boolean.TYPE
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    val event = param.args.getOrNull(1) as? KeyEvent ?: return
                    if (!isPhysicalKeyboard(event)) return
                    if (MacroExecutor.consumeInjectedEvent(event)) {
                        param.result = if (booleanResult) true else -1L
                        return
                    }
                    if (directChannelContext(event) == null) return
                    // false / 0: dispatch the event to the focused window instead of consuming it.
                    param.result = if (booleanResult) false else 0L
                } catch (error: Throwable) {
                    logException("interceptKeyBeforeDispatching", error)
                }
            }
        })
        HookLog.i(
            "DIRECT_CHANNEL_HOOK_INSTALLED signature=${signature(method)} " +
                "action=dispatch_to_app",
        )
        return 1
    }

    // ---- decision ----

    private fun isPhysicalKeyboard(event: KeyEvent): Boolean =
        event.deviceId >= 0 &&
            event.source and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD

    /**
     * Only shortcut-shaped keys are taken from the policy. Power, volume, Back, Home and ordinary
     * typing keep the normal path, so the phone stays usable while an allowlisted app is in front.
     */
    private fun isShortcutEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_META_LEFT || code == KeyEvent.KEYCODE_META_RIGHT) return true
        if (code == KeyEvent.KEYCODE_ALT_LEFT || code == KeyEvent.KEYCODE_ALT_RIGHT) return true
        if (code == KeyEvent.KEYCODE_CTRL_LEFT || code == KeyEvent.KEYCODE_CTRL_RIGHT) return true
        if (code in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12) return true
        val meta = event.metaState and (
            KeyEvent.META_META_ON or
                KeyEvent.META_ALT_ON or
                KeyEvent.META_CTRL_ON or
                KeyEvent.META_FUNCTION_ON
            )
        return meta != 0
    }

    private fun directChannelContext(event: KeyEvent): ChannelContext? {
        if (!isPhysicalKeyboard(event)) return null
        if (!isShortcutEvent(event)) return null
        val config = ConfigProviderClient.snapshot()
        if (!config.masterEnabled || config.inputMode != ConfigKeys.INPUT_MODE_DIRECT) return null
        val foreground = resolveForeground() ?: return null
        if (foreground !in config.whitelist) return null
        return ChannelContext(config, foreground)
    }

    /**
     * MIUI's shortcut panel takes the focus for a moment after Meta goes down, so the focused
     * activity briefly reads as SystemUI. Keep the last real app for a short grace period.
     */
    private fun resolveForeground(): String? {
        val now = SystemClock.elapsedRealtime()
        val current = AutoImeController.currentForegroundPackage()
        if (current != null && current !in SYSTEM_PACKAGES) {
            lastAppPackage = current
            lastAppAt = now
            return current
        }
        val previous = lastAppPackage
        if (previous != null && now - lastAppAt <= FOREGROUND_GRACE_MS) return previous
        return current
    }

    private fun signature(method: Method): String =
        "${method.returnType.name} ${method.name}(" +
            method.parameterTypes.joinToString { it.name } + ")"

    private fun logException(methodName: String, error: Throwable) {
        HookLog.i(
            "ERROR direct_channel method=$methodName " +
                "exception=${error.javaClass.simpleName}: ${error.message}",
        )
    }

    private data class ChannelContext(
        val config: ConfigProviderClient.ConfigSnapshot,
        val foregroundPackage: String,
    )
}
