package com.souleven.nothingos.hooks

import android.app.Activity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import android.os.SystemClock
import android.content.ContextWrapper
import android.content.Context
import android.app.AlertDialog
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import com.souleven.nothingos.R
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/** Scope editing on the system's own app list: switch rows, the module itself on top. */
class ModuleScopeList(cl: ClassLoader) {
    class Session(val module: String, val label: String, @Volatile var enabled: Boolean, val wanted: Set<String>,
                  val fixed: Boolean, val scope: MutableSet<String>) {
        /** Opens once Vector has answered; the list shows its loading state until then. */
        val ready = CountDownLatch(1)
    }

    /** Set while an app list opened for scope editing is in front. */
    @Volatile var session: Session? = null
    @Volatile private var pending: Session? = null
    private val sessions = HashMap<String, Session>()
    private val writer = Executors.newSingleThreadExecutor()

    private val app = "com.android.settingslib.spaprivileged."
    private val row: Method = cl.loadClass(app + "template.app.n0").declaredMethods.single {
        it.name == "b" && it.parameterTypes.size == 6
    }.apply { isAccessible = true }
    private val ui = "com.android.settingslib.spa.widget.ui.p"
    private val mainSwitch: Method = cl.loadClass("t3.g0").declaredMethods.single {
        it.name == "b" && it.parameterTypes.size == 3
    }.apply { isAccessible = true }
    private val categoryTitle: Method = cl.loadClass(ui).declaredMethods.single {
        it.name == "m" && it.parameterTypes.size == 3
    }.apply { isAccessible = true }
    private val systemCheck = cl.loadClass(app + "model.app.l")
        .getDeclaredMethod("u", ApplicationInfo::class.java, Set::class.java)

    // one Compose state read by every switch: writing it redraws them
    private val state = cl.loadClass("androidx.compose.runtime.T0").declaredConstructors.first { it.parameterTypes.size == 2 }
    private val version: Any = state.apply { isAccessible = true }.newInstance(0,
        Proxy.newProxyInstance(cl, arrayOf(state.parameterTypes[1])) { me, m, a ->
            when (m.name) {
                "equals" -> a?.get(0) === me
                "hashCode" -> System.identityHashCode(me)
                "toString" -> "NothingTweaksPolicy"
                else -> if (m.returnType == Boolean::class.javaPrimitiveType) a?.get(0) == a?.get(1) else null
            }
        })

