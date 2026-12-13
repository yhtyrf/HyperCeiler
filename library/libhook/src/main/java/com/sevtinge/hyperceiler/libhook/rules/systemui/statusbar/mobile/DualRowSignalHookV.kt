/*
 * This file is part of HyperCeiler.
 *
 * HyperCeiler is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (C) 2023-2026 HyperCeiler Contributions
 */
package com.sevtinge.hyperceiler.libhook.rules.systemui.statusbar.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PorterDuff
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.graphics.createBitmap
import androidx.core.util.size
import com.sevtinge.hyperceiler.common.log.XposedLog
import com.sevtinge.hyperceiler.common.utils.PrefsBridge
import com.sevtinge.hyperceiler.common.utils.api.ProjectApi
import com.sevtinge.hyperceiler.libhook.base.BaseHook
import com.sevtinge.hyperceiler.libhook.utils.api.DisplayUtils
import com.sevtinge.hyperceiler.libhook.utils.hookapi.systemui.MobileClass.mobileSignalController
import com.sevtinge.hyperceiler.libhook.utils.hookapi.systemui.MobileClass.networkController
import com.sevtinge.hyperceiler.libhook.utils.hookapi.tool.AppsTool.getModuleRes
import com.sevtinge.hyperceiler.libhook.utils.hookapi.tool.findViewByIdName
import com.sevtinge.hyperceiler.libhook.utils.hookapi.tool.getIdByName
import io.github.lingqiqi5211.ezhooktool.core.callMethodAs
import io.github.lingqiqi5211.ezhooktool.core.findAllMethods
import io.github.lingqiqi5211.ezhooktool.core.findMethod
import io.github.lingqiqi5211.ezhooktool.xposed.EzXposed
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.createInterceptHook
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getBooleanField
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getIntField
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getObjectField
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.getObjectFieldAs
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

class DualRowSignalHookV : MobileSignalHook() {
    private val ID_DUAL_CONTAINER by lazy { getOrCreateViewId("dual_signal_container") }
    private val ID_SIGNAL_SLOT1 by lazy { getOrCreateViewId("dual_signal_slot1") }
    private val ID_SIGNAL_SLOT2 by lazy { getOrCreateViewId("dual_signal_slot2") }

    private val rightMargin by lazy {
        PrefsBridge.getInt("system_ui_statusbar_mobile_network_icon_right_margin", 8) - 8
    }
    private val leftMargin by lazy {
        PrefsBridge.getInt("system_ui_statusbar_mobile_network_icon_left_margin", 8) - 8
    }
    private val iconScale by lazy {
        PrefsBridge.getInt("system_ui_statusbar_mobile_network_icon_size", 100)
    }
    private val verticalOffset by lazy {
        PrefsBridge.getInt("system_ui_statusbar_mobile_network_icon_vertical_offset", 40)
    }

    private val selectedIconStyle by lazy {
        when (PrefsBridge.getString("system_ui_status_mobile_network_icon_style", "").trim()) {
            "classic" -> "classic"
            "thick" -> "thick"
            "theme" -> "theme"
            else -> ""
        }
    }

    private val dualSignalResMap = ConcurrentHashMap<String, Bitmap>(16)
    private val simSignalLevels = ConcurrentHashMap<Int, Int>()
    private val simDataSimState = ConcurrentHashMap<Int, Boolean>()
    private val simSlotIndices = ConcurrentHashMap<Int, Int>()

    @Volatile
    private var networkControllerInstance: Any? = null

    @Volatile
    private var cachedModuleRes: Resources? = null

    @Volatile
    private var mobileTypeLayoutHooked = false

    @Volatile
    private var legacyDensityFallbackApplied = false

    private val fieldCache = ConcurrentHashMap<String, Field>()
    private val methodCache = ConcurrentHashMap<String, Method>()

    private val viewDarkState = ConcurrentHashMap<Int, DarkInfo>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun init() {
        BaseHook.registerHandlerHotReloadCleanup(mainHandler)
        mobileTypeLayoutHooked = hookMobileTypeLayoutParams()
        listenMobileSignal()

        hookConstructAndBind { rootView, subId ->
            onViewCreated(rootView, subId)
        }

        hookDarkMode { rootView, darkInfo ->
            onDarkModeChanged(rootView, darkInfo)
        }
    }

