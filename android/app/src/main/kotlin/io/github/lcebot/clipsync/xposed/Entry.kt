package io.github.lcebot.clipsync.xposed

import android.util.Log
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * libxposed API 102 entry (META-INF/xposed/java_init.list; scope.list names system_server as
 * "system"). The only entry point this module declares. See [Common] for what the hooks do; that is
 * where the logic lives.
 *
 * Hooks are kept to the minimum: only the overloads whose signature is actually relied on are
 * intercepted (package name and uid at the expected argument indices), every interceptor is a
 * couple of comparisons, and nothing is deoptimized, since LSPosed's hooking already takes care of
 * inlined callees on the releases this targets.
 *
 * **Failure containment, because this runs in system_server.** Three layers, so no failure of this
 * module can take the system down with it:
 * 1. Every hook is installed in PROTECTIVE mode, so the framework itself contains an exception
 *    thrown from an interceptor.
 * 2. Every interceptor decides inside its own `try` and falls back to the original method when the
 *    decision fails. An exception thrown by the original method itself (`chain.proceed()`) is never
 *    caught here: it belongs to the system's caller, exactly as without this module.
 * 3. Work done after `proceed()` is wrapped separately, so it can never replace the original's
 *    result with an exception.
 * Installation is wrapped per hook group, so one group failing to install leaves the others and the
 * system untouched.
 *
 * **Updates take effect without a restart.** With `autoHotReload` in module.prop the framework loads
 * the updated module beside the running one: [onHotReloading] runs in the old code, [onHotReloaded] in
 * the new. Every hook goes in through [place] with an id that is unique on its method, by which the new
 * code finds the old hook and replaces it atomically, so there is no moment without a hook.
 *
 * Public, with the implicit public no-argument constructor, because libxposed instantiates the class
 * named in java_init.list reflectively; R8 keeps it by name (proguard-rules.pro).
 */
class Entry : XposedModule() {

    private val installed = AtomicBoolean(false)

    /** The class loader of system_server, which the framework hands out only as the system starts. */
    @Volatile
    private var systemLoader: ClassLoader? = null

    /** During a hot reload, the previous generation's hooks that have not been replaced yet. */
    private val previous = ArrayList<HookHandle>()

