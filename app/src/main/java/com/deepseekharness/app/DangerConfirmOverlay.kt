package com.deepseekharness.app

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.deepseekharness.app.core.ConfigStore
import com.deepseekharness.app.ui.MonetEngine
import com.deepseekharness.app.ui.MonetThemeHelper
import com.deepseekharness.app.ui.ThemeController
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 危险命令 4 项决断选项
 */
enum class ShellDecision {
    ALLOW_ONCE,
    ALLOW_CONVERSATION,
    ALLOW_CONVERSATION_FULL,
    ALLOW_10MIN,
    DENY
}

/**
 * 决策回调监听器（SAM 接口，方便 Java 与 Kotlin 互调）
 */
fun interface OnDecisionListener {
    fun onDecision(decision: ShellDecision, epoch: Long)
}

/**
 * 危险命令统一悬浮卡片：
 * - 样式与色彩 100% 对齐快捷对话（QuickChat 抽屉）调色板与审批横幅；
 * - 严格按照快捷对话的三大色彩模式：
 *   1. 深色模式（反色开启）：坚决不使用莫奈杂色，维持科技蓝灰黑高对比纯正深色底（#10141B）；
 *   2. 正常浅色模式（莫奈关闭）：经典冷瓷白（#F5F8FC）配深黑墨字与中性告警标题；
 *   3. 浅色莫奈模式（莫奈开启）：调用 MonetThemeHelper 提取壁纸主色与容器底色，主按钮与背景平滑动态演色；
 * - 优先使用无障碍顶层窗口（TYPE_ACCESSIBILITY_OVERLAY）；
 * - 若无障碍未开启，自动使用 Root 特权（TYPE_APPLICATION_OVERLAY）两段式兜底挂载；
 * - 挂载失败时返回 false，供调用方优雅降级到系统通知与灵动岛通道。
 */
object DangerConfirmOverlay {
    private const val TAG = "DangerConfirmOverlay"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    // Guarded by stateLock; identifies pending shows as well as the mounted card.
    private var activeRequest: Any? = null

    @Volatile
    private var activeRoot: View? = null
    @Volatile
    private var activeWindowManager: WindowManager? = null
    @Volatile
    private var countdownRunnable: Runnable? = null
    @Volatile
    private var protectionRunnable: Runnable? = null
    @Volatile
    private var currentEpoch: Long = -1L
    private val isDismissing = AtomicBoolean(false)

    fun isShowing(): Boolean = activeRoot != null

    /**
     * 弹出确认卡片
     * @return true 表示成功挂载到屏幕上；false 表示挂载失败，需退回通知形式
     */
    @JvmStatic
    fun show(
        context: Context,
        cmd: String,
        source: CommandApprovalSource,
        epoch: Long,
        timeoutSeconds: Long = 300L,
        onDecision: OnDecisionListener
    ): Boolean {
        return show(
            context,
            cmd,
            source,
            epoch,
            timeoutSeconds,
            CommandApprovalQueue.Category.DANGER_COMMAND,
            onDecision
        )
    }

    @JvmStatic
    fun show(
        context: Context,
        cmd: String,
        source: CommandApprovalSource,
        epoch: Long,
        timeoutSeconds: Long,
        category: CommandApprovalQueue.Category,
        onDecision: OnDecisionListener
    ): Boolean {
        return show(context, cmd, source, epoch, timeoutSeconds, category,
            ApprovalTouchGuard(SystemClock::uptimeMillis), onDecision)
    }