    private fun hookMobileTypeLayoutParams(): Boolean {
        val binderClass = findClassIfExists(
            "com.android.systemui.statusbar.pipeline.mobile.ui.binder.MiuiMobileIconBinder"
        ) ?: return false
        val method = binderClass.declaredMethods.firstOrNull {
            it.name == "updateMobileTypeLayoutParams" && it.parameterCount == 3
        } ?: return false
        return runCatching {
            findAndHookMethod(
                binderClass,
                "updateMobileTypeLayoutParams",
                method.parameterTypes[0],
                method.parameterTypes[1],
                method.parameterTypes[2],
                object : io.github.lingqiqi5211.ezhooktool.xposed.java.IMethodHook {
                    override fun after(param: io.github.lingqiqi5211.ezhooktool.xposed.common.HookParam) {
                        if (getActiveMobileControllerCount() <= 1) return
                        val drawable = param.args[0] ?: return
                        val imageView = param.args[2] as? ImageView ?: return
                        val lp = imageView.layoutParams as? ViewGroup.MarginLayoutParams ?: return
                        val mHeight = getCachedIntField(drawable, "mHeight", -1)
                        if (mHeight < 0) return
                        val targetTopMargin = DisplayUtils.dp2px(3f) - (mHeight / 2)
                        if (lp.topMargin != targetTopMargin) {
                            lp.topMargin = targetTopMargin
                            imageView.layoutParams = lp
                        }
                    }
                }
            ) != null
        }.getOrDefault(false)
    }

    // ==================== 视图创建 ====================

    private fun onViewCreated(rootView: ViewGroup, subId: Int) {
        // 无论当前活跃 SIM 数是否已就绪，先缓存视图，待后续信号/订阅更新时按需切换为双排
        cacheView(subId, rootView)

        if (simSignalLevels.isEmpty()) {
            networkControllerInstance?.let(::seedSignalLevelsFromController)
        }

        val activeCount = getActiveMobileControllerCount()
        if (activeCount <= 1) {
            rootView.visibility = View.VISIBLE
            syncDualSignalVisibility(rootView, false)
            return
        }

        // 双排模式下只保留 slot0 的视图，slot1+ 整组隐藏，
        // 避免 MobilePublicHookV 的 isVisible 替换失效时出现两组双排图标
        val slotIndex = runCatching { SubscriptionManager.getSlotIndex(subId) }.getOrDefault(-1)
        if (slotIndex > 0) {
            rootView.visibility = View.GONE
            return
        }

        if (ensureDualContainer(rootView) == null) return

        val dark = viewDarkState[System.identityHashCode(rootView)]
        refreshDualIconsForView(rootView, dark?.isUseTint ?: false, dark?.isLight ?: true, dark?.color)
    }

    private fun ensureDualContainer(rootView: ViewGroup): FrameLayout? {
        val mobileGroup = rootView.findById<LinearLayout>("mobile_group") ?: return null
        val signalContainer: ViewGroup = rootView.findById("mobile_signal_container") ?: return null
        if (rootView.findById<ImageView>("mobile_signal") == null) return null

        if (cachedModuleRes == null) {
            cachedModuleRes = getModuleRes(rootView.context.applicationContext ?: rootView.context)
        }

        mobileGroup.setPadding(
            DisplayUtils.dp2px(leftMargin * 0.5f), 0,
            DisplayUtils.dp2px(rightMargin * 0.5f), 0
        )

        rootView.findByViewId<FrameLayout>(ID_DUAL_CONTAINER)?.let { return it }

        val context = rootView.context
        val isWrapHeight = signalContainer.layoutParams?.height == ViewGroup.LayoutParams.WRAP_CONTENT
        val targetHeight = when {
            iconScale != 100 -> DisplayUtils.dp2px(iconScale / 10 * 2.0f)
            isWrapHeight -> DisplayUtils.dp2px(18f)
            else -> ViewGroup.LayoutParams.MATCH_PARENT
        }

        val dualContainer = FrameLayout(context).apply {
            id = ID_DUAL_CONTAINER
            visibility = View.GONE
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                targetHeight
            )
        }

