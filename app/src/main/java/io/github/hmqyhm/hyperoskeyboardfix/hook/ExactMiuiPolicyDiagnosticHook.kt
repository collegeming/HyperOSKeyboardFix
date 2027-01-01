package io.github.hmqyhm.hyperoskeyboardfix.hook

import android.content.ComponentName
import android.os.IBinder
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import io.github.hmqyhm.hyperoskeyboardfix.config.ConfigKeys
import io.github.hmqyhm.hyperoskeyboardfix.utils.HookLog
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method

object ExactMiuiPolicyDiagnosticHook {
    private const val TARGET_CLASS =
        "com.android.server.policy.BaseMiuiPhoneWindowManager"
    private val KEY_COMBINATION_MANAGER_CLASSES = listOf(
        "com.android.server.input.KeyCombinationManager",
        "com.android.server.policy.KeyCombinationManager",
    )
    private const val MIUI_KEY_INTERCEPT_CLASS =
        "com.android.server.policy.MiuiKeyInterceptExtend"
    private val MIUI_KEY_INTERCEPT_METHODS = listOf(
        "getKeyInterceptTypeBeforeQueueing",
        "getKeyInterceptTypeBeforeDispatching",
    )
    private const val KEYBOARD_COMBINATION_STUB_CLASS =
        "com.android.server.input.KeyboardCombinationManagerStubImpl"
    private const val KEYBOARD_COMBINATION_RULE_CLASS =
        "com.android.server.policy.KeyboardCombinationRule"
    private const val PHONE_WINDOW_MANAGER_CLASS =
        "com.android.server.policy.PhoneWindowManager"
    private const val KEY_GESTURE_EVENT_CLASS =
        "android.hardware.input.KeyGestureEvent"
    private const val STATUS_BAR_MANAGER_SERVICE_CLASS =
        "com.android.server.statusbar.StatusBarManagerService"
    private const val MIUI_SKIP_FOCUSED_APP_METHOD = "shouldSkipForFocusedApp"
    private const val INTERCEPT_TYPE_PASS_TO_APP = 1

    fun install(classLoader: ClassLoader) {
        val clazz = try {
            XposedHelpers.findClassIfExists(TARGET_CLASS, classLoader)
        } catch (error: Throwable) {
            logHookException("<class_lookup>", error)
            null
        }
        if (clazz == null) {
            HookLog.i("EXACT_HOOK_SKIPPED class=$TARGET_CLASS reason=not_found")
            return
        }

        installExact(
            clazz = clazz,
            methodName = "interceptKeyBeforeDispatching",
            parameterTypes = arrayOf(
                IBinder::class.java,
                KeyEvent::class.java,
                Integer.TYPE,
            ),
            returnType = java.lang.Long.TYPE,
        )
        // Android 17 replaced the three-argument long return with this
        // boolean method in BaseMiuiPhoneWindowManager.
        installExact(
            clazz = clazz,
            methodName = "interceptKeyBeforeDispatching",
            parameterTypes = arrayOf(
                IBinder::class.java,
                KeyEvent::class.java,
            ),
            returnType = java.lang.Boolean.TYPE,
        )
        installExact(
            clazz = clazz,
            methodName = "handleAltTab",
            parameterTypes = arrayOf(KeyEvent::class.java),
            returnType = Void.TYPE,
        )
        installExact(
            clazz = clazz,
            methodName = "handleMetaKey",
            parameterTypes = arrayOf(KeyEvent::class.java),
            returnType = Void.TYPE,
        )
        installExact(
            clazz = clazz,
            methodName = "disableAOSPShortcut",
            parameterTypes = arrayOf(KeyEvent::class.java),
            returnType = java.lang.Boolean.TYPE,
        )
        installKeyCombinationManager(classLoader)
        installMiuiKeyInterceptHooks(classLoader)
        installMiuiSkipFocusedAppHook(classLoader)
        installShortcutBypassHooks(classLoader)
        installKeyGestureBypass(classLoader)
        installNotificationPanelBypass(classLoader)
    }