    @JvmStatic
    fun show(
        context: Context,
        cmd: String,
        source: CommandApprovalSource,
        epoch: Long,
        timeoutSeconds: Long,
        category: CommandApprovalQueue.Category,
        touchGuard: ApprovalTouchGuard,
        onDecision: OnDecisionListener
    ): Boolean {
        val request = Any()
        synchronized(stateLock) {
            dismissLocked()
            activeRequest = request
            currentEpoch = epoch
        }
        val appContext = context.applicationContext ?: context
        val latch = java.util.concurrent.CountDownLatch(1)
        val success = AtomicBoolean(false)

        val task = Runnable {
            try {
                if (isCurrentRequest(request)) {
                    success.set(showInternal(appContext, cmd, source, epoch, timeoutSeconds, category, request, touchGuard, onDecision))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "showInternal uncaught error", t)
                cancelRequest(request)
                success.set(false)
            } finally {
                latch.countDown()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
            try {
                if (!latch.await(600, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    cancelRequest(request)
                    mainHandler.removeCallbacks(task)
                    return false
                }
            } catch (_: InterruptedException) {
                cancelRequest(request)
                mainHandler.removeCallbacks(task)
                Thread.currentThread().interrupt()
                return false
            }
        }

        if (!success.get()) cancelRequest(request)
        return success.get()
    }

    private fun showInternal(
        context: Context,
        cmd: String,
        source: CommandApprovalSource,
        epoch: Long,
        timeoutSeconds: Long,
        category: CommandApprovalQueue.Category,
        request: Any,
        touchGuard: ApprovalTouchGuard,
        onDecision: OnDecisionListener
    ): Boolean {
        // 1. 获取 WindowManager 与 WindowType（优先无障碍，Root 形式兜底）
        var wm: WindowManager? = null
        var windowType: Int = 0

        val a11y = DshaAccessibilityService.getInstance()
        if (a11y != null && DshaAccessibilityService.isConnected()) {
            wm = a11y.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        }

        if (wm == null) {
            // Root 形式兜底：利用已有的 Root 权限静默确保 SYSTEM_ALERT_WINDOW 允许
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                ensureRootAlertWindow(context)
            }
            wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        }

        if (wm == null) {
            Log.w(TAG, "WindowManager unavailable")
            return false
        }

        // 2. 准备主题与调色板（严格跟随快捷对话 QuickChat 抽屉的配置与 MonetThemeHelper 引擎）
        val cfg = ConfigStore(context)
        val isDarkMode = cfg.isSheetInvertColor || ThemeController.isDark(context)
        val isMonet = cfg.isSheetMonetColor && !isDarkMode
        val opacity = if (isDarkMode) cfg.sheetOpacityNight else cfg.sheetOpacityDay
        val palette = MonetThemeHelper.resolve(context, isDarkMode, isMonet, opacity)

        val cardBgColor = palette.cardBgColor
        val borderColor = palette.borderColor
        val textColor = palette.textColor
        val textSecondaryColor = palette.textSecondaryColor
        val lineColor = palette.lineColor

        // 标题与防误触倒计时跟随主题中性色，不额外使用黄色告警色。
        val titleColor = textColor
        val cmdBoxBg = if (isDarkMode) Color.parseColor("#181D26") else Color.parseColor("#F0F4F9")

        // 统一全套半透明毛玻璃胶囊质感（绿、中性、红三色对齐）
        val allowBtnBg = if (isDarkMode) Color.parseColor("#2910B981") else Color.parseColor("#1410B981")
        val allowBtnStroke = Color.parseColor("#4D10B981")
        val allowBtnText = if (isDarkMode) Color.parseColor("#34D399") else Color.parseColor("#059669")

        val tonalBtnBg = if (isDarkMode) Color.parseColor("#1FFFFFFF") else Color.parseColor("#0F000000")
        val tonalBtnStroke = if (isDarkMode) Color.parseColor("#33FFFFFF") else Color.parseColor("#1F000000")
        val tonalBtnText = textColor

        val denyBtnBg = if (isDarkMode) Color.parseColor("#29EF4444") else Color.parseColor("#14EF4444")
        val denyBtnStroke = Color.parseColor("#4DEF4444")
        val denyBtnText = Color.parseColor("#EF4444")

        val rippleColor = if (isDarkMode) 0x22FFFFFF else 0x1F000000

        // 3. 构造窗口参数
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            title = "DSHA 安全审批"
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
            }
        }

        val dm = context.resources.displayMetrics
        val screenW = dm.widthPixels
        val fullWidth = minOf(screenW - dp(context, 16), dp(context, 480))
        val fullY = dp(context, 16)
        params.width = fullWidth
        params.y = fullY