        val slot1 = ImageView(context).apply {
            id = ID_SIGNAL_SLOT1
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val slot2 = ImageView(context).apply {
            id = ID_SIGNAL_SLOT2
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        val signalLp = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            targetHeight
        )
        dualContainer.addView(slot1, ViewGroup.LayoutParams(signalLp))
        dualContainer.addView(slot2, ViewGroup.LayoutParams(signalLp))

        signalContainer.addView(dualContainer)

        val dualContainerId = ID_DUAL_CONTAINER
        try {
            val dlp = dualContainer.layoutParams
            dlp.javaClass.getField("endToEnd").setInt(dlp, 0)
            dlp.javaClass.getField("topToTop").setInt(dlp, 0)
            dlp.javaClass.getField("bottomToBottom").setInt(dlp, 0)
            dualContainer.layoutParams = dlp
        } catch (_: Throwable) {
        }

        // OS3/OS4: ConstraintLayout 约束修正
        (signalContainer.findViewByIdName("mobile_type") as? ImageView)?.let { mobileType ->
            runCatching {
                val lp = mobileType.layoutParams
                lp.javaClass.getField("endToStart").setInt(lp, dualContainerId)
                lp.javaClass.getField("topToTop").setInt(lp, dualContainerId)
                mobileType.layoutParams = lp
            }
        }

        (signalContainer.findViewByIdName("mobile_left_mobile_inout") as? ImageView)?.let { inout ->
            runCatching {
                val lp = inout.layoutParams
                lp.javaClass.getField("endToStart").setInt(lp, dualContainerId)
                lp.javaClass.getField("bottomToBottom").setInt(lp, dualContainerId)
                lp.javaClass.getField("topToTop").setInt(lp, -1)
                inout.layoutParams = lp
            }
        }

        if (verticalOffset != 40) {
            dualContainer.translationY = DisplayUtils.dp2px((verticalOffset - 40) * 0.1f).toFloat()
        }

        if (!mobileTypeLayoutHooked && !legacyDensityFallbackApplied) {
            legacyDensityFallbackApplied = true
            setDensityReplacement("com.android.systemui", "dimen", "status_bar_mobile_type_half_to_top_distance", 3f)
            setDensityReplacement("com.android.systemui", "dimen", "status_bar_mobile_left_inout_over_strength", 0f)
            setDensityReplacement("com.android.systemui", "dimen", "status_bar_mobile_type_middle_to_strength_start", -0.4f)
        }

        return dualContainer
    }

    // ==================== 反色处理 ====================

    private fun onDarkModeChanged(rootView: ViewGroup, darkInfo: DarkInfo) {
        viewDarkState[System.identityHashCode(rootView)] = darkInfo
        val subId = try {
            getIntField(rootView, "subId")
        } catch (_: Throwable) { -1 }
        if (subId == -1) return

        refreshDualIconsForView(rootView, darkInfo.isUseTint, darkInfo.isLight, darkInfo.color)
    }

    // ==================== 活跃 SIM 数量查询 ====================

    private fun findFieldCached(clazz: Class<*>, fieldName: String): Field? {
        val key = "${clazz.name}#$fieldName"
        fieldCache[key]?.let { return it }
        var cur: Class<*>? = clazz
        while (cur != null) {
            try {
                val f = cur.getDeclaredField(fieldName)
                f.isAccessible = true
                fieldCache[key] = f
                return f
            } catch (_: NoSuchFieldException) {
                cur = cur.superclass
            }
        }
        return null
    }

    private fun findNoArgMethodCached(clazz: Class<*>, methodName: String): Method? {
        val key = "${clazz.name}#$methodName"
        methodCache[key]?.let { return it }
        var cur: Class<*>? = clazz
        while (cur != null) {
            try {
                val m = cur.getDeclaredMethod(methodName)
                m.isAccessible = true
                methodCache[key] = m
                return m
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
        }
        return null
    }

    private fun getCachedObjectField(target: Any, fieldName: String): Any? {
        val f = findFieldCached(target.javaClass, fieldName) ?: return null
        return f.get(target)
    }

    private fun getCachedBooleanField(target: Any, fieldName: String, defaultValue: Boolean): Boolean {
        val f = findFieldCached(target.javaClass, fieldName) ?: return defaultValue
        return try { f.getBoolean(target) } catch (_: Throwable) { defaultValue }
    }

    private fun getCachedIntField(target: Any, fieldName: String, defaultValue: Int): Int {
        val f = findFieldCached(target.javaClass, fieldName) ?: return defaultValue
        return try { f.getInt(target) } catch (_: Throwable) { defaultValue }
    }

    private fun callCachedIntMethod(target: Any, methodName: String, defaultValue: Int): Int {
        val m = findNoArgMethodCached(target.javaClass, methodName) ?: return defaultValue
        return try { (m.invoke(target) as? Int) ?: defaultValue } catch (_: Throwable) { defaultValue }
    }

    @SuppressLint("MissingPermission")
    private fun getActiveMobileControllerCount(): Int {
        val controller = networkControllerInstance
        val controllerCount = if (controller != null) {
            try {
                (getCachedObjectField(controller, "mMobileSignalControllers") as? SparseArray<*>)?.size ?: 0
            } catch (e: Throwable) {
                XposedLog.w(TAG, lpparam.packageName, "getActiveMobileControllerCount error: ${e.message}")
                0
            }
        } else {
            0
        }
        if (controllerCount > 0) return controllerCount
        val smCount = runCatching {
            EzXposed.getAppContextOrNull()
                ?.getSystemService(SubscriptionManager::class.java)
                ?.activeSubscriptionInfoCount ?: 0
        }.getOrDefault(0)
        return maxOf(smCount, simSignalLevels.size)
    }

    // ==================== 资源加载 ====================

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: 1
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: 1
        val bitmap = createBitmap(width, height)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        return bitmap
    }

