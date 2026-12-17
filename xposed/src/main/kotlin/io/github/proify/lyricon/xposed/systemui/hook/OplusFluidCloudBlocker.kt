/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.xposed.systemui.hook

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.proify.lyricon.common.util.ScreenStateMonitor
import io.github.proify.lyricon.xposed.logger.YLog
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * 屏蔽普通状态栏的流体云胶囊，同时保存系统最新请求，用于关闭开关时恢复。
 */
@SuppressLint("DiscouragedApi", "PrivateApi")
object OplusFluidCloudBlocker {
    private const val TAG = "OplusFluidCloudBlocker"
    private const val SEEDING = "com.oplus.systemui.statusbar.seeding"
    private const val KEYGUARD_CONTAINER = "KeyguardStatusBarCapsuleContainer"
    private const val SEEDLING_CARD_WINDOW_TITLE = "SeedlingCard"
    private const val INSTANT_CONTAINER_CLASS =
        "com.oplus.systemui.plugins.seedling.card.ui.view.InstantContainer"

    @Volatile
    var isBlocking: Boolean = false
        private set

    private var mainContainerClass: Class<*>? = null
    private var keyguardManager: KeyguardManager? = null
    private var screenListenerRegistered = false
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val containers = WeakHashMap<View, ContainerState>()
    private val homeUpdates = mutableListOf<(Boolean) -> Unit>()

    private class ContainerState(
        var visibility: Int,
        var alpha: Float?,
        val overlay: Boolean = false
    ) {
        var applyingVisibility = false
        var hiddenByBlocker = false
    }

    private data class HomeCall(val location: Enum<*>, val value: Any?)

    private val screenStateListener = object : ScreenStateMonitor.ScreenStateListener {
        override fun onScreenOn() {
            refreshOverlayState()
        }

        override fun onScreenOff() {
            refreshOverlayState()
            mainHandler.postDelayed({ refreshOverlayState() }, 150L)
        }

        override fun onScreenUnlocked() {
            refreshOverlayState()
        }
    }

    fun initialize(
        module: XposedModule,
        classLoader: ClassLoader,
        context: Context,
        initialBlocked: Boolean
    ) {
        mainContainerClass = runCatching {
            classLoader.loadClass("$SEEDING.CapsulePluginContainer")
        }.getOrNull() ?: return

        keyguardManager = context.getSystemService(KeyguardManager::class.java)
        if (!screenListenerRegistered) {
            ScreenStateMonitor.addListener(screenStateListener)
            screenListenerRegistered = true
        }

        installHook("胶囊容器控制器") { hookContainerController(module, classLoader) }
        installHook("状态栏图标占位") { hookHiddenIconDispatcher(module, classLoader) }
        installHook("状态栏协同动画") { hookCoordAnimation(module, classLoader) }
        installHook("瞬时胶囊悬浮窗") { hookSeedlingCardWindow(module) }
        setBlocked(initialBlocked)
    }

    fun setBlocked(blocked: Boolean) = onMain {
        if (mainContainerClass == null || isBlocking == blocked) return@onMain
        isBlocking = blocked
        // 可见性回调可能发现新的容器，遍历快照以免修改正在遍历的集合。
        for ((view, state) in containers.toList()) {
            if (!state.overlay && isInKeyguard(view)) continue
            applyContainerState(view, state)
        }
        homeUpdates.forEach { it(blocked) }
        OplusCapsuleHooker.refreshState()
    }

    private fun refreshOverlayState() = onMain {
        if (mainContainerClass == null) return@onMain
        for ((view, state) in containers.toList()) {
            if (!state.overlay) continue
            applyContainerState(view, state)
        }
    }

    private fun shouldBlockOverlay(): Boolean =
        isBlocking && keyguardManager?.isKeyguardLocked != true

    private fun shouldHide(state: ContainerState): Boolean =
        if (state.overlay) shouldBlockOverlay() else isBlocking