        // 4. 构造 UI 层级（与快捷对话抽屉卡片 1:1 质感）
        val root = FrameLayout(context).apply {
            setPadding(dp(context, 6), dp(context, 6), dp(context, 6), dp(context, 6))
            clipToPadding = false
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardBgColor)
                cornerRadius = dp(context, 20).toFloat()
                setStroke(dp(context, 1), borderColor)
            }
            elevation = dp(context, 8).toFloat()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                outlineAmbientShadowColor = if (isDarkMode) Color.parseColor("#4D000000") else Color.parseColor("#203B6590")
                outlineSpotShadowColor = if (isDarkMode) Color.parseColor("#80000000") else Color.parseColor("#383B6590")
            }
            setPadding(dp(context, 18), dp(context, 16), dp(context, 18), dp(context, 16))
            filterTouchesWhenObscured = true
        }

        // --- 标题栏（中性色、防误触圆环与确认超时倒计时） ---
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleText = when (category) {
            CommandApprovalQueue.Category.HOST_EXEC -> "宿主操作确认"
            CommandApprovalQueue.Category.STORAGE_MOUNT -> "共享存储挂载确认"
            CommandApprovalQueue.Category.DANGER_COMMAND -> "危险命令确认"
        }
        val titleView = TextView(context).apply {
            text = titleText
            textSize = 15f
            setTextColor(titleColor)
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // 固定占位；解锁后 INVISIBLE，收起按钮与标题不会跳动。
        val protectionView = AuthorizationCountdownView(context, textColor)
        header.addView(protectionView, LinearLayout.LayoutParams(dp(context, 28), dp(context, 28)).apply {
            marginStart = dp(context, 8)
            marginEnd = dp(context, 8)
        })

        val collapseBtn = TextView(context).apply {
            text = "收起"
            textSize = 12f
            setTextColor(textSecondaryColor)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
            val shape = GradientDrawable().apply {
                cornerRadius = dp(context, 10).toFloat()
                setColor(tonalBtnBg)
                setStroke(dp(context, 1), tonalBtnStroke)
            }
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), shape, null)
        }
        header.addView(collapseBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(context, 8)
        })

        val countdownView = TextView(context).apply {
            text = "${timeoutSeconds}s"
            textSize = 12.5f
            setTextColor(textSecondaryColor)
            typeface = Typeface.MONOSPACE
        }
        header.addView(countdownView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        card.addView(header)

        // --- 副提示文案 ---
        val hintText = when (category) {
            CommandApprovalQueue.Category.HOST_EXEC -> "Agent操作手机外部环境"
            CommandApprovalQueue.Category.STORAGE_MOUNT -> "智能体申请挂载完整手机共享存储（/mnt/手机存储），单次有效 10 分钟，到期自动解挂："
            CommandApprovalQueue.Category.DANGER_COMMAND -> "智能体请求执行破坏性命令，请选择授权粒度："
        }
        val hintView = TextView(context).apply {
            text = hintText
            textSize = 12f
            setTextColor(textSecondaryColor)
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(context, 6), 0, dp(context, 8))
        }
        card.addView(hintView)

        // 来源按请求传递，不读取当前页面；每个标题只占一行，ID 不进入显示文本。
        fun addSourceLine(label: String, value: String) {
            card.addView(TextView(context).apply {
                text = "$label$value"
                textSize = 12f
                setTextColor(textSecondaryColor)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, 0, 0, dp(context, 4))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        addSourceLine("来自对话：", source.conversationTitle)
        if (source.isChildAgent) addSourceLine("子代理：", source.agentTitle)
        card.addView(View(context), LinearLayout.LayoutParams(1, dp(context, 4)))

        // --- 命令展示框（深色玻璃槽内嵌、等宽字体） ---
        val cmdBox = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(cmdBoxBg)
                cornerRadius = dp(context, 12).toFloat()
                setStroke(dp(context, 1), lineColor)
            }
            setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
        }

        // 与插件导出弹窗一致：只限制内容区，操作按钮保留在滚动区外。
        val maxBoxHeight = minOf(
            dp(context, 110),
            (context.resources.displayMetrics.heightPixels * 0.42f).roundToInt()
        )
        val cmdScroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) {
                    maxBoxHeight
                } else {
                    minOf(maxBoxHeight, View.MeasureSpec.getSize(heightMeasureSpec))
                }
                super.onMeasure(
                    widthMeasureSpec,
                    View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST)
                )
            }
        }.apply {
            isVerticalScrollBarEnabled = true
        }

        val cmdText = TextView(context).apply {
            text = cmd
            textSize = 13.5f
            setTextColor(textColor)
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 1.25f)
        }
        cmdScroll.addView(cmdText)

        cmdBox.addView(cmdScroll, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        card.addView(cmdBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(context, 12)
        })

        // 统一决策收束
        fun decide(decision: ShellDecision) {
            synchronized(stateLock) {
                if (decision != ShellDecision.DENY && !touchGuard.canApprove()) return
                // A removed card may still have a queued click/ticker; it must not dismiss its successor.
                if (activeRequest !== request || activeRoot !== root || currentEpoch != epoch ||
                    isDismissing.getAndSet(true)) return
                dismissLocked()
            }
            onDecision.onDecision(decision, epoch)
        }

        // --- 按钮布局：垂直排列；来源不完整或不合规时不提供本对话放行 ---
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // 统一全套半透明毛玻璃胶囊质感（背景半透明 + 统一描边）
        val btnStroke = Color.parseColor("#33FFFFFF") // 统一半透明描边

        val allowOnceLabel = when (category) {
            CommandApprovalQueue.Category.HOST_EXEC -> "允许本次宿主操作"
            CommandApprovalQueue.Category.STORAGE_MOUNT -> "临时授权（本次10分钟）"
            CommandApprovalQueue.Category.DANGER_COMMAND -> "允许一次"
        }
        val conversationLabel = when (category) {
            CommandApprovalQueue.Category.HOST_EXEC -> "本对话放行宿主操作（含子代理）"
            CommandApprovalQueue.Category.STORAGE_MOUNT -> "对话授权（本对话可申请，每次10分钟）"
            CommandApprovalQueue.Category.DANGER_COMMAND -> "本对话放行（含子代理）"
        }
        val fullConversationLabel = when (category) {
            CommandApprovalQueue.Category.HOST_EXEC,
            CommandApprovalQueue.Category.STORAGE_MOUNT -> "完整授权（本对话放行宿主操作+挂载）"
            CommandApprovalQueue.Category.DANGER_COMMAND -> null
        }
        val globalLabel = when (category) {
            CommandApprovalQueue.Category.HOST_EXEC -> null
            CommandApprovalQueue.Category.STORAGE_MOUNT -> null
            CommandApprovalQueue.Category.DANGER_COMMAND -> "10 分钟临时授权（全局）"
        }
        val btnAllowOnce = createOptionButton(
            context = context,
            label = allowOnceLabel,
            bgColor = Color.parseColor("#1A10B981"), // 半透明绿
            textColor = if (isDarkMode) Color.parseColor("#34D399") else Color.parseColor("#059669"),
            rippleColor = Color.argb(0x30, 0xFF, 0xFF, 0xFF),
            strokeColor = btnStroke,
            onClick = { decide(ShellDecision.ALLOW_ONCE) }
        )
        val btnConversation = if (source.hasConversation()) createOptionButton(
            context = context,
            label = conversationLabel,
            bgColor = Color.parseColor("#1A000000"),
            textColor = textColor,
            rippleColor = rippleColor,
            strokeColor = btnStroke,
            onClick = { decide(ShellDecision.ALLOW_CONVERSATION) }
        ) else null
        val btnFullConversation = if (source.hasConversation() && fullConversationLabel != null) createOptionButton(
            context = context,
            label = fullConversationLabel,
            bgColor = Color.parseColor("#1A3B82F6"), // 半透明蓝
            textColor = if (isDarkMode) Color.parseColor("#93C5FD") else Color.parseColor("#1D4ED8"),
            rippleColor = rippleColor,
            strokeColor = btnStroke,
            onClick = { decide(ShellDecision.ALLOW_CONVERSATION_FULL) }
        ) else null
        val btn10Min = if (globalLabel != null) createOptionButton(
            context = context,
            label = globalLabel,
            bgColor = Color.parseColor("#1A000000"), // 半透明黑
            textColor = textColor,
            rippleColor = rippleColor,
            strokeColor = btnStroke,
            onClick = { decide(ShellDecision.ALLOW_10MIN) }
        ) else null
        val btnDeny = createOptionButton(
            context = context,
            label = "拒绝",
            bgColor = Color.parseColor("#1AEF4444"), // 半透明红
            textColor = Color.parseColor("#EF4444"),
            rippleColor = rippleColor,
            strokeColor = btnStroke,
            onClick = { decide(ShellDecision.DENY) }
        )

        val authorizationButtons = listOfNotNull(btnAllowOnce, btnConversation, btnFullConversation, btn10Min)
        val enabledStyles = authorizationButtons.map { it.background to it.currentTextColor }
        val disabledBackgrounds = authorizationButtons.map {
            GradientDrawable().apply {
                cornerRadius = dp(context, 14).toFloat()
                setColor(tonalBtnBg)
                setStroke(dp(context, 1), tonalBtnStroke)
            }
        }
        fun updateAuthorizationButtons(enabled: Boolean) {
            authorizationButtons.forEachIndexed { index, button ->
                button.isEnabled = enabled
                button.alpha = if (enabled) 1f else 0.5f
                button.background = if (enabled) enabledStyles[index].first else disabledBackgrounds[index]
                button.setTextColor(if (enabled) enabledStyles[index].second else textSecondaryColor)
            }
        }
        authorizationButtons.forEach { button ->
            var acceptedDown = false
            button.filterTouchesWhenObscured = true
            button.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        acceptedDown = touchGuard.canApproveTouch(event.downTime)
                        !acceptedDown
                    }
                    MotionEvent.ACTION_UP -> {
                        val accepted = acceptedDown && touchGuard.canApproveTouch(event.downTime)
                        acceptedDown = false
                        if (!accepted) button.isPressed = false
                        !accepted
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        val accepted = acceptedDown
                        acceptedDown = false
                        !accepted
                    }
                    else -> !acceptedDown
                }
            }
        }
        updateAuthorizationButtons(false)

        val paramsBtn = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 48)).apply {
            bottomMargin = dp(context, 8)
        }
        val paramsLastBtn = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, 48))

        container.addView(btnAllowOnce, paramsBtn)
        if (btnConversation != null) container.addView(btnConversation, paramsBtn)
        if (btnFullConversation != null) container.addView(btnFullConversation, paramsBtn)
        if (btn10Min != null) container.addView(btn10Min, paramsBtn)
        container.addView(btnDeny, paramsLastBtn)
        
        card.addView(container, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // --- 收起态小浮球（避免遮挡前景对话/视频，点击恢复展开，不触发批准或拒绝） ---
        val miniLabel = when (category) {
            CommandApprovalQueue.Category.HOST_EXEC -> "宿主审批"
            CommandApprovalQueue.Category.STORAGE_MOUNT -> "挂载审批"
            CommandApprovalQueue.Category.DANGER_COMMAND -> "危险审批"
        }
        val miniDot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(titleColor)
            }
        }
        val miniTitleView = TextView(context).apply {
            text = miniLabel
            textSize = 12.5f
            setTextColor(textColor)
            typeface = Typeface.DEFAULT_BOLD
        }
        val miniCountdownView = TextView(context).apply {
            text = "${timeoutSeconds}s"
            textSize = 12f
            setTextColor(textSecondaryColor)
            typeface = Typeface.MONOSPACE
        }
        val miniExpandView = TextView(context).apply {
            text = "展开"
            textSize = 12f
            setTextColor(titleColor)
            typeface = Typeface.DEFAULT_BOLD
        }
        val miniPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            filterTouchesWhenObscured = true
            val pillShape = GradientDrawable().apply {
                cornerRadius = dp(context, 20).toFloat()
                setColor(cardBgColor)
                setStroke(dp(context, 1), borderColor)
            }
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), pillShape, null)
            elevation = dp(context, 6).toFloat()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                outlineAmbientShadowColor = if (isDarkMode) Color.parseColor("#4D000000") else Color.parseColor("#203B6590")
                outlineSpotShadowColor = if (isDarkMode) Color.parseColor("#80000000") else Color.parseColor("#383B6590")
            }
            setPadding(dp(context, 12), dp(context, 8), dp(context, 14), dp(context, 8))
            addView(miniDot, LinearLayout.LayoutParams(dp(context, 8), dp(context, 8)).apply {
                marginEnd = dp(context, 7)
            })
            addView(miniTitleView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(context, 8)
            })
            addView(miniCountdownView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(context, 8)
            })
            addView(miniExpandView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        root.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        root.addView(miniPill, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))

        // 5. 挂载窗口（优先无障碍通道，若失败或不可用则自动使用 Root 兜底挂载）
        var attached = false
        var targetWm = wm
        var targetType = windowType

        if (!isCurrentRequest(request)) return false
        if (targetWm != null) {
            params.type = targetType
            try {
                targetWm.addView(root, params)
                attached = true
            } catch (e: Throwable) {
                Log.w(TAG, "首次挂载失败 (type=$targetType)，尝试 Root 兜底通道", e)
            }
        }

        // 若首次挂载未成功，立刻切换到 Root 通道兜底
        if (!attached) {
            if (!isCurrentRequest(request)) return false
            try {
                ensureRootAlertWindow(context)
                val rootWm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                if (rootWm != null) {
                    val rootType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    }
                    params.type = rootType
                    rootWm.addView(root, params)
                    targetWm = rootWm
                    targetType = rootType
                    attached = true
                }
            } catch (e2: Throwable) {
                Log.w(TAG, "Root 兜底挂载也失败", e2)
            }
        }

        if (!attached) return false
        val attachedWm = targetWm ?: return false

        return try {
            synchronized(stateLock) {
                // show() can time out while WindowManager/Root setup is still running.
                if (activeRequest !== request) {
                    removeWindow(root, attachedWm)
                    return false
                }
                activeRoot = root
                activeWindowManager = attachedWm
                currentEpoch = epoch
                isDismissing.set(false)

                var presentation = 0L
                fun resetProtection(expanded: Boolean) {
                    presentation++
                    val generation = presentation
                    touchGuard.hide()
                    protectionRunnable?.let { mainHandler.removeCallbacks(it) }
                    protectionRunnable = null
                    protectionView.onFirstDraw = null
                    protectionView.fraction = 1f
                    protectionView.visibility = View.VISIBLE
                    updateAuthorizationButtons(false)
                    if (!expanded) return
                    // Begin only after this card's first drawn frame, never while queued/mounting.
                    protectionView.onFirstDraw = start@{
                        synchronized(stateLock) {
                            if (activeRequest !== request || activeRoot !== root || currentEpoch != epoch ||
                                presentation != generation || !card.isShown || isDismissing.get()) return@start
                            touchGuard.presented()
                            val updater = object : Runnable {
                                override fun run() {
                                    synchronized(stateLock) {
                                        if (activeRequest !== request || activeRoot !== root || currentEpoch != epoch ||
                                            presentation != generation || isDismissing.get()) return
                                        val remaining = touchGuard.remainingMs()
                                        protectionView.fraction = remaining.toFloat() / ApprovalTouchGuard.DELAY_MS
                                        if (remaining == 0L) {
                                            protectionView.visibility = View.INVISIBLE
                                            updateAuthorizationButtons(true)
                                            protectionRunnable = null
                                        } else {
                                            mainHandler.postDelayed(this, minOf(16L, remaining))
                                        }
                                    }
                                }
                            }
                            protectionRunnable = updater
                            updater.run()
                        }
                    }
                    protectionView.invalidate()
                }

                fun setMinimized(minimized: Boolean) {
                    synchronized(stateLock) {
                        if (activeRequest !== request || activeRoot !== root || currentEpoch != epoch || isDismissing.get()) return
                    }
                    resetProtection(!minimized)
                    card.visibility = if (minimized) View.GONE else View.VISIBLE
                    miniPill.visibility = if (minimized) View.VISIBLE else View.GONE
                    if (minimized) {
                        params.width = WindowManager.LayoutParams.WRAP_CONTENT
                        params.height = WindowManager.LayoutParams.WRAP_CONTENT
                        params.gravity = Gravity.BOTTOM or Gravity.END
                        params.x = dp(context, 12)
                        params.y = dp(context, 84)
                    } else {
                        params.width = fullWidth
                        params.height = WindowManager.LayoutParams.WRAP_CONTENT
                        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                        params.x = 0
                        params.y = fullY
                    }
                    try {
                        if (root.isAttachedToWindow) {
                            attachedWm.updateViewLayout(root, params)
                        }
                    } catch (e: Throwable) {
                        Log.w(TAG, "切换悬浮审批展开/收起状态失败", e)
                    }
                }
                collapseBtn.setOnClickListener { setMinimized(true) }
                miniPill.setOnClickListener { setMinimized(false) }
                resetProtection(true)

                // 入场微动画
                root.alpha = 0f
                root.translationY = dp(context, 24).toFloat()
                root.animate().alpha(1f).translationY(0f).setDuration(220).start()

                // 倒计时任务
                val deadline = SystemClock.uptimeMillis() + (timeoutSeconds * 1000L)
                val ticker = object : Runnable {
                    override fun run() {
                        val remaining = ((deadline - SystemClock.uptimeMillis() + 999) / 1000).toInt()
                        if (remaining <= 0) {
                            decide(ShellDecision.DENY)
                        } else synchronized(stateLock) {
                            if (activeRequest !== request || activeRoot !== root || currentEpoch != epoch) return
                            val countdownText = "${remaining}s"
                            countdownView.text = countdownText
                            miniCountdownView.text = countdownText
                            mainHandler.postDelayed(this, 1000)
                        }
                    }
                }
                countdownRunnable = ticker
                mainHandler.postDelayed(ticker, 1000)
                true
            }
        } catch (e: Throwable) {
            Log.w(TAG, "初始化悬浮状态异常", e)
            cancelRequest(request)
            false
        }
    }

    /**
     * 关闭弹窗
     */
    @JvmStatic
    fun dismiss() {
        synchronized(stateLock) { dismissLocked() }
    }

    /** Expired service cleanup may only close its own pending or mounted card. */
    @JvmStatic
    fun dismiss(epoch: Long) {
        synchronized(stateLock) {
            if (activeRequest != null && currentEpoch == epoch) dismissLocked()
        }
    }

    private fun isCurrentRequest(request: Any): Boolean = synchronized(stateLock) {
        activeRequest === request
    }

    private fun cancelRequest(request: Any) {
        synchronized(stateLock) {
            if (activeRequest === request) dismissLocked()
        }
    }

    // Caller holds stateLock. Remove only the captured window, even when removal is queued.
    private fun dismissLocked() {
        val root = activeRoot
        val wm = activeWindowManager
        val ticker = countdownRunnable
        val protection = protectionRunnable

        activeRoot = null
        activeWindowManager = null
        countdownRunnable = null
        protectionRunnable = null
        currentEpoch = -1L
        activeRequest = null
        isDismissing.set(true)

        if (ticker != null) {
            mainHandler.removeCallbacks(ticker)
        }
        if (protection != null) {
            mainHandler.removeCallbacks(protection)
        }

        if (root != null && wm != null) {
            removeWindow(root, wm)
        }
    }

    private fun removeWindow(root: View, wm: WindowManager) {
        val task = Runnable {
            try {
                if (root.isAttachedToWindow) {
                    wm.removeViewImmediate(root)
                }
            } catch (_: Throwable) {}
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }

    private fun ensureRootAlertWindow(context: Context) {
        try {
            val pkg = context.packageName
            val cmd = "cmd appops set $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null; " +
                    "appops set $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null"
            Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor()
        } catch (_: Throwable) {}
    }

    /** Canvas uses Android's Skia renderer and the existing theme's neutral text color. */
    private class AuthorizationCountdownView(context: Context, color: Int) : View(context) {
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = dp(context, 2).toFloat()
            strokeCap = Paint.Cap.ROUND
        }
        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textAlign = Paint.Align.CENTER
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, resources.displayMetrics)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val arc = RectF()
        var onFirstDraw: (() -> Unit)? = null
        var fraction = 1f
            set(value) { field = value; invalidate() }

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            onFirstDraw?.let { start ->
                onFirstDraw = null
                post { start() }
            }
            val inset = ring.strokeWidth / 2f + dp(context, 1)
            arc.set(inset, inset, width - inset, height - inset)
            ring.alpha = 45
            canvas.drawOval(arc, ring)
            ring.alpha = 255
            canvas.drawArc(arc, -90f, 360f * fraction, false, ring)
            val baseline = height / 2f - (label.ascent() + label.descent()) / 2f
            canvas.drawText("1s", width / 2f, baseline, label)
        }
    }

    private fun createOptionButton(
        context: Context,
        label: String,
        bgColor: Int,
        textColor: Int,
        rippleColor: Int,
        strokeColor: Int? = null,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            textSize = 14f
            setTextColor(textColor)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(context, 12), 0, dp(context, 12), 0)

            val shape = GradientDrawable().apply {
                cornerRadius = dp(context, 14).toFloat()
                setColor(bgColor)
                if (strokeColor != null) {
                    setStroke(dp(context, 1), strokeColor)
                }
            }
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), shape, null)
            setOnClickListener { onClick() }
        }
    }

    private fun dp(context: Context, v: Int): Int {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).roundToInt()
    }
}