    private fun getOrLoadDualSignalBitmap(context: Context, resName: String): Bitmap? {
        dualSignalResMap[resName]?.let { return it }
        val modRes = cachedModuleRes ?: getModuleRes(context.applicationContext ?: context).also {
            cachedModuleRes = it
        }
        val resId = modRes.getIdByName(resName, "drawable", ProjectApi.mAppModulePkg)
        if (resId == 0) return null
        val drawable = modRes.getDrawable(resId, null) ?: return null
        val bmp = drawableToBitmap(drawable)
        dualSignalResMap.putIfAbsent(resName, bmp)
        return dualSignalResMap[resName] ?: bmp
    }

    private fun captureSignalControllerState(signalController: Any): Boolean {
        if (networkControllerInstance == null) {
            networkControllerInstance = getCachedObjectField(signalController, "mNetworkController")
        }

        val subscriptionInfo = getCachedObjectField(signalController, "mSubscriptionInfo")
            ?: return false
        val subscriptionId = callCachedIntMethod(subscriptionInfo, "getSubscriptionId", -1)
        if (subscriptionId == -1) return false
        val slotIndex = callCachedIntMethod(
            subscriptionInfo,
            "getSimSlotIndex",
            SubscriptionManager.getSlotIndex(subscriptionId)
        )
        val currentState = getCachedObjectField(signalController, "mCurrentState")
            ?: return false

        val dataSim = getCachedBooleanField(currentState, "dataSim", false)
        val connected = getCachedBooleanField(currentState, "connected", false)
        val enabled = getCachedBooleanField(currentState, "enabled", true)
        val signalStrength = getCachedObjectField(currentState, "signalStrength")
        val rawLevel = if (!connected) {
            0
        } else {
            val miuiLvl = if (signalStrength != null) {
                callCachedIntMethod(signalStrength, "getMiuiLevel", Int.MIN_VALUE)
            } else {
                Int.MIN_VALUE
            }
            if (miuiLvl != Int.MIN_VALUE) miuiLvl else getCachedIntField(currentState, "level", 0)
        }
        val mappedLevel = if (rawLevel >= 2) rawLevel + 1 else rawLevel
        val previousLevel = simSignalLevels[subscriptionId] ?: 0
        val level = if (!connected && enabled && mappedLevel == 0 && previousLevel > 0) {
            previousLevel
        } else {
            mappedLevel
        }
        val oldLevel = simSignalLevels.put(subscriptionId, level)
        val oldDataSim = simDataSimState.put(subscriptionId, dataSim)
        val oldSlotIndex = simSlotIndices.put(subscriptionId, slotIndex)
        return oldLevel != level || oldDataSim != dataSim || oldSlotIndex != slotIndex
    }

    private fun seedSignalLevelsFromController(networkCtrl: Any) {
        val controllers = runCatching {
            getCachedObjectField(networkCtrl, "mMobileSignalControllers") as? SparseArray<*>
        }.getOrNull() ?: return
        for (i in 0 until controllers.size) {
            val controller = controllers.valueAt(i) ?: continue
            runCatching { captureSignalControllerState(controller) }
        }
    }

