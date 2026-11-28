package com.retrsoft.bilisponsorskip.adblock

import android.content.Context
import android.os.Process
import android.view.View
import android.view.ViewGroup
import android.widget.Space
import com.retrsoft.bilisponsorskip.Log
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Properties

internal data class ResolvedAdHooks(
    val pegasusClass: Class<*>? = null,
    val mentionedCreate: Method? = null,
    val mentionedBind: List<Method> = emptyList(),
    val mentionedEntryConstructor: Constructor<*>? = null,
    val vipResponse: List<Method> = emptyList(),
    val freeDataToast: List<Method> = emptyList(),
)

/** Resolves host members without relying on version-specific obfuscated names. */
internal object AdHookResolver {
    fun resolve(apkPath: String, classLoader: ClassLoader, cacheDir: File): ResolvedAdHooks {
        val apk = File(apkPath)
        val cacheKey = "$CACHE_SCHEMA|${apk.absolutePath}|${apk.lastModified()}|${apk.length()}"
        val cacheFile = File(cacheDir, "bili_sponsor_skip_ad_hooks.properties")
        val cached = readCache(cacheFile, cacheKey, classLoader)
        if (cached.isComplete()) return cached

        // The caller loads DexKit and runs this on its existing background dex thread.
        // Keep successful groups even if another group cannot be resolved on this host.
        val resolved = guarded("dex scan") {
            DexKitBridge.create(apkPath).use { bridge ->
                if (!Process.is64Bit()) {
                    bridge.setThreadNum(2)
                    bridge.setMaxConcurrentQueries(1)
                }
                val pegasus = cached.pegasusClass ?: guarded("Pegasus") {
                    resolvePegasus(bridge, classLoader)
                }
                val mentioned = cached.mentionedTarget() ?: guarded("video mentioned") {
                    resolveMentioned(bridge, classLoader)
                }
                val vip = cached.vipResponse.ifEmpty {
                    guarded("activity response") { resolveVip(bridge, classLoader) }.orEmpty()
                }
                val freeData = cached.freeDataToast.ifEmpty {
                    guarded("free data guide") { resolveFreeData(bridge, classLoader) }.orEmpty()
                }
                ResolvedAdHooks(
                    pegasusClass = pegasus,
                    mentionedCreate = mentioned?.create,
                    mentionedBind = mentioned?.bind.orEmpty(),
                    mentionedEntryConstructor = mentioned?.entryConstructor,
                    vipResponse = vip,
                    freeDataToast = freeData,
                )
            }
        } ?: cached
        writeCache(cacheFile, cacheKey, resolved)
        Log.d(
            "ad resolver: pegasus=${resolved.pegasusClass?.name ?: "unavailable"}; " +
                "mentioned=${resolved.mentionedCreate?.declaringClass?.name ?: "unavailable"}; " +
                "activity=${resolved.vipResponse.size}; freeData=${resolved.freeDataToast.size}",
        )
        return resolved
    }

    private fun resolvePegasus(bridge: DexKitBridge, loader: ClassLoader): Class<*>? {
        val candidates = bridge.findClass {
            matcher {
                addInterface(PEGASUS_INTERFACE)
                PEGASUS_FIELDS.forEach { fieldType -> addField { type = fieldType } }
            }
        }.mapNotNull { loadClass(it.name, loader) }.filter(::isPegasusModel).distinct()
        if (candidates.size > 1) Log.d("ad resolver: ambiguous Pegasus model; leaving host unchanged")
        return candidates.singleOrNull()
    }

    private fun isPegasusModel(type: Class<*>): Boolean {
        if (type.isInterface || Modifier.isAbstract(type.modifiers)) return false
        if (hierarchy(type).any { candidate ->
                candidate.name == "androidx.recyclerview.widget.RecyclerView\$Adapter" ||
                    candidate.name.startsWith("androidx.recyclerview.widget.Adapter") ||
                    candidate.name.contains("RecyclerView.Adapter")
            }
        ) return false
        if (!implementsNamed(type, PEGASUS_INTERFACE)) return false
        val fields = type.declaredFields.map { it.type.name }.toSet()
        return fields.containsAll(PEGASUS_FIELDS) && type.declaredMethods.any {
            isConcreteInstanceMethod(it) && it.returnType == String::class.java
        }
    }