    /**
     * HyperOS asks MiuiKeyInterceptExtend.shouldSkipForFocusedApp(KeyEvent) at
     * the start of KeyGestureController's queueing, dispatching and unhandled
     * shortcut paths. Returning true here stops the system from consuming a
     * hardware shortcut before it can reach the focused app. This is the same
     * gate HyperOS uses for its built-in special windows (for example
     * com.netease.uuremote), applied to the module's own whitelist.
     */
    private fun installMiuiSkipFocusedAppHook(classLoader: ClassLoader): Int {
        val clazz = try {
            XposedHelpers.findClassIfExists(MIUI_KEY_INTERCEPT_CLASS, classLoader)
        } catch (error: Throwable) {
            logHookException(MIUI_KEY_INTERCEPT_CLASS, "<class_lookup>", error)
            null
        }
        if (clazz == null) {
            HookLog.i(
                "MIUI_SKIP_FOCUSED_APP_HOOK_SKIPPED class=$MIUI_KEY_INTERCEPT_CLASS " +
                    "reason=not_found",
            )
            return 0
        }
        return try {
            val method = clazz.getDeclaredMethod(MIUI_SKIP_FOCUSED_APP_METHOD, KeyEvent::class.java)
            if (method.returnType != java.lang.Boolean.TYPE) {
                HookLog.i(
                    "MIUI_SKIP_FOCUSED_APP_HOOK_SKIPPED class=${clazz.name} " +
                        "method=$MIUI_SKIP_FOCUSED_APP_METHOD reason=return_type_mismatch",
                )
                return 0
            }
            XposedBridge.hookMethod(
                method,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val event = param.args.filterIsInstance<KeyEvent>().firstOrNull() ?: return
                            val foreground = shortcutBypassForeground(event) ?: return
                            param.result = true
                            HookLog.i(
                                "MIUI_SKIP_FOCUSED_APP_ALLOWED method=$MIUI_SKIP_FOCUSED_APP_METHOD " +
                                    "action=${event.action} " +
                                    "keyName=${KeyEvent.keyCodeToString(event.keyCode)} " +
                                    "foreground=$foreground",
                            )
                        } catch (error: Throwable) {
                            logHookException(clazz.name, MIUI_SKIP_FOCUSED_APP_METHOD, error)
                        }
                    }
                },
            )
            HookLog.i(
                "MIUI_SKIP_FOCUSED_APP_HOOK_INSTALLED class=${clazz.name} " +
                    "method=$MIUI_SKIP_FOCUSED_APP_METHOD",
            )
            1
        } catch (error: Throwable) {
            HookLog.i(
                "MIUI_SKIP_FOCUSED_APP_HOOK_SKIPPED class=${clazz.name} " +
                    "method=$MIUI_SKIP_FOCUSED_APP_METHOD reason=${error.javaClass.simpleName}",
            )
            0
        }
    }

    /**
     * Win+N still reaches Android's notification panel even after the key
     * combination and PhoneWindowManager gesture paths are blocked. Stop the
     * final system-side panel expansion for a whitelisted foreground app.
     */
    private fun installNotificationPanelBypass(classLoader: ClassLoader) {
        var installed = 0
        val pwmClass = try {
            XposedHelpers.findClassIfExists(PHONE_WINDOW_MANAGER_CLASS, classLoader)
        } catch (error: Throwable) {
            logHookException(PHONE_WINDOW_MANAGER_CLASS, "<class_lookup>", error)
            null
        }
        if (pwmClass != null) {
            installed += installVoidNotificationBypass(
                pwmClass,
                "toggleNotificationPanel",
                emptyArray(),
            )
        }
        val statusBarClass = try {
            XposedHelpers.findClassIfExists(STATUS_BAR_MANAGER_SERVICE_CLASS, classLoader)
        } catch (error: Throwable) {
            logHookException(STATUS_BAR_MANAGER_SERVICE_CLASS, "<class_lookup>", error)
            null
        }
        if (statusBarClass != null) {
            installed += installVoidNotificationBypass(
                statusBarClass,
                "expandNotificationsPanel",
                emptyArray(),
            )
            installed += installVoidNotificationBypass(
                statusBarClass,
                "togglePanel",
                emptyArray(),
            )
        } else {
            HookLog.i(
                "NOTIFICATION_BYPASS_HOOK_SKIPPED class=$STATUS_BAR_MANAGER_SERVICE_CLASS " +
                    "reason=not_found",
            )
        }
        HookLog.i("NOTIFICATION_BYPASS_HOOKS installed=$installed")
    }

    private fun installVoidNotificationBypass(
        clazz: Class<*>,
        methodName: String,
        parameterTypes: Array<Class<*>>,
    ): Int {
        return try {
            val method = clazz.getDeclaredMethod(methodName, *parameterTypes)
            XposedBridge.hookMethod(
                method,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val foreground = shortcutBypassForeground(null) ?: return
                            param.result = null
                            HookLog.i(
                                "NOTIFICATION_BYPASS_BLOCKED class=${method.declaringClass.name} " +
                                    "method=$methodName foreground=$foreground",
                            )
                        } catch (error: Throwable) {
                            logHookException(method.declaringClass.name, methodName, error)
                        }
                    }
                },
            )
            HookLog.i(
                "NOTIFICATION_BYPASS_HOOK_INSTALLED class=${clazz.name} method=$methodName",
            )
            1
        } catch (error: Throwable) {
            HookLog.i(
                "NOTIFICATION_BYPASS_HOOK_SKIPPED class=${clazz.name} " +
                    "method=$methodName reason=${error.javaClass.simpleName}",
            )
            0
        }
    }

    /**
     * HyperOS 4.1 dispatches resolved keyboard gestures (Win+E, Win+I, Win+N,
     * ...) through PhoneWindowManager.handleKeyGestureEvent and launches
     * Android apps from there. Current MIUI policy hooks run too early to stop
     * that launch, so keep the whole gesture with a whitelisted foreground app.
     */
    private fun installKeyGestureBypass(classLoader: ClassLoader): Int {
        val pwmClass = try {
            XposedHelpers.findClassIfExists(PHONE_WINDOW_MANAGER_CLASS, classLoader)
        } catch (error: Throwable) {
            logHookException(PHONE_WINDOW_MANAGER_CLASS, "<class_lookup>", error)
            null
        }
        if (pwmClass == null) {
            HookLog.i(
                "KEY_GESTURE_BYPASS_HOOK_SKIPPED class=$PHONE_WINDOW_MANAGER_CLASS " +
                    "reason=not_found",
            )
            return 0
        }
        val gestureClass = try {
            XposedHelpers.findClassIfExists(KEY_GESTURE_EVENT_CLASS, classLoader)
                ?: Class.forName(KEY_GESTURE_EVENT_CLASS)
        } catch (error: Throwable) {
            HookLog.i(
                "KEY_GESTURE_BYPASS_HOOK_SKIPPED class=$KEY_GESTURE_EVENT_CLASS " +
                    "reason=${error.javaClass.simpleName}",
            )
            return 0
        }
        return try {
            val method = pwmClass.getDeclaredMethod(
                "handleKeyGestureEvent",
                gestureClass,
                IBinder::class.java,
            )
            XposedBridge.hookMethod(
                method,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val gesture = param.args.getOrNull(0) ?: return
                            val foreground = shortcutBypassForeground(null) ?: return
                            val keycodes = try {
                                XposedHelpers.callMethod(gesture, "getKeycodes") as? IntArray
                            } catch (_: Throwable) {
                                null
                            }
                            param.result = null
                            HookLog.i(
                                "KEY_GESTURE_BYPASS_BLOCKED class=$PHONE_WINDOW_MANAGER_CLASS " +
                                    "method=handleKeyGestureEvent " +
                                    "keycodes=${keycodes?.joinToString(",") ?: "unknown"} " +
                                    "foreground=$foreground",
                            )
                        } catch (error: Throwable) {
                            logHookException(PHONE_WINDOW_MANAGER_CLASS, "handleKeyGestureEvent", error)
                        }
                    }
                },
            )
            HookLog.i(
                "KEY_GESTURE_BYPASS_HOOK_INSTALLED class=$PHONE_WINDOW_MANAGER_CLASS " +
                    "method=handleKeyGestureEvent",
            )
            1
        } catch (error: Throwable) {
            HookLog.i(
                "KEY_GESTURE_BYPASS_HOOK_SKIPPED class=$PHONE_WINDOW_MANAGER_CLASS " +
                    "method=handleKeyGestureEvent reason=${error.javaClass.simpleName}",
            )
            0
        }
    }

    /**
     * HyperOS 4.1 routes configured two-key shortcuts through
     * KeyboardCombinationManagerStubImpl and KeyboardCombinationRule.
     * Keep these paths from launching Android apps while a whitelisted app
     * owns the keyboard. This is intentionally independent of the selected
     * input mode, so both direct and compatibility mode get the bypass.
     */
    private fun installShortcutBypassHooks(classLoader: ClassLoader) {
        var installed = 0
        for (className in KEY_COMBINATION_MANAGER_CLASSES) {
            val clazz = try {
                XposedHelpers.findClassIfExists(className, classLoader)
            } catch (error: Throwable) {
                logHookException(className, "<class_lookup>", error)
                null
            } ?: continue
            installed += installBooleanEventBypass(
                clazz,
                "interceptKeyLocked",
                arrayOf<Class<*>>(KeyEvent::class.java, java.lang.Boolean.TYPE),
            )
            installed += installBooleanEventBypass(
                clazz,
                "shouldConsumedKey",
                arrayOf<Class<*>>(KeyEvent::class.java),
            )
        }

        val stubClass = try {
            XposedHelpers.findClassIfExists(KEYBOARD_COMBINATION_STUB_CLASS, classLoader)
        } catch (error: Throwable) {
            logHookException(KEYBOARD_COMBINATION_STUB_CLASS, "<class_lookup>", error)
            null
        }
        if (stubClass != null) {
            installed += installBooleanEventBypass(
                stubClass,
                "interceptKey",
                arrayOf<Class<*>>(KeyEvent::class.java),
            )
            installed += installKeyboardCombinationExecutorBypass(stubClass)
        } else {
            HookLog.i(
                "SHORTCUT_BYPASS_HOOK_SKIPPED class=$KEYBOARD_COMBINATION_STUB_CLASS " +
                    "reason=not_found",
            )
        }

        val ruleClass = try {
            XposedHelpers.findClassIfExists(KEYBOARD_COMBINATION_RULE_CLASS, classLoader)
        } catch (error: Throwable) {
            logHookException(KEYBOARD_COMBINATION_RULE_CLASS, "<class_lookup>", error)
            null
        }
        if (ruleClass != null) {
            installed += installKeyboardCombinationRuleBypass(ruleClass)
        } else {
            HookLog.i(
                "SHORTCUT_BYPASS_HOOK_SKIPPED class=$KEYBOARD_COMBINATION_RULE_CLASS " +
                    "reason=not_found",
            )
        }
        HookLog.i("SHORTCUT_BYPASS_HOOKS installed=$installed")
    }

    private fun installBooleanEventBypass(
        clazz: Class<*>,
        methodName: String,
        parameterTypes: Array<Class<*>>,
    ): Int {
        return try {
            val method = clazz.getDeclaredMethod(methodName, *parameterTypes)
            if (method.returnType != java.lang.Boolean.TYPE) {
                HookLog.i(
                    "SHORTCUT_BYPASS_HOOK_SKIPPED class=${clazz.name} " +
                        "method=$methodName reason=return_type_mismatch",
                )
                return 0
            }
            XposedBridge.hookMethod(
                method,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val event = param.args.filterIsInstance<KeyEvent>().firstOrNull() ?: return
                            val foreground = shortcutBypassForeground(event) ?: return
                            param.result = false
                            HookLog.i(
                                "SHORTCUT_BYPASS_BLOCKED class=${method.declaringClass.name} " +
                                    "method=$methodName " +
                                    "action=${event.action} " +
                                    "keyName=${KeyEvent.keyCodeToString(event.keyCode)} " +
                                    "foreground=$foreground",
                            )
                        } catch (error: Throwable) {
                            logHookException(method.declaringClass.name, methodName, error)
                        }
                    }
                },
            )
            HookLog.i("SHORTCUT_BYPASS_HOOK_INSTALLED class=${clazz.name} method=$methodName")
            1
        } catch (error: Throwable) {
            HookLog.i(
                "SHORTCUT_BYPASS_HOOK_SKIPPED class=${clazz.name} " +
                    "method=$methodName reason=${error.javaClass.simpleName}",
            )
            0
        }
    }

    private fun installKeyboardCombinationExecutorBypass(clazz: Class<*>): Int {
        return try {
            val method = clazz.getDeclaredMethod(
                "interceptKeyboardCombination",
                Integer.TYPE,
                Integer.TYPE,
                java.lang.Boolean.TYPE,
            )
            if (method.returnType != java.lang.Boolean.TYPE) {
                HookLog.i(
                    "SHORTCUT_BYPASS_HOOK_SKIPPED class=${clazz.name} " +
                        "method=interceptKeyboardCombination reason=return_type_mismatch",
                )
                return 0
            }
            XposedBridge.hookMethod(
                method,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val foreground = shortcutBypassForeground(null) ?: return
                            param.result = false
                            HookLog.i(
                                "SHORTCUT_BYPASS_BLOCKED class=${clazz.name} " +
                                    "method=interceptKeyboardCombination " +
                                    "keyCode=${param.args.getOrNull(0)} " +
                                    "metaState=${param.args.getOrNull(1)} " +
                                    "down=${param.args.getOrNull(2)} " +
                                    "foreground=$foreground",
                            )
                        } catch (error: Throwable) {
                            logHookException(clazz.name, "interceptKeyboardCombination", error)
                        }
                    }
                },
            )
            HookLog.i(
                "SHORTCUT_BYPASS_HOOK_INSTALLED class=${clazz.name} " +
                    "method=interceptKeyboardCombination",
            )
            1
        } catch (error: Throwable) {
            HookLog.i(
                "SHORTCUT_BYPASS_HOOK_SKIPPED class=${clazz.name} " +
                    "method=interceptKeyboardCombination reason=${error.javaClass.simpleName}",
            )
            0
        }
    }

    private fun installKeyboardCombinationRuleBypass(clazz: Class<*>): Int {
        return try {
            val method = clazz.getDeclaredMethod("triggerFunction")
            XposedBridge.hookMethod(
                method,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val foreground = shortcutBypassForeground(null) ?: return
                            param.result = null
                            HookLog.i(
                                "SHORTCUT_RULE_BLOCKED class=${clazz.name} " +
                                    "method=triggerFunction foreground=$foreground",
                            )
                        } catch (error: Throwable) {
                            logHookException(clazz.name, "triggerFunction", error)
                        }
                    }
                },
            )
            HookLog.i(
                "SHORTCUT_BYPASS_HOOK_INSTALLED class=${clazz.name} method=triggerFunction",
            )
            1
        } catch (error: Throwable) {
            HookLog.i(
                "SHORTCUT_BYPASS_HOOK_SKIPPED class=${clazz.name} " +
                    "method=triggerFunction reason=${error.javaClass.simpleName}",
            )
            0
        }
    }

    /**
     * Whether a hardware shortcut must stay with a whitelisted foreground app.
     * Called from hooks that do not have a KeyEvent as well, in which case the
     * caller is already a keyboard-combination executor and only foreground
     * ownership has to be checked.
     */
    private fun shortcutBypassForeground(event: KeyEvent?): String? {
        if (event != null) {
            if (isModuleInjectedEvent(event)) return null
            if (!isPhysicalKeyboardEvent(event)) return null
            if (!isShortcutCandidate(event)) return null
        }
        val snapshot = ConfigProviderClient.snapshot()
        if (!snapshot.masterEnabled || !snapshot.allShortcutsEnabled) return null
        val foreground = lookupForegroundPackage() ?: return null
        if (foreground !in snapshot.whitelist) return null
        return foreground
    }

    private fun installKeyCombinationManager(classLoader: ClassLoader) {
        var installed = 0
        for (className in KEY_COMBINATION_MANAGER_CLASSES) {
            val clazz = try {
                XposedHelpers.findClassIfExists(className, classLoader)
            } catch (error: Throwable) {
                logHookException(className, "<class_lookup>", error)
                null
            } ?: continue
            installExact(
                clazz = clazz,
                methodName = "interceptKey",
                parameterTypes = arrayOf(
                    KeyEvent::class.java,
                    java.lang.Boolean.TYPE,
                ),
                returnType = java.lang.Boolean.TYPE,
            )
            installExact(
                clazz = clazz,
                methodName = "isKeyConsumed",
                parameterTypes = arrayOf(KeyEvent::class.java),
                returnType = java.lang.Boolean.TYPE,
            )
            installed++
        }
        if (installed == 0) {
            HookLog.i(
                "EXACT_HOOK_SKIPPED classes=$KEY_COMBINATION_MANAGER_CLASSES " +
                    "methods=interceptKey,isKeyConsumed reason=not_found",
            )
        }
    }

    /**
     * MIUI 4 on Android 17 routes Meta/Alt shortcuts through MiuiKeyInterceptExtend.
     * Its two stage methods decide whether a key goes to MIUI, AOSP, or the app.
     * For a whitelisted foreground app, return MIUI's "pass to app" value before
     * KeyCombinationManager or MIUI's shortcut handlers can consume the key.
     */
    private fun installMiuiKeyInterceptHooks(classLoader: ClassLoader) {
        val clazz = try {
            XposedHelpers.findClassIfExists(MIUI_KEY_INTERCEPT_CLASS, classLoader)
        } catch (error: Throwable) {
            logHookException(MIUI_KEY_INTERCEPT_CLASS, "<class_lookup>", error)
            null
        }
        if (clazz == null) {
            HookLog.i(
                "MIUI_INTERCEPT_HOOK_SKIPPED class=$MIUI_KEY_INTERCEPT_CLASS reason=not_found",
            )
            return
        }
        var installed = 0
        for (methodName in MIUI_KEY_INTERCEPT_METHODS) {
            val methods = clazz.declaredMethods.filter { method ->
                method.name == methodName &&
                    method.returnType == Integer.TYPE &&
                    method.parameterTypes.size == 3 &&
                    method.parameterTypes[0] == KeyEvent::class.java
            }
            if (methods.isEmpty()) {
                HookLog.i(
                    "MIUI_INTERCEPT_HOOK_SKIPPED class=${clazz.name} " +
                        "method=$methodName reason=not_found",
                )
                continue
            }
            for (method in methods) {
                XposedBridge.hookMethod(method, miuiInterceptCallback(method))
                installed++
                HookLog.i("MIUI_INTERCEPT_HOOK_INSTALLED signature=${signature(method)}")
            }
        }
        HookLog.i("MIUI_INTERCEPT_HOOKS installed=$installed")
    }

    private fun miuiInterceptCallback(method: Method) = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            try {
                val event = param.args.filterIsInstance<KeyEvent>().firstOrNull() ?: return
                if (isModuleInjectedEvent(event)) return
                if (!isPhysicalKeyboardEvent(event)) return
                val snapshot = ConfigProviderClient.snapshot()
                if (
                    !snapshot.masterEnabled ||
                    snapshot.inputMode != ConfigKeys.INPUT_MODE_COMPATIBILITY ||
                    !snapshot.allShortcutsEnabled ||
                    !isShortcutCandidate(event)
                ) return
                val foreground = lookupForegroundPackage() ?: return
                if (foreground !in snapshot.whitelist) return
                param.result = INTERCEPT_TYPE_PASS_TO_APP
                HookLog.i(
                    "MIUI_KEY_PASS_TO_APP method=${method.name} " +
                        "action=${event.action} " +
                        "keyName=${KeyEvent.keyCodeToString(event.keyCode)} " +
                        "metaState=${metaStateName(event.metaState)} " +
                        "foreground=$foreground",
                )
            } catch (error: Throwable) {
                logHookException(method.declaringClass.name, method.name, error)
            }
        }
    }

    private fun installExact(
        clazz: Class<*>,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        returnType: Class<*>,
    ) {
        try {
            val method = clazz.getDeclaredMethod(methodName, *parameterTypes)
            if (method.returnType != returnType) {
                HookLog.i(
                    "EXACT_HOOK_SKIPPED class=${clazz.name} method=$methodName " +
                        "reason=return_type_mismatch expected=${returnType.name} " +
                        "actual=${method.returnType.name}",
                )
                return
            }
            XposedBridge.hookMethod(method, exactCallback(method))
            HookLog.i(
                "EXACT_HOOK_INSTALLED " +
                    "class=${method.declaringClass.name} " +
                    "method=${method.name} " +
                    "signature=${signature(method)}",
            )
        } catch (error: NoSuchMethodException) {
            HookLog.i(
                "EXACT_HOOK_SKIPPED class=${clazz.name} method=$methodName " +
                    "reason=not_found",
            )
        } catch (error: Throwable) {
            logHookException(methodName, error)
        }
    }

    private fun exactCallback(method: Method) = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            try {
                val event = param.args.filterIsInstance<KeyEvent>().firstOrNull() ?: return
                if (isModuleInjectedEvent(event)) {
                    when (method.name) {
                        "interceptKeyBeforeDispatching" -> param.result =
                            if (method.returnType == java.lang.Boolean.TYPE) false else 0L
                        "handleAltTab", "handleMetaKey" -> param.result = null
                        "disableAOSPShortcut" -> param.result = true
                        "interceptKey", "isKeyConsumed" -> param.result = false
                    }
                    return
                }
                if (!isPhysicalKeyboardEvent(event)) return

                val snapshot = ConfigProviderClient.snapshot()
                val logExactPath = isRequestedDiagnosticEvent(event)
                val logDisableResult = method.name == "disableAOSPShortcut" &&
                    event.keyCode in DISABLE_RESULT_KEYS
                val configurableEvent = isShortcutCandidate(event)
                val macroCandidate = snapshot.keyboardMacrosEnabled && snapshot.keyboardMacros.any {
                    it.enabled && it.triggerKeyCode == event.keyCode
                }
                if (
                    !logExactPath && !logDisableResult &&
                    !configurableEvent && !macroCandidate
                ) return

                val context = buildContext(event, snapshot)
                param.setObjectExtra(EXTRA_CONTEXT, context)
                param.setObjectExtra(EXTRA_LOG_EXACT_PATH, logExactPath)
                if (logExactPath) {
                    HookLog.i(pathEnter(method, context))
                }
                when (method.name) {
                    "interceptKeyBeforeDispatching" -> {
                        if (context.masterEnabled && context.whitelisted) {
                            val foreground = context.foregroundPackage
                            if (
                                foreground != null &&
                                snapshot.keyboardMacrosEnabled && MacroExecutor.handle(
                                    event,
                                    foreground,
                                    snapshot.keyboardMacros,
                                )
                            ) {
                                param.setObjectExtra(EXTRA_EVENT_CONSUMED, true)
                                param.result =
                                    if (method.returnType == java.lang.Boolean.TYPE) true else -1L
                                return
                            }
                        }
                        if (context.takeoverEnabled) {
                            param.result =
                                if (method.returnType == java.lang.Boolean.TYPE) false else 0L
                        }
                    }

                    "handleAltTab" -> {
                        if (
                            context.takeoverEnabled &&
                            (isAltTab(event) || isAltKey(event.keyCode))
                        ) {
                            param.result = null
                        }
                    }

                    "handleMetaKey" -> {
                        if (
                            context.takeoverEnabled &&
                            (
                                isMetaKey(event.keyCode) ||
                                    event.metaState and KeyEvent.META_META_ON != 0
                                )
                        ) {
                            param.result = null
                        }
                    }

                    "disableAOSPShortcut" -> {
                        if (context.takeoverEnabled) {
                            param.result = true
                        }
                    }

                    "interceptKey", "isKeyConsumed" -> {
                        if (context.takeoverEnabled) {
                            param.result = false
                            if (method.name == "interceptKey") {
                                HookLog.i(
                                    "SYSTEM_SHORTCUT_BLOCKED " +
                                        "keyName=${KeyEvent.keyCodeToString(event.keyCode)}",
                                )
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                logHookException(method.declaringClass.name, method.name, error)
            }
        }

        override fun afterHookedMethod(param: MethodHookParam) {
            val context = param.getObjectExtra(EXTRA_CONTEXT) as? ExactContext ?: return
            try {
                val originalResult = originalResult(method, param)
                if (param.getObjectExtra(EXTRA_LOG_EXACT_PATH) == true) {
                    HookLog.i(
                        "EXACT_PATH_EXIT " +
                            "class=${method.declaringClass.name} " +
                            "method=${method.name} " +
                            "originalResult=$originalResult",
                    )
                }
                if (method.name == "disableAOSPShortcut") {
                    HookLog.i(
                        "DISABLE_AOSP_SHORTCUT_RESULT " +
                            "keyName=${KeyEvent.keyCodeToString(context.event.keyCode)} " +
                            "originalResult=$originalResult",
                    )
                }
                if (
                    method.name == "interceptKeyBeforeDispatching" &&
                    context.takeoverEnabled &&
                    param.getObjectExtra(EXTRA_EVENT_CONSUMED) != true
                ) {
                    when {
                        method.returnType == java.lang.Long.TYPE && param.result == -1L ->
                            param.result = 0L
                        method.returnType == java.lang.Boolean.TYPE && param.result == true ->
                            param.result = false
                    }
                }
            } catch (error: Throwable) {
                logHookException(method.declaringClass.name, method.name, error)
            }
        }
    }

    private fun buildContext(
        event: KeyEvent,
        config: ConfigProviderClient.ConfigSnapshot,
    ): ExactContext {
        val foregroundPackage = lookupForegroundPackage()
        val whitelist = config.whitelist.sorted()
        whitelist.forEachIndexed { index, candidate ->
            HookLog.i(
                "WHITELIST_COMPARE package=${foregroundPackage ?: "null"} " +
                    "candidate[$index]=$candidate",
            )
        }
        val whitelisted = foregroundPackage != null &&
            foregroundPackage in config.whitelist
        val baseEnabled = config.masterEnabled &&
            config.inputMode == ConfigKeys.INPUT_MODE_COMPATIBILITY &&
            whitelisted
        val metaModeEnabled = baseEnabled &&
            config.allShortcutsEnabled
        val altTabModeEnabled = baseEnabled &&
            config.allShortcutsEnabled
        val ctrlModeEnabled = baseEnabled &&
            config.allShortcutsEnabled
        val shortcutEnabled = config.allShortcutsEnabled
        val takeoverEnabled = when {
            isMetaKey(event.keyCode) -> metaModeEnabled
            isAltKey(event.keyCode) -> altTabModeEnabled
            isCtrlKey(event.keyCode) -> ctrlModeEnabled
            isModifiedShortcut(event) || isFunctionKey(event.keyCode) ->
                baseEnabled && shortcutEnabled
            else -> false
        }
        HookLog.i(
            "WHITELIST_COMPARE package=${foregroundPackage ?: "null"} " +
                "contains=$whitelisted",
        )
        HookLog.i(
            "SHORTCUT_COMPARE lookupKey=all " +
                "storedValue=$shortcutEnabled " +
                "allShortcutsEnabled=${config.allShortcutsEnabled}",
        )
        return ExactContext(
            event = event,
            masterEnabled = config.masterEnabled,
            foregroundPackage = foregroundPackage,
            whitelisted = whitelisted,
            shortcutEnabled = shortcutEnabled,
            takeoverEnabled = takeoverEnabled,
            metaModeEnabled = metaModeEnabled,
            altTabModeEnabled = altTabModeEnabled,
        )
    }

    private fun pathEnter(method: Method, context: ExactContext): String {
        val event = context.event
        val isMetaPressed = event.metaState and KeyEvent.META_META_ON != 0 ||
            event.keyCode == KeyEvent.KEYCODE_META_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_META_RIGHT
        val isAltPressed = event.metaState and KeyEvent.META_ALT_ON != 0 ||
            event.keyCode == KeyEvent.KEYCODE_ALT_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_ALT_RIGHT
        return "EXACT_PATH_ENTER " +
            "class=${method.declaringClass.name} " +
            "method=${method.name} " +
            "action=${event.action} " +
            "keyCode=${event.keyCode} " +
            "keyName=${KeyEvent.keyCodeToString(event.keyCode)} " +
            "metaState=${metaStateName(event.metaState)} " +
            "isMetaPressed=$isMetaPressed " +
            "isAltPressed=$isAltPressed " +
            "foregroundPackage=${context.foregroundPackage ?: "null"} " +
            "whitelisted=${context.whitelisted} " +
            "shortcutEnabled=${context.shortcutEnabled}"
    }

    private fun originalResult(
        method: Method,
        param: XC_MethodHook.MethodHookParam,
    ): String {
        if (method.returnType == Void.TYPE) return "void"
        if (param.hasThrowable()) return "<throws:${param.throwable.javaClass.name}>"
        return when (val result = param.result) {
            null -> "null"
            is Boolean, is Int, is Long -> result.toString()
            is KeyEvent -> "KeyEvent(action=${result.action},keyCode=${result.keyCode})"
            else -> "<${result.javaClass.name}>"
        }
    }

    private fun isRequestedDiagnosticEvent(event: KeyEvent): Boolean {
        val metaPressed = event.metaState and KeyEvent.META_META_ON != 0
        val altPressed = event.metaState and KeyEvent.META_ALT_ON != 0
        return when {
            event.keyCode == KeyEvent.KEYCODE_META_LEFT ||
                event.keyCode == KeyEvent.KEYCODE_META_RIGHT -> true
            event.keyCode == KeyEvent.KEYCODE_TAB && (metaPressed || altPressed) -> true
            event.keyCode == KeyEvent.KEYCODE_D && metaPressed -> true
            else -> false
        }
    }

    private fun isAltTab(event: KeyEvent): Boolean =
        event.keyCode == KeyEvent.KEYCODE_TAB &&
            event.metaState and KeyEvent.META_ALT_ON != 0

    private fun isMetaKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_META_LEFT ||
            keyCode == KeyEvent.KEYCODE_META_RIGHT

    private fun isAltKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_ALT_LEFT ||
            keyCode == KeyEvent.KEYCODE_ALT_RIGHT

    private fun isCtrlKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
            keyCode == KeyEvent.KEYCODE_CTRL_RIGHT

    private fun isShortcutCandidate(event: KeyEvent): Boolean =
        isMetaKey(event.keyCode) ||
            isAltKey(event.keyCode) ||
            isCtrlKey(event.keyCode) ||
            isModifiedShortcut(event) ||
            isFunctionKey(event.keyCode)

    private fun isModifiedShortcut(event: KeyEvent): Boolean =
        event.metaState and (
            KeyEvent.META_META_ON or
                KeyEvent.META_ALT_ON or
                KeyEvent.META_CTRL_ON or
                KeyEvent.META_FUNCTION_ON
            ) != 0

    private fun isFunctionKey(keyCode: Int): Boolean =
        keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12

    private fun isModuleInjectedEvent(event: KeyEvent): Boolean =
        MacroExecutor.consumeInjectedEvent(event)

    private fun isPhysicalKeyboardEvent(event: KeyEvent): Boolean =
        event.deviceId >= 0 &&
            event.source and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD

    private fun lookupForegroundPackage(): String? = try {
        val activityTaskManager = XposedHelpers.findClass(
            "android.app.ActivityTaskManager",
            null,
        )
        val service = XposedHelpers.callStaticMethod(
            activityTaskManager,
            "getService",
        ) ?: return null
        val taskInfo = XposedHelpers.callMethod(
            service,
            "getFocusedRootTaskInfo",
        ) ?: return null
        (
            XposedHelpers.getObjectField(taskInfo, "topActivity") as? ComponentName
            )?.packageName
    } catch (_: Throwable) {
        null
    }

    private fun metaStateName(metaState: Int): String {
        val names = buildList {
            if (metaState and KeyEvent.META_META_ON != 0) add("META_META_ON")
            if (metaState and KeyEvent.META_META_LEFT_ON != 0) add("META_META_LEFT_ON")
            if (metaState and KeyEvent.META_META_RIGHT_ON != 0) add("META_META_RIGHT_ON")
            if (metaState and KeyEvent.META_ALT_ON != 0) add("META_ALT_ON")
            if (metaState and KeyEvent.META_ALT_LEFT_ON != 0) add("META_ALT_LEFT_ON")
            if (metaState and KeyEvent.META_ALT_RIGHT_ON != 0) add("META_ALT_RIGHT_ON")
        }
        return if (names.isEmpty()) "0" else names.joinToString("|")
    }

    private fun signature(method: Method): String =
        "${method.returnType.name} ${method.name}(" +
            method.parameterTypes.joinToString { it.name } + ")"

    private fun logHookException(methodName: String, error: Throwable) {
        logHookException(TARGET_CLASS, methodName, error)
    }

    private fun logHookException(
        className: String,
        methodName: String,
        error: Throwable,
    ) {
        HookLog.i(
            "HOOK_EXCEPTION class=$className method=$methodName " +
                "exception=${error.javaClass.name}: ${error.message}",
        )
    }

    private data class ExactContext(
        val event: KeyEvent,
        val masterEnabled: Boolean,
        val foregroundPackage: String?,
        val whitelisted: Boolean,
        val shortcutEnabled: Boolean,
        val takeoverEnabled: Boolean,
        val metaModeEnabled: Boolean,
        val altTabModeEnabled: Boolean,
    )

    private val DISABLE_RESULT_KEYS = setOf(
        KeyEvent.KEYCODE_D,
        KeyEvent.KEYCODE_TAB,
    )

    private const val EXTRA_CONTEXT = "hyperos_keyboard_fix_exact_context"
    private const val EXTRA_LOG_EXACT_PATH = "hyperos_keyboard_fix_exact_path"
    private const val EXTRA_EVENT_CONSUMED = "hyperos_keyboard_fix_event_consumed"
}