    private fun listenMobileSignal() {
        mobileSignalController.findAllMethods { name("notifyListeners") }
            .forEach { method ->
                method.createInterceptHook { chain ->
                    val result = chain.proceed()
                    val signalController = chain.thisObject ?: return@createInterceptHook result
                    if (captureSignalControllerState(signalController)) {
                        refreshAllCachedViews()
                    }
                    result
                }
            }

        networkController.findMethod { name("setCurrentSubscriptionsLocked") }
            .createInterceptHook { chain ->
                val result = chain.proceed()
                val networkCtrl = chain.thisObject ?: return@createInterceptHook result
                networkControllerInstance = networkCtrl

                val subList = chain.args[0] as List<*>
                val currentSubscriptions = networkCtrl.getObjectFieldAs<List<*>>("mCurrentSubscriptions")
                val newSubIds = subList.filterNotNull().mapNotNull { subInfo ->
                    runCatching { subInfo.callMethodAs<Int>("getSubscriptionId") }.getOrNull()
                }.toSet()
                val newSlotIndices = subList.filterNotNull().associateNotNull { subInfo ->
                    val subId = runCatching { subInfo.callMethodAs<Int>("getSubscriptionId") }.getOrNull()
                    val slot = runCatching { subInfo.callMethodAs<Int>("getSimSlotIndex") }.getOrNull()
                        ?: subId?.let { SubscriptionManager.getSlotIndex(it) }
                    if (subId == null || slot == null || slot == SubscriptionManager.INVALID_SIM_SLOT_INDEX) {
                        null
                    } else {
                        subId to slot
                    }
                }
                if (currentSubscriptions.size != subList.size) {
                    simSignalLevels.clear()
                    simDataSimState.clear()
                    simSlotIndices.clear()
                } else if (newSubIds.isNotEmpty()) {
                    val staleKeys = simSignalLevels.keys.filter { it !in newSubIds }
                    staleKeys.forEach { key ->
                        val staleLevel = simSignalLevels[key]
                        val staleSlot = simSlotIndices[key]
                        val replacementSubId = staleSlot?.let { slot ->
                            newSlotIndices.entries.firstOrNull { (subId, newSlot) ->
                                newSlot == slot && subId != key
                            }?.key
                        }
                        if (replacementSubId != null && staleLevel != null && staleLevel > 0) {
                            val currentReplacementLevel = simSignalLevels[replacementSubId] ?: 0
                            if (currentReplacementLevel <= 0) {
                                simSignalLevels[replacementSubId] = staleLevel
                                simDataSimState[replacementSubId] = simDataSimState[key] == true
                                staleSlot.let { simSlotIndices[replacementSubId] = it }
                            }
                        }
                        simSignalLevels.remove(key)
                        simDataSimState.remove(key)
                        simSlotIndices.remove(key)
                    }
                }
                seedSignalLevelsFromController(networkCtrl)
                refreshAllCachedViews()
                result
            }
    }

    // ==================== 视图刷新 ====================

    private fun getSignalLevelsForRender(out: IntArray) {
        out[0] = 0
        out[1] = 0
        val orderedSubIds = simSignalLevels.keys.sortedWith(
            compareBy(
                {
                    when {
                        simDataSimState[it] == true -> 0
                        it == SubscriptionManager.getDefaultDataSubscriptionId() -> 1
                        else -> 2
                    }
                },
                { simSlotIndices[it] ?: Int.MAX_VALUE },
                { it }
            )
        )
        orderedSubIds.getOrNull(0)?.let { out[0] = simSignalLevels[it] ?: 0 }
        orderedSubIds.getOrNull(1)?.let { out[1] = simSignalLevels[it] ?: 0 }
    }

    private val renderLevels = IntArray(2)