    private fun resolveMentioned(bridge: DexKitBridge, loader: ClassLoader): MentionedTarget? {
        val components = bridge.findClass {
            matcher { usingStrings("VideoMentionedModuleComponent.TabContainer (VideoMentionedModuleComponent.kt") }
        }.mapNotNull { loadClass(it.name, loader) }
        val targets = components.flatMap { component ->
            component.declaredMethods.filter(::isMentionedCreate).mapNotNull { create ->
                val entryType = create.returnType
                // Restrict wrappers to the same UIComponent outer class, then check
                // the actual constructor type instead of assuming any one-arg ctor works.
                val outerName = entryType.name.substringBeforeLast('$', "")
                if (outerName.isEmpty()) return@mapNotNull null
                val constructors = bridge.findClass {
                    matcher { addInterface(entryType.name) }
                }.mapNotNull { loadClass(it.name, loader) }
                    .filter { it.name.startsWith("$outerName\$") }
                    .flatMap { it.declaredConstructors.toList() }
                    .filter { isEntryConstructor(it, entryType) }
                val constructor = constructors.singleOrNull() ?: return@mapNotNull null
                val bind = component.declaredMethods.filter { isMentionedBind(it, create, constructor) }
                if (bind.isEmpty()) return@mapNotNull null
                constructor.isAccessible = true
                MentionedTarget(create, bind, constructor)
            }
        }
        if (targets.size > 1) Log.d("ad resolver: ambiguous video mentioned component; leaving host unchanged")
        return targets.singleOrNull()
    }

    private fun isMentionedCreate(method: Method): Boolean =
        isConcreteInstanceMethod(method) && !method.isBridge &&
            method.name == "createViewEntry" &&
            method.parameterTypes.contentEquals(arrayOf(Context::class.java, ViewGroup::class.java)) &&
            method.returnType.isInterface && method.returnType.name.contains('$')

    private fun isEntryConstructor(constructor: Constructor<*>, entryType: Class<*>): Boolean {
        val wrapper = constructor.declaringClass
        val params = constructor.parameterTypes
        return !Modifier.isAbstract(wrapper.modifiers) && entryType.isAssignableFrom(wrapper) &&
            params.size == 1 && View::class.java.isAssignableFrom(params[0]) &&
            params[0].isAssignableFrom(Space::class.java)
    }

    private fun isMentionedBind(method: Method, create: Method, constructor: Constructor<*>): Boolean =
        isConcreteInstanceMethod(method) && method.name == "bindToView" &&
            method.declaringClass == create.declaringClass &&
            (method.returnType == Void.TYPE || method.returnType == Any::class.java ||
                method.returnType.name == "kotlin.Unit") &&
            method.parameterTypes.any { parameter ->
                parameter != Any::class.java && parameter.isAssignableFrom(constructor.declaringClass) &&
                    (parameter == create.returnType || create.returnType.isAssignableFrom(parameter))
            }

    private fun resolveVip(bridge: DexKitBridge, loader: ClassLoader): List<Method> =
        bridge.findClass {
            searchPackages("retrofit2")
            matcher {
                usingStrings("Response from ", " was null but response body type was declared as non-null")
            }
        }.mapNotNull { loadClass(it.name, loader) }
            .flatMap { it.declaredMethods.toList() }
            .filter(::isVipResponse)
            .distinct()

    private fun isVipResponse(method: Method): Boolean =
        isConcreteInstanceMethod(method) && method.declaringClass.name.startsWith("retrofit2.") &&
            method.name == "onResponse" && method.returnType == Void.TYPE &&
            method.parameterTypes.map { it.name } == listOf("retrofit2.Call", "retrofit2.Response")

    private fun resolveFreeData(bridge: DexKitBridge, loader: ClassLoader): List<Method> {
        val methods = linkedSetOf<Method>()
        val services = bridge.findClass {
            searchPackages(NETWORK_PACKAGE)
            matcher { usingStrings("show cellular toast, app once: ", ", already show: ") }
        }
        services.forEach { service ->
            bridge.findMethod {
                matcher {
                    declaredClass = service.name
                    usingStrings("NetworkShowToastService", "not china sim user, skip free data guide toast")
                }
            }.forEach { data ->
                val method = runCatching { data.getMethodInstance(loader) }.getOrNull()
                if (method != null && isMobileFreeDataMethod(method)) methods += method
            }
        }
        return methods.toList()
    }

    private fun isMobileFreeDataMethod(method: Method): Boolean =
        isConcreteInstanceMethod(method) && method.declaringClass.name.startsWith("$NETWORK_PACKAGE.") &&
            method.parameterTypes.map { it.name } == listOf("kotlin.coroutines.jvm.internal.ContinuationImpl") &&
            method.returnType == Any::class.java

    private fun isConcreteInstanceMethod(method: Method): Boolean =
        !Modifier.isStatic(method.modifiers) && !Modifier.isAbstract(method.modifiers) &&
            !Modifier.isNative(method.modifiers)

    private fun hierarchy(type: Class<*>): Sequence<Class<*>> = generateSequence(type) { it.superclass }

    private fun implementsNamed(type: Class<*>, name: String): Boolean =
        type.name == name || type.interfaces.any { implementsNamed(it, name) } ||
            (type.superclass?.let { implementsNamed(it, name) } ?: false)

    private fun loadClass(name: String, loader: ClassLoader): Class<*>? =
        runCatching { Class.forName(name, false, loader) }.getOrNull()

    private data class MentionedTarget(
        val create: Method,
        val bind: List<Method>,
        val entryConstructor: Constructor<*>,
    )

    private fun ResolvedAdHooks.mentionedTarget(): MentionedTarget? {
        val create = mentionedCreate ?: return null
        val constructor = mentionedEntryConstructor ?: return null
        return if (mentionedBind.isEmpty()) null else MentionedTarget(create, mentionedBind, constructor)
    }