    /** The framework's log() goes to LSPosed's module log; write logcat (tag ClipSync) as well. */
    private fun both(level: Int, msg: String, t: Throwable?) {
        try {
            if (t != null) {
                Log.println(level, Common.TAG, msg + "\n" + Log.getStackTraceString(t))
                log(level, Common.TAG, msg, t)
            } else {
                Log.println(level, Common.TAG, msg)
                log(level, Common.TAG, msg)
            }
        } catch (ignored: Throwable) {
        }
    }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        try {
            both(Log.INFO, "module loaded in " + param.processName + " (libxposed)", null)
        } catch (ignored: Throwable) {
        }
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        try {
            install(param.classLoader)
        } catch (t: Throwable) {
            both(Log.ERROR, "install failed", t)
        }
    }

    /**
     * Hands over the class loader and nothing of this module's own, as one of its objects would keep the
     * old code in memory. Retiring comes last, so a reload refused here leaves this generation working
     * as before.
     */
    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        return try {
            val cl = systemLoader ?: return false
            param.setSavedInstanceState(cl)
            Common.retire()
            true
        } catch (t: Throwable) {
            both(Log.ERROR, "hot reload refused", t)
            false
        }
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        try {
            both(Log.INFO, "module reloaded in " + param.processName + " (libxposed)", null)
            previous.addAll(param.oldHookHandles)
            install(param.savedInstanceState as? ClassLoader)
            // An update kills the app, and the check scheduled for that ended with the old generation.
            Common.scheduleCheck(Common.WATCHDOG_AFTER_DEATH_MS)
        } catch (t: Throwable) {
            both(Log.ERROR, "install after hot reload failed", t)
        }
        // Whatever was not replaced would go on running the old code.
        for (old in previous) {
            try {
                old.unhook()
            } catch (t: Throwable) {
                both(Log.WARN, "old hook not removed: $t", null)
            }
        }
        previous.clear()
    }

    /** Puts a hook on [m], in the place of the previous generation's hook with the same [id] if there is one. */
    private fun place(m: Method, id: String, hooker: Hooker) {
        val old = previous.find { it.executable == m && it.id == id }
        if (old == null) {
            hook(m).setId(id).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(hooker)
        } else {
            old.replaceHook(hooker)
            previous.remove(old)
        }
    }

    private fun install(cl: ClassLoader?) {
        if (cl == null) return
        if (!installed.compareAndSet(false, true)) return
        systemLoader = cl
        val hooked = ArrayList<String>()

        // ---- clipboard
        try {
            val svc = cl.loadClass(Common.CLIP_SVC)
            for (m in svc.declaredMethods) {
                when (m.name) {
                    "clipboardAccessAllowed" -> {
                        // (int op, String callingPackage, String attributionTag, int uid, ...). The
                        // original's first step verifies that callingPackage belongs to uid, so a
                        // short cut past it is only safe once the uid itself is known to be ours.
                        val uidAt = Common.uidArg(m, 2)
                        if (!stringAt(m, 1) || uidAt < 0) continue
                        place(m, "access") { chain ->
                            val ours = try {
                                Common.isOurCall(chain.getArg(1), chain.getArg(uidAt))
                            } catch (t: Throwable) {
                                false
                            }
                            if (ours) java.lang.Boolean.TRUE else chain.proceed()
                        }
                        hooked.add("clipboardAccessAllowed(uid $uidAt)")
                    }
                    "showAccessNotificationLocked" -> {
                        val uidAt = Common.uidArg(m, 1)        // (String callingPackage, int uid, ...)
                        if (!stringAt(m, 0) || uidAt < 0) continue
                        // Void on AOSP 14 (android-14.0.0_r18) and 15 (android-15.0.0_r1):
                        // showAccessNotificationLocked(String callingPackage, int uid, int userId,
                        // Clipboard clipboard). The return type is still checked: should a ROM or a
                        // future release make it boolean ("was a toast shown?"), returning null there
                        // would throw inside system_server and break every getPrimaryClip() of ours,
                        // so FALSE is handed back in that case and null (skip) otherwise.
                        val skip: Any? = if (m.returnType == java.lang.Boolean.TYPE) java.lang.Boolean.FALSE else null
                        place(m, "toast") { chain ->
                            val ours = try {
                                Common.isOurCall(chain.getArg(0), chain.getArg(uidAt))
                            } catch (t: Throwable) {
                                false
                            }
                            if (ours) skip else chain.proceed()
                        }
                        hooked.add("showAccessNotificationLocked(uid $uidAt)")
                    }
                    else -> {}
                }
            }
            val setter = Common.clipSetter(svc)
            if (setter != null) {
                val argc = setter.parameterCount
                // Resolved once, here, from the overload actually hooked, not re-derived per call and
                // never guessed from the argument VALUES. See Common.sourceArg.
                val clipAt = Common.clipArg(setter)
                val sourceAt = Common.sourceArg(setter)
                val uidAt = Common.uidArg(setter, 0)
                val granter = Common.uriGranter(svc)
                if (granter == null) {
                    both(Log.WARN, "no way to grant URI reads on this ROM; images and files copied in other apps will not sync", null)
                }
                place(setter, "push") { chain ->
                    val r = chain.proceed()
                    try {
                        val args = arrayOfNulls<Any>(argc)
                        for (k in 0 until argc) args[k] = chain.getArg(k)
                        Common.onClipSet(chain.getThisObject(), args, clipAt, sourceAt, uidAt, granter)
                    } catch (ignored: Throwable) {
                    }
                    r
                }
                // The indices and the grant path are in the log on purpose: a ROM with a reshaped setter
                // or without any grant helper shows up as "-1" or "grant none" in one line, rather than
                // as a clipboard that quietly echoes or images that quietly never arrive.
                hooked.add(
                    setter.name + " hooked to push (clip " + clipAt + ", src " + sourceAt + ", uid " + uidAt +
                        ", grant " + (granter?.path ?: "none") + ")",
                )
            }
        } catch (t: Throwable) {
            both(Log.ERROR, "clipboard hook failed", t)
        }

        // ---- keep-alive
        // Where a freeze is scheduled: every path to one goes through this method, with this signature,
        // from Android 15 (android15-release) to 17 (android17-release and android17-qpr2-release). A
        // process left out here is never pending, and its binder is never frozen either.
        var spared = false
        try {
            for (m in cl.loadClass("com.android.server.am.CachedAppOptimizer").declaredMethods) {
                if (m.name != "freezeAppAsyncInternalLSP" || m.returnType != Void.TYPE ||
                    m.parameterCount < 1 || m.parameterTypes[0].simpleName != "ProcessRecord"
                ) continue
                place(m, "freeze") { chain -> if (Common.isOurs(chain.getArg(0))) null else chain.proceed() }
                spared = true
            }
        } catch (t: Throwable) {
            both(Log.WARN, "freezer hook failed: $t", null)
        }
        if (spared) hooked.add("freezer (never scheduled for us)")
        // Only where that method is missing, because this is the last step of a freeze: by then the binder
        // of the process is frozen, and calls to it fail or wait although it goes on running.
        else try {
            for (m in android.os.Process::class.java.declaredMethods) {
                if (m.name != "setProcessFrozen" || !Modifier.isStatic(m.modifiers)) continue
                place(m, "freeze") { chain ->
                    val ours = try {
                        java.lang.Boolean.TRUE == chain.getArg(2) && Common.isOurUid(chain.getArg(1), chain.getArg(0))
                    } catch (t: Throwable) {
                        false
                    }
                    if (ours) null else chain.proceed()
                }
                hooked.add("freezer (last step only, Process.setProcessFrozen)")
            }
        } catch (t: Throwable) {
            both(Log.WARN, "Process.setProcessFrozen hook failed: $t", null)
        }

        // ---- watchdog
        var died = 0
        try {
            val ams = cl.loadClass("com.android.server.am.ActivityManagerService")
            for (m in ams.declaredMethods) {
                val n = m.name
                if (!(n == "handleAppDiedLocked" || n == "appDiedLocked") || m.parameterCount < 1 ||
                    m.parameterTypes[0].simpleName != "ProcessRecord"
                ) continue
                place(m, "died") { chain ->
                    val r = chain.proceed()
                    try {
                        if (Common.isOurs(chain.getArg(0))) Common.scheduleCheck(Common.WATCHDOG_AFTER_DEATH_MS)
                    } catch (ignored: Throwable) {
                    }
                    r
                }
                died++
            }
        } catch (t: Throwable) {
            both(Log.WARN, "watchdog: death hook failed: $t", null)
        }
        Common.pollMs = if (died > 0) Common.POLL_WITH_HOOK_MS else Common.POLL_WITHOUT_HOOK_MS
        Common.scheduleCheck(Common.pollMs)
        hooked.add("watchdog(death hooks " + died + ", poll " + Common.pollMs / 1000 + " s)")

        both(Log.INFO, "hooked (libxposed) $hooked", null)
    }

    private companion object {
        /** Parameter `i` of `m` is a String, which is the overload shape the interceptors assume. */
        fun stringAt(m: Method, i: Int): Boolean = m.parameterCount > i && m.parameterTypes[i] == String::class.java
    }
}