    private fun refreshDualIconsForView(
        rootView: ViewGroup,
        isUseTint: Boolean,
        isLight: Boolean,
        color: Int? = null
    ) {
        val shouldUseDual = getActiveMobileControllerCount() > 1
        val subId = runCatching { getIntField(rootView, "subId") }.getOrDefault(-1)
        val slotIndex = if (subId != -1) {
            runCatching { SubscriptionManager.getSlotIndex(subId) }.getOrDefault(-1)
        } else {
            -1
        }
        if (!shouldUseDual) {
            rootView.visibility = View.VISIBLE
            syncDualSignalVisibility(rootView, false)
            return
        }
        if (slotIndex > 0) {
            rootView.visibility = View.GONE
            return
        }

        val dualContainer = ensureDualContainer(rootView) ?: return
        val slot1 = dualContainer.findByViewId<ImageView>(ID_SIGNAL_SLOT1) ?: return
        val slot2 = dualContainer.findByViewId<ImageView>(ID_SIGNAL_SLOT2) ?: return

        if (simSignalLevels.isEmpty()) {
            networkControllerInstance?.let(::seedSignalLevelsFromController)
        }

        getSignalLevelsForRender(renderLevels)
        val dataLevel = renderLevels[0]
        val noDataLevel = renderLevels[1]

        val slot1ResName = getSignalIconResName(1, dataLevel, isUseTint, isLight)
        val slot2ResName = getSignalIconResName(2, noDataLevel, isUseTint, isLight)
        val slot1Bitmap = getOrLoadDualSignalBitmap(rootView.context, slot1ResName)
            ?: getOrLoadDualSignalBitmap(rootView.context, getSignalIconResName(1, dataLevel, isUseTint, isLight, forceDefaultStyle = true))
        val slot2Bitmap = getOrLoadDualSignalBitmap(rootView.context, slot2ResName)
            ?: getOrLoadDualSignalBitmap(rootView.context, getSignalIconResName(2, noDataLevel, isUseTint, isLight, forceDefaultStyle = true))
        if (slot1Bitmap == null || slot2Bitmap == null) {
            XposedLog.e(
                TAG,
                lpparam.packageName,
                "refreshDualIcons: bitmap not found! slot1=$slot1ResName, slot2=$slot2ResName, style=$selectedIconStyle"
            )
            syncDualSignalVisibility(rootView, false)
            return
        }

        val needsTint = isUseTint && selectedIconStyle != "theme"
        slot1.setImageBitmap(slot1Bitmap)
        slot2.setImageBitmap(slot2Bitmap)

        if (needsTint && color != null) {
            slot1.setColorFilter(color, PorterDuff.Mode.SRC_IN)
            slot2.setColorFilter(color, PorterDuff.Mode.SRC_IN)
        } else {
            slot1.clearColorFilter()
            slot2.clearColorFilter()
        }

        syncDualSignalVisibility(rootView, true)

        // OS4 ConstraintLayout 兜底：若双排容器测量高度塌陷为 0，回退到显式高度防止图标不可见
        dualContainer.post {
            if (dualContainer.visibility == View.VISIBLE && dualContainer.height == 0) {
                val fallbackHeight = DisplayUtils.dp2px(iconScale * 0.18f)
                dualContainer.layoutParams?.let { lp ->
                    if (lp.height != fallbackHeight) {
                        lp.height = fallbackHeight
                        dualContainer.layoutParams = lp
                    }
                }
                for (child in arrayOf(slot1, slot2)) {
                    child.layoutParams?.let { lp ->
                        if (lp.height != fallbackHeight) {
                            lp.height = fallbackHeight
                            child.layoutParams = lp
                        }
                    }
                }
                dualContainer.requestLayout()
            }
        }
    }

    private val refreshRunnable = Runnable {
        viewCache.values.forEach { viewSet ->
            val iter = viewSet.iterator()
            while (iter.hasNext()) {
                val rootView = iter.next()
                if (!rootView.isAttachedToWindow) {
                    iter.remove()
                    continue
                }
                val dark = viewDarkState[System.identityHashCode(rootView)]
                refreshDualIconsForView(rootView, dark?.isUseTint ?: false, dark?.isLight ?: true, dark?.color)
            }
        }
    }

    private fun refreshAllCachedViews() {
        mainHandler.removeCallbacks(refreshRunnable)
        mainHandler.post(refreshRunnable)
    }

    private fun syncDualSignalVisibility(rootView: ViewGroup, useDualSignal: Boolean) {
        val dualContainer = rootView.findByViewId<FrameLayout>(ID_DUAL_CONTAINER)
        val mobileSignal = rootView.findById<ImageView>("mobile_signal")
        dualContainer?.visibility = if (useDualSignal) View.VISIBLE else View.GONE
        mobileSignal?.visibility = if (useDualSignal) View.GONE else View.VISIBLE
    }

    private inline fun <T, R> Iterable<T>.associateNotNull(transform: (T) -> Pair<R, Int>?): Map<R, Int> {
        val out = LinkedHashMap<R, Int>()
        for (item in this) {
            val pair = transform(item) ?: continue
            out[pair.first] = pair.second
        }
        return out
    }

    // ==================== 图标资源名称生成 ====================

    private fun getSignalIconResName(
        slot: Int,
        level: Int,
        isUseTint: Boolean,
        isLight: Boolean,
        forceDefaultStyle: Boolean = false
    ): String {
        val style = if (forceDefaultStyle) "" else selectedIconStyle
        val iconStyle = if (style.isNotEmpty()) "_$style" else ""
        val colorMode = if (!isUseTint || style == "theme") {
            if (!isLight) "_dark" else ""
        } else {
            "_tint"
        }
        return "statusbar_signal_${slot}_$level$colorMode$iconStyle"
    }
}