    fun registerStatusBarRoot(statusBarView: ViewGroup) = onMain {
        if (mainContainerClass == null || isInKeyguard(statusBarView)) return@onMain
        val resources = statusBarView.resources
        val packageName = statusBarView.context.packageName
        val containerId = resources.getIdentifier("seeding_card_container", "id", packageName)
        val fakeId = resources.getIdentifier("capsule_fake_container", "id", packageName)

        fun visit(view: View) {
            if (view.javaClass.simpleName == KEYGUARD_CONTAINER) return
            when {
                isMainContainer(view) || (containerId != 0 && view.id == containerId) ->
                    registerContainer(view, fake = false)
                fakeId != 0 && view.id == fakeId -> registerContainer(view, fake = true)
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }

        visit(statusBarView)
    }

    fun discoverContainerFromChild(child: View) = onMain {
        if (mainContainerClass == null || isInKeyguard(child)) return@onMain
        var parent = child.parent as? View
        while (parent != null) {
            if (isMainContainer(parent)) {
                registerContainer(parent, fake = false)
                return@onMain
            }
            parent = parent.parent as? View
        }
    }

    fun interceptSetVisibility(view: View, visibility: Int): Int? {
        if (mainContainerClass == null || Looper.myLooper() != Looper.getMainLooper()) return null
        val state = containers[view] ?: when {
            isMainContainer(view) && !isInKeyguard(view) -> {
                ContainerState(view.visibility, null).also { containers[view] = it }
            }

            isInstantContainer(view) -> {
                val created = ContainerState(view.visibility, null, overlay = true)
                containers[view] = created
                registerSeedlingCardTree(view.rootView, skipApply = view)
                created
            }

            else -> return null
        }
        if (state.applyingVisibility || (!state.overlay && isInKeyguard(view))) return null
        state.visibility = visibility
        val hide = shouldHide(state)
        state.hiddenByBlocker = hide
        return if (hide) View.GONE else null
    }

    internal fun isMainContainer(view: View): Boolean =
        mainContainerClass?.isInstance(view) == true

    private fun isInstantContainer(view: View): Boolean =
        view.javaClass.name == INSTANT_CONTAINER_CLASS

    internal fun isInKeyguard(view: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node.javaClass.simpleName == KEYGUARD_CONTAINER) return true
            node = node.parent as? View
        }
        return false
    }

    private fun registerContainer(
        view: View,
        fake: Boolean,
        overlay: Boolean = false
    ): ContainerState {
        val state = containers.getOrPut(view) {
            ContainerState(view.visibility, if (fake) view.alpha else null, overlay = overlay)
        }
        if (shouldHide(state)) applyContainerState(view, state)
        return state
    }

    private fun registerSeedlingCardTree(root: View?, skipApply: View? = null) {
        if (root == null) return
        val isSeedlingWindow =
            (root.layoutParams as? WindowManager.LayoutParams)?.title?.toString() ==
                SEEDLING_CARD_WINDOW_TITLE
        if (isSeedlingWindow && root !== skipApply) {
            registerContainer(root, fake = false, overlay = true)
        }
        fun visit(view: View) {
            if (isInstantContainer(view)) {
                if (view !== skipApply) {
                    registerContainer(view, fake = false, overlay = true)
                }
                return
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
    }

    private fun applyContainerState(view: View, state: ContainerState) {
        val hide = shouldHide(state)
        if (hide && !state.hiddenByBlocker) {
            state.visibility = view.visibility
            if (state.alpha != null) state.alpha = view.alpha
        }
        state.alpha?.let { view.alpha = if (hide) 0f else it }
        val visibility = if (hide) View.GONE else state.visibility
        state.hiddenByBlocker = hide
        if (view.visibility == visibility) return

        // 模块自己的可见性写入不能覆盖系统最后一次请求。
        state.applyingVisibility = true
        try {
            view.visibility = visibility
        } finally {
            state.applyingVisibility = false
        }
    }

    private fun hookContainerController(module: XposedModule, classLoader: ClassLoader) {
        val controller = classLoader.loadClass("$SEEDING.CapsulePluginContainerController")
        val plugin = classLoader.loadClass("com.android.systemui.plugins.statusbar.SeedlingPlugin")
        val mainField = controller.getDeclaredField("capsulePluginContainer").apply {
            isAccessible = true
        }
        val fakeField = runCatching {
            controller.getDeclaredField("capsuleFakeContainer").apply { isAccessible = true }
        }.getOrNull()

        fun findContainer(instance: Any?, fake: Boolean): View? = runCatching {
            // 锁屏有独立控制器，连同锁屏容器的视图树一起排除。
            if (instance?.javaClass?.simpleName == "KeyguardCapsuleContainerController") {
                return@runCatching null
            }
            val main = mainField.get(instance) as? View ?: return@runCatching null
            if (isInKeyguard(main)) return@runCatching null
            val view = if (fake) fakeField?.get(instance) as? View else main
            view?.takeUnless(::isInKeyguard)
        }.getOrNull()

        fun capture(instance: Any?) = onMain {
            findContainer(instance, fake = false)?.let { registerContainer(it, fake = false) }
            findContainer(instance, fake = true)?.let { registerContainer(it, fake = true) }
        }

        val lifecycleMethods = listOf(
            "onViewAttached" to emptyArray(),
            "onPluginAdded" to arrayOf(plugin, Context::class.java),
            "createCapsuleFakeContainer" to arrayOf(plugin)
        )
        for ((name, parameterTypes) in lifecycleMethods) {
            installHook(name) {
                module.hook(controller.getDeclaredMethod(name, *parameterTypes)).intercept { chain ->
                    capture(chain.thisObject)
                    chain.proceed().also { capture(chain.thisObject) }
                }
            }
        }

        installHook("setCapsuleFakeContainerVisibility") {
            val method = controller.getDeclaredMethod(
                "setCapsuleFakeContainerVisibility", Boolean::class.javaPrimitiveType
            )
            module.hook(method).intercept { chain ->
                val fake = findContainer(chain.thisObject, fake = true)
                if (fake == null || Looper.myLooper() != Looper.getMainLooper()) {
                    return@intercept chain.proceed()
                }
                val state = registerContainer(fake, fake = true)
                if (!isBlocking) return@intercept chain.proceed()
                // 原厂将 false 映射为 INVISIBLE。保存该值，屏蔽期间实际使用 GONE。
                state.visibility = if (chain.args[0] == true) View.VISIBLE else View.INVISIBLE
                null
            }
        }
        installHook("setCapsuleFakeContainerAlpha") {
            val method = controller.getDeclaredMethod(
                "setCapsuleFakeContainerAlpha", Float::class.javaPrimitiveType
            )
            module.hook(method).intercept { chain ->
                val fake = findContainer(chain.thisObject, fake = true)
                if (fake == null || Looper.myLooper() != Looper.getMainLooper()) {
                    return@intercept chain.proceed()
                }
                val state = registerContainer(fake, fake = true)
                state.alpha = chain.args[0] as Float
                if (isBlocking) chain.proceed(arrayOf(0f)) else chain.proceed()
            }
        }
    }

    private fun hookHiddenIconDispatcher(module: XposedModule, classLoader: ClassLoader) {
        val dispatcher = classLoader.loadClass("$SEEDING.HiddenIconDispatcherImpl")
        val location = classLoader.loadClass("com.android.systemui.statusbar.phone.StatusBarLocation")
        val sharedIcons = runCatching {
            dispatcher.getDeclaredField("hiddenIcons").apply { isAccessible = true }
        }.getOrNull()

        installHook("setHiddenStatusBarIcon") {
            val method = dispatcher.getDeclaredMethod(
                "setHiddenStatusBarIcon", location, ArrayList::class.java
            )
            hookHomeCall(module, method, emptyValue = { null }, sharedIcons = sharedIcons) { value ->
                (value as? ArrayList<*>)?.let { ArrayList(it) }
            }
        }
        installHook("setHiddenIconAreas") {
            val method = dispatcher.getDeclaredMethod("setHiddenIconAreas", location, List::class.java)
            hookHomeCall(module, method, emptyValue = { listOf(Rect()) }) { value ->
                (value as? List<*>)?.map { if (it is Rect) Rect(it) else it }
            }
        }
        if (sharedIcons != null) installHook("addHiddenReceiver") {
            val receiver = classLoader.loadClass("$SEEDING.HiddenIconDispatcher\$HiddenReceiver")
            val method = dispatcher.getDeclaredMethod("addHiddenReceiver", location, receiver)
            module.hook(method).intercept { chain ->
                val instance = chain.thisObject ?: return@intercept chain.proceed()
                if (isBlocking && (chain.args[0] as? Enum<*>)?.name == "HOME") {
                    // 新的普通状态栏接收器也应从空的隐藏图标列表开始。
                    withHomeIconList(sharedIcons, instance, null, chain::proceed)
                } else {
                    synchronized(instance) { chain.proceed() }
                }
            }
        }
    }

    private fun hookHomeCall(
        module: XposedModule,
        method: Method,
        emptyValue: () -> Any?,
        sharedIcons: Field? = null,
        copyValue: (Any?) -> Any?
    ) {
        val calls = WeakHashMap<Any, HomeCall>()
        // 热切换用原方法重放，绕开当前 Hook，避免把屏蔽值误存为系统请求。
        val original = module.getInvoker(method).setType(XposedInterface.Invoker.Type.ORIGIN)
        module.hook(method).intercept { chain ->
            val location = chain.args[0] as? Enum<*>
            val dispatcher = chain.thisObject
            if (dispatcher == null) return@intercept chain.proceed()
            if (location?.name != "HOME") {
                return@intercept if (sharedIcons == null) chain.proceed()
                else synchronized(dispatcher) { chain.proceed() }
            }

            val value = copyValue(chain.args[1])
            synchronized(calls) { calls[dispatcher] = HomeCall(location, value) }
            when {
                !isBlocking && sharedIcons == null -> chain.proceed()
                !isBlocking -> synchronized(dispatcher) { chain.proceed() }
                sharedIcons == null -> chain.proceed(arrayOf(location, emptyValue()))
                else -> withHomeIconList(sharedIcons, dispatcher, ArrayList<Any>()) {
                    chain.proceed(arrayOf(location, emptyValue()))
                }
            }
        }
        homeUpdates.add { blocked ->
            val snapshot = synchronized(calls) { calls.toList() }
            for ((dispatcher, call) in snapshot) {
                runCatching {
                    val value = if (blocked) emptyValue() else copyValue(call.value)
                    if (sharedIcons == null) {
                        original.invoke(dispatcher, call.location, value)
                    } else {
                        withHomeIconList(sharedIcons, dispatcher, ArrayList<Any>()) {
                            original.invoke(dispatcher, call.location, value)
                        }
                    }
                }.onFailure {
                    YLog.warning(TAG, "重放 HOME 状态失败：${method.name}，${it.javaClass.simpleName}")
                }
            }
        }
    }

    private fun withHomeIconList(
        field: Field,
        dispatcher: Any,
        icons: ArrayList<*>?,
        action: () -> Any?
    ): Any? = synchronized(dispatcher) {
        // ColorOS 17 的 HOME 和 KEYGUARD 共用可变列表。让 HOME 回调用独立列表，
        // 保留锁屏接收器可能仍在持有的原列表。
        val previous = field.get(dispatcher)
        field.set(dispatcher, icons)
        try {
            action()
        } finally {
            field.set(dispatcher, previous)
        }
    }

    private fun hookCoordAnimation(module: XposedModule, classLoader: ClassLoader) {
        val controller = classLoader.loadClass("$SEEDING.anim.StatusBarCoordAnimationController")
        for (name in listOf("onPreChange", "onChangeStart", "onChangeEnd", "onChangeCancel")) {
            installHook(name) {
                module.hook(controller.getDeclaredMethod(name, Bundle::class.java)).intercept { chain ->
                    val bundle = chain.args[0] as? Bundle
                    if (isBlocking && bundle != null && !bundle.getBoolean("isLockscreen", false)) {
                        null
                    } else {
                        chain.proceed()
                    }
                }
            }
        }
    }

    private fun hookSeedlingCardWindow(module: XposedModule) {
        val wmGlobal = Class.forName("android.view.WindowManagerGlobal")
        val targetMethods = wmGlobal.declaredMethods.filter { method ->
            (method.name == "addView" || method.name == "updateViewLayout") &&
                method.parameterTypes.size >= 2 &&
                View::class.java.isAssignableFrom(method.parameterTypes[0]) &&
                ViewGroup.LayoutParams::class.java.isAssignableFrom(method.parameterTypes[1])
        }
        for (method in targetMethods) {
            installHook("WindowManagerGlobal.${method.name}") {
                module.hook(method).intercept { chain ->
                    val view = chain.args[0] as? View
                    val params = chain.args[1] as? WindowManager.LayoutParams
                    val isSeedlingCard =
                        params?.title?.toString() == SEEDLING_CARD_WINDOW_TITLE
                    if (isSeedlingCard && view != null) {
                        onMain {
                            registerContainer(view, fake = false, overlay = true)
                            registerSeedlingCardTree(view)
                        }
                    }
                    chain.proceed().also {
                        if (isSeedlingCard && view != null) {
                            onMain {
                                registerContainer(view, fake = false, overlay = true)
                                registerSeedlingCardTree(view)
                            }
                        }
                    }
                }
            }
        }
    }

    private inline fun installHook(name: String, install: () -> Unit) {
        runCatching(install).onFailure { YLog.warning(TAG, "跳过 Hook：$name，${it.javaClass.simpleName}") }
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else mainHandler.post(action)
    }
}
