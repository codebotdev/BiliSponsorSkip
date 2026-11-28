package com.retrsoft.bilisponsorskip.adblock

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Space
import com.retrsoft.bilisponsorskip.DexKitNativeLoader
import com.retrsoft.bilisponsorskip.Log
import com.retrsoft.bilisponsorskip.SettingsRepository
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional app-ad blocking, kept separate from sponsor-segment/player hooks.
 * Stable entry points install before Application.onCreate; DexKit work runs on
 * the existing initialization worker. Every new interception observes both
 * switches. A missing/incompatible target always leaves the host method alone.
 */
internal class AppAdBlocker(
    private val application: Application,
    private val classLoader: ClassLoader,
    private val settings: SettingsRepository,
) {
    private val isHd = application.packageName == "tv.danmaku.bilibilihd"
    private val isDomesticMobile = !isHd && application.packageName != "com.bilibili.app.in"
    private val reported = ConcurrentHashMap.newKeySet<String>()
    private val placeholders = AdPlaceholderEntries()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hostUnit by lazy {
        // Resolve through Xposed so release shrinking cannot rewrite this host name.
        XposedHelpers.getStaticObjectField(XposedHelpers.findClass("kotlin.Unit", classLoader), "INSTANCE")
    }

    fun installFixedHooks() {
        installGroup("cached splash") { installSplashHooks() }
        if (isDomesticMobile) installGroup("play page") { installPlayPageHooks() }
        if (isHd) installGroup("HD free-data guide") { installHdFreeDataHooks() }
        Log.d("adblock fixed hooks ready; enabled=${enabled()}")
    }

    /** Call from the existing DexKit worker, never from the UI/hook callback. */
    fun installResolvedHooks() {
        // The supported HD targets are all stable names installed synchronously.
        if (isHd) return
        DexKitNativeLoader.ensureLoaded(application)
        val resolved = AdHookResolver.resolve(
            application.applicationInfo.sourceDir, classLoader, application.cacheDir,
        )
        if (isDomesticMobile) installGroup("home identifiers") {
            resolved.pegasusClass?.declaredMethods?.filter {
                it.returnType == String::class.java
            }?.forEach { method ->
                hook(method, "home identifier", after = true) { param ->
                    if (AdBlockRules.isAdIdentifier(param.result as? String)) {
                        param.result = "unknown"
                        hit("home identifier")
                    }
                }
            }
        }
        if (!isHd) {
            installGroup("video-mentioned promotion") { installMentionedHooks(resolved) }
            installGroup("activity material") {
                resolved.vipResponse.forEach { method ->
                    hook(method, "activity material") { param -> clearActivityMaterial(param) }
                }
            }
            installGroup("free-data guide") {
                resolved.freeDataToast.forEach { method -> installUnitHook(method, "free-data guide") }
            }
        }
        Log.d("adblock dynamic hooks ready; enabled=${enabled()}")
    }

    private fun enabled(): Boolean = settings.current.let { it.enabled && it.appAdBlockEnabled }

    private fun installSplashHooks() {
        findClass("tv.danmaku.bili.splash.ad.core.SplashManager")?.declaredMethods
            ?.filter { method ->
                Modifier.isStatic(method.modifiers) && method.parameterTypes.size == 1 &&
                    method.parameterTypes[0].name.endsWith("SplashOrder") &&
                    method.returnType.name.endsWith("BaseSplash")
            }?.forEach { method -> installNullHook(method, "cached splash") }

        findClass("tv.danmaku.bili.ui.splash.ad.page.x")?.declaredMethods
            ?.filter { method ->
                method.name == "a" && method.parameterTypes.map { it.name } ==
                    listOf("tv.danmaku.bili.ui.splash.ad.model.Splash") &&
                    !method.returnType.isPrimitive
            }?.forEach { method -> installNullHook(method, "HD cached splash") }

        if (isHd) {
            findClass("tv.danmaku.bili.ui.splash.MainSplashHelper")?.declaredMethods
                ?.filter { method ->
                    method.returnType.name == "androidx.fragment.app.Fragment" &&
                        method.parameterTypes.map { it.name } ==
                        listOf("tv.danmaku.bili.ui.splash.ad.model.Splash", "boolean")
                }?.forEach { method -> installNullHook(method, "HD splash decision") }
        }
    }

    private fun installPlayPageHooks() {
        installGroup("under-player container") {
            val viewBindings = findClass("androidx.viewbinding.ViewBindings") ?: return@installGroup
            val containerId = application.resources.getIdentifier(
                "underplayer_container", "id", application.packageName,
            ).takeIf { it != 0 } ?: application.resources.getIdentifier(
                "underplayer_container", "id", "tv.danmaku.bili",
            )
            if (containerId == 0) return@installGroup
            val method = viewBindings.getDeclaredMethod(
                "findChildViewById", View::class.java, Int::class.javaPrimitiveType,
            )
            hook(method, "under-player container", after = true) { param ->
                if (param.args[1] != containerId) return@hook
                val view = param.result as? View ?: return@hook
                view.layoutParams?.let { layout ->
                    layout.width = 0
                    layout.height = 0
                    view.layoutParams = layout
                }
                view.visibility = View.GONE
                hit("under-player container")
            }
        }
        installGroup("paused panel") {
            findClass("com.bilibili.ad.adview.videodetail.pausedpage.AdPausedPagePanel")
                ?.declaredMethods?.filter { method ->
                    method.name == "onCreateView" && method.returnType == View::class.java &&
                        method.parameterTypes.contentEquals(arrayOf(ViewGroup::class.java))
                }?.forEach { method ->
                    hook(method, "paused panel") { param ->
                        val parent = param.args.firstOrNull() as? ViewGroup ?: return@hook
                        param.result = View(parent.context)
                        val panel = param.thisObject
                        // Finish the panel we replaced even if the switch changes meanwhile.
                        mainHandler.post {
                            runCatching { XposedHelpers.callMethod(panel, "requestDismiss", true) }
                                .onFailure { failure("paused panel dismissal", it) }
                        }
                        hit("paused panel")
                    }
                }
        }
        installGroup("paused countdown") {
            findClass("com.bilibili.ad.adview.videodetail.pausedpage.VDPausedPage")
                ?.declaredMethods?.filter { method ->
                    method.name == "getCountDownView" && method.returnType == View::class.java
                }?.forEach { method ->
                    hook(method, "paused countdown") { param ->
                        val context = param.args.filterIsInstance<Context>().firstOrNull()
                            ?: return@hook
                        param.result = View(context)
                        hit("paused countdown")
                    }
                }
        }
        installGroup("detail panel") {
            findClass("com.bilibili.ship.theseus.ugc.ad.DetailAdService")
                ?.declaredMethods?.filter { method ->
                    method.name == "showPanel" &&
                        (method.returnType == Void.TYPE || !method.returnType.isPrimitive)
                }?.forEach { method ->
                    if (method.returnType.name == "kotlin.Unit") {
                        installUnitHook(method, "detail panel")
                    } else {
                        installNullHook(method, "detail panel")
                    }
                }
        }
    }

    private fun installHdFreeDataHooks() {
        val continuation = findClass("kotlin.coroutines.Continuation") ?: return
        findClass("com.bilibili.ship.theseus.united.player.mediaplay.network.NetworkShowToastService")
            ?.declaredMethods?.filter { method ->
                method.parameterTypes.size == 3 && method.parameterTypes[0] == String::class.java &&
                    method.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                    continuation.isAssignableFrom(method.parameterTypes[2])
            }?.forEach { method -> installUnitHook(method, "HD free-data guide") }
    }

    private fun installMentionedHooks(resolved: ResolvedAdHooks) {
        val create = resolved.mentionedCreate ?: return
        val constructor = resolved.mentionedEntryConstructor ?: return
        if (resolved.mentionedBind.isEmpty()) return
        // Install bind safeguards first; never create placeholders without them.
        val bindsInstalled = resolved.mentionedBind.all { method ->
            val unit = if (method.returnType == Void.TYPE) null else hostUnit
            if (unit != null && !method.returnType.isInstance(unit)) return@all false
            hook(method, "mentioned binding", always = true) { param ->
                // Existing placeholders must remain safe after the switch is turned off.
                // Original entries always bind normally, including on creation failures.
                if (placeholders.containsAny(param.args)) param.result = unit
            }
        }
        if (!bindsInstalled) return
        constructor.isAccessible = true
        hook(create, "video-mentioned promotion") { param ->
            val context = param.args.firstOrNull() as? Context ?: return@hook
            val space = Space(context).apply {
                layoutParams = ViewGroup.LayoutParams(0, 0)
                visibility = View.GONE
            }
            val entry = constructor.newInstance(space)
            placeholders.add(entry)
            param.result = entry
            hit("video-mentioned promotion")
        }
    }

    private fun clearActivityMaterial(param: XC_MethodHook.MethodHookParam) {
        val call = param.args.getOrNull(0) ?: return
        val response = param.args.getOrNull(1) ?: return
        val request = XposedHelpers.callMethod(call, "request") ?: return
        val url = XposedHelpers.callMethod(request, "url")?.toString() ?: return
        if (!AdBlockRules.isActivityMaterialUrl(url)) return
        val body = XposedHelpers.callMethod(response, "body") ?: return
        if (!body.javaClass.name.endsWith("BiliApiResponse\$Success")) return
        val cleared = AdBlockRules.clearMaterialReferences(body) { failure("material payload", it) }
        if (cleared > 0) hit("activity material")
        // Do not set param.result: the original Retrofit callback must still complete.
    }

    private fun installUnitHook(method: Method, label: String) {
        val unit = hostUnit ?: return
        if (!method.returnType.isInstance(unit)) return
        hook(method, label) { param ->
            param.result = unit
            hit(label)
        }
    }

    private fun installNullHook(method: Method, label: String) {
        if (method.returnType.isPrimitive && method.returnType != Void.TYPE) return
        hook(method, label) { param ->
            param.result = null
            hit(label)
        }
    }

    private fun hook(
        method: Method,
        label: String,
        after: Boolean = false,
        always: Boolean = false,
        callback: (XC_MethodHook.MethodHookParam) -> Unit,
    ): Boolean = runCatching {
        if (Modifier.isAbstract(method.modifiers)) return false
        method.isAccessible = true
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            private fun dispatch(param: MethodHookParam) {
                if ((!always && !enabled()) || param.hasThrowable()) return
                runCatching { callback(param) }.onFailure { failure(label, it) }
            }

            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!after) dispatch(param)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                if (after) dispatch(param)
            }
        })
        Log.d("adblock installed: $label; ${method.declaringClass.name}.${method.name}")
        true
    }.onFailure { failure("install $label", it) }.getOrDefault(false)

    private fun findClass(name: String): Class<*>? =
        XposedHelpers.findClassIfExists(name, classLoader)

    private inline fun installGroup(label: String, action: () -> Unit) {
        runCatching(action).onFailure { failure("install $label", it) }
    }

    private fun hit(label: String) {
        if (reported.add("hit:$label")) Log.d("adblock first hit: $label")
    }

    private fun failure(label: String, throwable: Throwable) {
        if (reported.add("error:$label")) Log.e("adblock $label unavailable; original behavior retained", throwable)
    }
}