    init {
        // the list hides system apps by default, but most scopes are made of them
        XposedBridge.hookMethod(systemCheck, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (session != null) param.result = false
            }
        })
    }

    fun key(info: ApplicationInfo) = if (info.packageName == "android") "system" else info.packageName

    fun track(activity: Activity) {
        pending?.let {
            activity.intent.putExtra("nt_scope", it.module)
            sessions[it.module] = it
            pending = null
        }
        session = activity.intent.getStringExtra("nt_scope")?.let { sessions[it] }
    }

    /**
     * The session of the page that owns [model]. Decided per page through the model's context, so the
     * list underneath a scope page stays what it was.
     */
    fun of(model: Any?): Session? {
        var type: Class<*>? = model?.javaClass
        while (type != null) {
            val field = type.declaredFields.firstOrNull { it.type == Context::class.java }
            if (field != null) {
                var context = field.apply { isAccessible = true }.get(model) as? Context
                while (context !is Activity && context is ContextWrapper) context = context.baseContext
                return (context as? Activity)?.intent?.getStringExtra("nt_scope")?.let { sessions[it] }
            }
            type = type.superclass
        }
        return null
    }

    private var openedAt = 0L
    private val cache = ConcurrentHashMap<String, Bundle>()
    @Volatile private var prefetching = false

    private fun fill(session: Session, state: Bundle) {
        session.enabled = state.getBoolean("enabled")
        session.scope.clear()
        session.scope.addAll(state.getStringArrayList("scope").orEmpty())
    }

    private fun fetch(activity: Activity, module: String): Bundle? = runCatching {
        activity.contentResolver.call(ModuleRoot.SCOPE_URI, "scope_get", module, null)
    }.getOrNull()?.takeIf { it.getBoolean("ok") }?.also { cache[module] = it }

    /** Asks Vector about every module while the Modules page is open. */
    fun prefetch(activity: Activity) {
        if (prefetching) return
        prefetching = true
        thread {
            runCatching { ModuleScan.scan(activity).forEach { fetch(activity, it.pkg) } }
                .onFailure { XposedBridge.log(it) }
            prefetching = false
        }
    }

    fun open(activity: Activity, module: String, launch: () -> Unit, unavailable: () -> Unit) {
        val now = SystemClock.uptimeMillis()
        if (now - openedAt < 1000) return // one press, one screen
        openedAt = now
        runCatching {
            val pm = activity.packageManager
            val (wanted, fixed) = requested(pm, module)
            val label = pm.getApplicationInfo(module, 0).loadLabel(pm).toString()
            val next = Session(module, label, false, wanted, fixed, mutableSetOf())
            pending = next
            launch() // open at once, fill in when Vector answers
            val known = cache[module]
            if (known != null) {
                fill(next, known)
                next.ready.countDown()
            }
            thread {
                val state = fetch(activity, module)
                activity.runOnUiThread {
                    if (state != null) {
                        fill(next, state)
                        redraw()
                    } else if (known == null) {
                        unavailable()
                    }
                    next.ready.countDown()
                }
            }
        }.onFailure {
            XposedBridge.log(it)
            unavailable()
        }
    }

    /** Filter chips of the list: id to string resource. A fixed scope offers only its own list. */
    fun filters(current: Session): List<Pair<Int, Int>> = listOfNotNull(
        (RECOMMENDED to R.string.module_scope_recommended).takeIf { current.wanted.isNotEmpty() },
        (IN_SCOPE to R.string.module_scope_in).takeIf { !current.fixed },
        (ALL to R.string.module_scope_all).takeIf { !current.fixed })

    fun keep(current: Session, filter: Int, info: ApplicationInfo): Boolean =
        when (filter) {
            RECOMMENDED -> key(info) in current.wanted
            IN_SCOPE -> key(info) in current.scope
            else -> true
        }

    private fun read(): Int = XposedHelpers.callMethod(version, "getValue") as Int

    private fun redraw() {
        XposedHelpers.callMethod(version, "setValue", read() + 1)
    }

    private fun function(type: Class<*>, body: (Array<out Any?>?) -> Any?): Any =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { me, m, a ->
            when (m.name) {
                "equals" -> a?.get(0) === me
                "hashCode" -> System.identityHashCode(me)
                "toString" -> "NothingTweaksScope"
                else -> runCatching { body(a) }.onFailure { XposedBridge.log(it) }.getOrNull()
            }
        }

    private fun send(activity: Activity, method: String, module: String, target: String, on: Boolean): Boolean {
        val extras = Bundle().apply {
            putBoolean("on", on)
            putString("target", target)
        }
        return runCatching {
            activity.contentResolver.call(ModuleRoot.SCOPE_URI, method, module, extras)?.getBoolean("ok")
        }.getOrNull() == true
    }

    private fun setEnabled(current: Session, activity: Activity, on: Boolean) {
        current.enabled = on
        // enabling a module that asks for itself puts it into its own scope too
        val addSelf = on && current.module in current.wanted && current.module !in current.scope
        if (addSelf) current.scope.add(current.module)
        cache.remove(current.module)
        redraw()
        writer.execute {
            val ok = send(activity, "scope_enable", current.module, current.module, on)
            if (ok && addSelf) send(activity, "scope_set", current.module, current.module, true)
            if (!ok) activity.runOnUiThread {
                current.enabled = !on
                redraw()
            }
        }
    }

    private fun setScope(current: Session, activity: Activity, target: String, on: Boolean) {
        if (on) current.scope.add(target) else current.scope.remove(target)
        cache.remove(current.module)
        redraw()
        writer.execute {
            if (!send(activity, "scope_set", current.module, target, on)) activity.runOnUiThread {
                if (on) current.scope.remove(target) else current.scope.add(target)
                redraw()
            }
        }
    }

    /** The system's main switch above the list, then the "Apps" title. */
    fun header(type: Class<*>, current: Session, activity: Activity, title: String, on: String, off: String,
               appsTitle: String): Any {
        val modelType = mainSwitch.parameterTypes[0]
        val loader = modelType.classLoader
        // SwitchPreferenceModel: a = onCheckedChange, b = summary, c = changeable, d = checked
        val model = Proxy.newProxyInstance(loader, arrayOf(modelType)) { me, m, a ->
            val returns = m.returnType
            when (m.name) {
                "equals" -> a?.get(0) === me
                "hashCode" -> System.identityHashCode(me)
                "toString" -> "NothingTweaksMainSwitch"
                "getTitle" -> title
                "a" -> function(returns) { args -> setEnabled(current, activity, args!![0] as Boolean); null }
                "b" -> function(returns) { read(); if (current.enabled) on else off }
                "c" -> function(returns) { true }
                "d" -> function(returns) { read(); current.enabled }
                else -> if (returns == Boolean::class.javaPrimitiveType) false
                else if (returns == String::class.java) "" else null
            }
        }
        return function(type) { a ->
            mainSwitch.invoke(null, model, a!![0], 0)
            categoryTitle.invoke(null, appsTitle, a[0], 0)
            null
        }
    }

    fun draw(current: Session, activity: Activity, item: Any, composer: Any?, confirm: String) {
        val info = XposedHelpers.callMethod(XposedHelpers.callMethod(item, "b"), "a") as ApplicationInfo
        val target = key(info)
        fun ask(on: Boolean) {
            if (target != "system") setScope(current, activity, target, on)
            else AlertDialog.Builder(activity).setMessage(confirm)
                .setPositiveButton(android.R.string.ok) { _, _ -> setScope(current, activity, target, on) }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
        // parameters are (checked, changeable, onCheckedChange). The first two run while the row is
        // being drawn, so only onCheckedChange may write anything.
        row.invoke(null, item,
            function(row.parameterTypes[1]) { read(); target in current.scope },
            function(row.parameterTypes[2]) { true },
            function(row.parameterTypes[3]) { a -> ask(a!![0] as Boolean); null },
            composer, 0)
    }

    /** The scope the module asks for, and whether it is fixed to exactly that list. */
    private fun requested(pm: PackageManager, pkg: String): Pair<Set<String>, Boolean> {
        val app = pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA)
        var list = emptyList<String>()
        var fixed = false
        ZipFile(app.sourceDir).use { zip ->
            fun read(name: String) = zip.getEntry(name)
                ?.let { zip.getInputStream(it).bufferedReader().readLines() }.orEmpty()
            list = read("META-INF/xposed/scope.list")
            fixed = read("META-INF/xposed/module.prop").any { it.replace(" ", "") == "staticScope=true" }
        }
        if (list.isEmpty()) runCatching {
            val res = app.metaData?.getInt("xposedscope") ?: 0
            list = if (res != 0) pm.getResourcesForApplication(app).getStringArray(res).toList()
            else app.metaData?.getString("xposedscope")?.split(';').orEmpty()
        }
        val names = list.map { it.trim() }.filter { it.isNotEmpty() }
            .map { if (it == "android") "system" else it }.toSet()
        return names to (fixed && names.isNotEmpty())
    }

    private companion object {
        const val RECOMMENDED = 1001
        const val IN_SCOPE = 1002
        const val ALL = 1003
    }
}