    private fun ResolvedAdHooks.isComplete(): Boolean =
        pegasusClass != null && mentionedTarget() != null && vipResponse.isNotEmpty() && freeDataToast.isNotEmpty()

    private fun readCache(file: File, key: String, loader: ClassLoader): ResolvedAdHooks {
        if (!file.isFile) return ResolvedAdHooks()
        val values = guarded("cache read") {
            Properties().apply { file.inputStream().use { load(it) } }
        } ?: return ResolvedAdHooks()
        if (values.getProperty("key") != key) return ResolvedAdHooks()
        val pegasus = guarded("cached Pegasus") {
            values.getProperty("pegasus")?.let { loadClass(it, loader) }?.takeIf(::isPegasusModel)
        }
        val mentioned = guarded("cached video mentioned") {
            val create = values.getProperty("mentioned.create")?.let { decodeMethod(it, loader) }
                ?.takeIf(::isMentionedCreate) ?: return@guarded null
            val constructor = values.getProperty("mentioned.wrapper")?.let { loadClass(it, loader) }
                ?.declaredConstructors?.singleOrNull { isEntryConstructor(it, create.returnType) }
                ?: return@guarded null
            val bind = readMethods(values, "mentioned.bind", loader)
                .filter { isMentionedBind(it, create, constructor) }
            if (bind.isEmpty()) return@guarded null
            constructor.isAccessible = true
            MentionedTarget(create, bind, constructor)
        }
        return ResolvedAdHooks(
            pegasusClass = pegasus,
            mentionedCreate = mentioned?.create,
            mentionedBind = mentioned?.bind.orEmpty(),
            mentionedEntryConstructor = mentioned?.entryConstructor,
            vipResponse = guarded("cached activity response") {
                readMethods(values, "vip", loader).filter(::isVipResponse)
            }.orEmpty(),
            freeDataToast = guarded("cached free data guide") {
                readMethods(values, "freeData", loader).filter(::isMobileFreeDataMethod)
            }.orEmpty(),
        )
    }

    private fun writeCache(file: File, key: String, resolved: ResolvedAdHooks) {
        val values = Properties().apply {
            setProperty("key", key)
            resolved.pegasusClass?.let { setProperty("pegasus", it.name) }
            resolved.mentionedTarget()?.let {
                setProperty("mentioned.create", encodeMethod(it.create))
                setProperty("mentioned.bind", it.bind.joinToString("\n", transform = ::encodeMethod))
                setProperty("mentioned.wrapper", it.entryConstructor.declaringClass.name)
            }
            if (resolved.vipResponse.isNotEmpty()) {
                setProperty("vip", resolved.vipResponse.joinToString("\n", transform = ::encodeMethod))
            }
            if (resolved.freeDataToast.isNotEmpty()) {
                setProperty("freeData", resolved.freeDataToast.joinToString("\n", transform = ::encodeMethod))
            }
        }
        // An empty scan is not a cache hit: missing groups are retried next launch.
        if (values.size == 1) return
        guarded("cache write") {
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            try {
                temporary.outputStream().use { values.store(it, "BiliSponsorSkip ad member cache") }
                check(temporary.renameTo(file)) { "Cannot replace ad member cache" }
            } finally {
                temporary.delete()
            }
        }
    }

    private fun encodeMethod(method: Method): String = listOf(
        method.declaringClass.name, method.name,
        method.parameterTypes.joinToString(",") { it.name }, method.returnType.name,
    ).joinToString("|")

    private fun decodeMethod(value: String, loader: ClassLoader): Method? = runCatching {
        val parts = value.split('|')
        if (parts.size != 4) return@runCatching null
        val type = loadClass(parts[0], loader) ?: return@runCatching null
        type.declaredMethods.singleOrNull {
            it.name == parts[1] && it.parameterTypes.joinToString(",") { parameter -> parameter.name } == parts[2] &&
                it.returnType.name == parts[3]
        }
    }.getOrNull()

    private fun readMethods(values: Properties, key: String, loader: ClassLoader): List<Method> =
        values.getProperty(key).orEmpty().lineSequence().filter { it.isNotBlank() }
            .mapNotNull { decodeMethod(it, loader) }.distinct().toList()

    private inline fun <T> guarded(group: String, operation: () -> T): T? =
        runCatching(operation).onFailure { Log.e("ad resolver $group unavailable", it) }.getOrNull()

    private const val CACHE_SCHEMA = 1
    private const val NETWORK_PACKAGE = "com.bilibili.ship.theseus.united.player.mediaplay.network"
    private const val PEGASUS_INTERFACE = "com.bilibili.pegasus.data.base.BasePegasusPlayerData"
    private val PEGASUS_FIELDS = setOf(
        "com.bilibili.adcommon.data.AdInfo",
        "com.bilibili.pegasus.HolderExtra",
        "com.bilibili.ad.adview.pegasus.data.AdMode",
    )
}
