package com.hexime.ime.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.SparseArray
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.hexime.ime.data.HeximeSettings
import com.hexime.ime.engine.InputEngine
import kotlin.math.abs

/** 按键动作。 */
sealed class KeyAction {
    /** 直接按键（X11 keysym + 修饰位）。 */
    data class Sym(val keySym: Int, val mask: Int = 0) : KeyAction()

    /** 具名功能键：BackSpace / space / Return / Up / Tab / copy ... */
    data class Named(val name: String) : KeyAction()

    /** Ctrl+字母。 */
    data class Ctrl(val ch: Char) : KeyAction()

    /** 按键序列宏，如 {End}{Shift+Home}{Control+c}。 */
    data class Text(val text: String) : KeyAction()

    /** 切键盘（对应键盘定义里的 select）。 */
    data class Kb(val id: String) : KeyAction()

    /** 开关：ascii_mode / simplification / ... */
    data class Toggle(val option: String) : KeyAction()

    /** 组合中选第 N 候选（次选/三选）。 */
    data class Cand(val index: Int) : KeyAction()

    /** 主题脚本类功能（settings / kbheight / date / run / web / addword / deploy）。 */
    data class Cmd(val name: String, val option: String) : KeyAction()

    object None : KeyAction()
}

/**
 * 数据驱动的键盘：布局来自 assets/keyboards/<id>.json（由键盘 lua 布局转换而来）。
 *
 * 沿用原有设计：**不使用子 View 的 OnClickListener**，在键盘（ViewGroup）层统一处理触摸，
 * 因此支持多点触控（多键齐按/手指重叠不丢键）。
 *
 * 触发时机（为了支持小鹤键盘自带的长按/滑动）：
 *   * 只绑了 click 的键 → 按下(DOWN)立即触发，保留原有的跟手性
 *   * 绑了 long_click / swipe_* 的键 → 松手(UP)时触发 click；长按或滑动会顶掉它
 */
class KeyboardView(context: Context) : LinearLayout(context) {

    var onKey: ((KeyAction) -> Unit)? = null

    /** 长按空格进入/退出「移动光标」模式（服务侧用来震一下/提示）。 */
    var onCursorMode: ((Boolean) -> Unit)? = null

    /** 引擎是否正在组合：小鹤的 `.` 键在组合中 = 选第 2 候选。 */
    var isComposing: (() -> Boolean)? = null

    private var shift = false
    private var asciiMode = false
    private var currentId = KeyboardRepo.DEFAULT_ID
    private var def: KeyboardDef? = null

    /** 配色（来自 HeximePalettes，可在设置页/选单里换）。 */
    private var palette: Palette = HeximePalettes.byId(HeximeSettings.paletteId(context))

    /** 键盘**总高度**（像素）：行高 = 总高 × 该行 h%（各页高度一致）。 */
    private var totalHeightPx: Int =
        (HeximeSettings.keyboardHeightDp(context) * resources.displayMetrics.density).toInt()

    /** 上次应用的高度（dp）：和配色分开判断，只换配色时不重建视图。 */
    private var appliedHeightDp: Int = HeximeSettings.keyboardHeightDp(context)

    /**
     * 键盘总高（dp）。服务侧横屏时会传封顶值（屏高 × 55%），避免 280dp 在横屏占掉大半屏。
     */
    var heightDp: Int = HeximeSettings.keyboardHeightDp(context)
        set(value) {
            if (field != value) {
                field = value
                totalHeightPx = (value * resources.displayMetrics.density).toInt()
                appliedHeightDp = value
                if (keys.isNotEmpty()) build()
            }
        }

    /**
     * 只出半块：-1 = 整块（停靠态，默认）；0 = 只出左半；1 = 只出右半。
     * 悬浮形态下左右两半是**两个独立的 overlay 窗口**（各自一份 KeyboardView），
     * 中间那块就没有窗口覆盖 → 触摸能穿透到下面的 app。
     */
    var half: Int = -1
        set(value) {
            if (field != value) {
                field = value
                if (keys.isNotEmpty()) build()
            }
        }

    /**
     * 悬浮时把键盘底色改成完全透明（真·没背景）。
     * 平时用 [backgroundAlphaPercent] 调半透明就够了 —— 这个开关只在需要"连底色都不要"时用。
     */
    var transparentBackground: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                setBackgroundColor(bgColor())
            }
        }

    /**
     * 键盘底色的透明度（百分比，100 = 不透明）。
     * 悬浮时按设置里的「悬浮键盘透明度」给底色上 alpha —— **保留配色本身的色值**，
     * 只是变半透明（用户要的是"背景还在、能透出后面的内容"，不是"把背景去掉"）。
     */
    var backgroundAlphaPercent: Int = 100
        set(value) {
            val v = value.coerceIn(0, 100)
            if (field != v) {
                field = v
                setBackgroundColor(bgColor())
            }
        }

    /** 键盘底色：完全透明 / 配色底色按 alpha 调 / 原样。 */
    private fun bgColor(): Int {
        if (transparentBackground) return android.graphics.Color.TRANSPARENT
        val pct = backgroundAlphaPercent
        if (pct >= 100) return palette.keyboardBg
        val a = pct * 255 / 100
        return (palette.keyboardBg and 0x00FFFFFF) or (a shl 24)
    }

    /** 探针用：把关键数值吐成一行字符串。 */
    fun debugSummary(): String {
        val rows = def?.rows ?: return "kv: def=null"
        return "kv: half=$half hDp=$heightDp totalPx=$totalHeightPx rows=${rows.size} " +
            "h%=${rows.map { it.heightPercent }} keysPerRow=${rows.map { it.keys.size }} " +
            "childCount=$childCount h=$height m=$measuredHeight"
    }

    private class KeyHolder(
        val view: View,
        /** 键面主字（容器里可能还有键角的长按字符）。 */
        val labelView: TextView,
        val k: KeyDef,
        val kind: KeyKind,
        /** 键角的长按字符视图（换配色时单独上色）。 */
        val cornerView: TextView? = null,
        var click: KeyAction,
        var long: KeyAction?,
        var composing: KeyAction?,
        var up: KeyAction?,
        var down: KeyAction?,
        var left: KeyAction?,
        var right: KeyAction?,
    ) {
        val rect = Rect()

        /** 按下就触发的键：松手不再补一次。 */
        var firedOnDown = false
        var longFired = false
        var consumed = false
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        /** 长按空格后进入的横向拖拽移动光标模式。 */
        var cursorDragging = false
        var cursorAnchorX = 0f

        val hasGesture: Boolean
            get() = long != null || up != null || down != null || left != null || right != null

        fun swipe(dir: Int): KeyAction? = when (dir) {
            DIR_UP -> up
            DIR_DOWN -> down
            DIR_LEFT -> left
            else -> right
        }
    }

    /** 一行按键的桶：命中测试先按 y 命中行，再只扫那一行（不是每次扫全部 34 个键）。 */
    private class RowBucket {
        var top = Int.MAX_VALUE
        var bottom = Int.MIN_VALUE
        val keys = ArrayList<KeyHolder>(10)
    }

    private val keys = ArrayList<KeyHolder>()
    private val buckets = ArrayList<RowBucket>(6)
    private var currentBucket: RowBucket? = null
    private val activePointers = SparseArray<KeyHolder>()
    private val longPressRunnables = SparseArray<Runnable>()

    private val handler = Handler(Looper.getMainLooper())
    private var repeatRunnable: Runnable? = null

    init {
        orientation = VERTICAL
        setBackgroundColor(palette.keyboardBg)
        setPadding(dp(4), dp(6), dp(4), dp(6))
        showKeyboard(KeyboardRepo.DEFAULT_ID)
    }

    // ---------------------------------------------------------------- 对外 API

    fun currentKeyboard(): String = currentId

    /** 当前键盘自带的 ascii_mode（小鹤键盘文件里的字段，切换键盘时同步给引擎）。 */
    fun asciiOn(): Boolean = asciiMode

    fun currentPalette(): Palette = palette

    /**
     * 换配色 / 改高度：就地重建，**保持当前键盘页和 ascii 状态**
     * （用 setInputView 重建整个输入视图会把键盘弹回默认页）。
     */
    /**
     * 换配色 / 改高度。
     * **只换配色时不再重建视图** —— 重建一次要 new ~100 个 View + drawable（几十 ms，
     * 换配色是高频操作，切一下卡一下很明显）。只改高度才重建。
     */
    fun applyTheme(palette: Palette, totalHeightDp: Int) {
        val heightChanged = totalHeightDp != appliedHeightDp
        this.palette = palette
        totalHeightPx = (totalHeightDp * resources.displayMetrics.density).toInt()
        setBackgroundColor(bgColor())
        if (heightChanged || keys.isEmpty()) {
            appliedHeightDp = totalHeightDp
            build()
        } else {
            repaint()
        }
    }

    /** 布局占位键（只有 width、没动作没键面）——不该画出键底。 */
    private fun isPlaceholder(k: KeyDef): Boolean =
        k.label.isEmpty() && k.hint.isEmpty() && k.click == null && k.icon.isEmpty()

    /** 只把新配色的颜色刷到已有视图上（背景 + 主字/小字色 + 键角字色）。 */
    private fun repaint() {
        keys.forEach { key ->
            val kind = key.kind
            key.view.background = if (isPlaceholder(key.k)) null else keyBackground(kind)
            key.labelView.setTextColor(keyTextColors(kind))
            // 小字/角标色是烤进 Spannable 的，所以要重新设一次文字
            key.labelView.text = face(faceLabel(key.k), key.k.hint, key.k.style, shift, faceSymbol(kind))
            key.cornerView?.setTextColor(faceSymbol(kind))
            // 图标是染色烘焙的（缓存按颜色分键），换配色要重新取
            if (key.k.icon.isNotEmpty()) {
                val size = (key.view.layoutParams.height * 0.46f).toInt().coerceAtMost(dp(28))
                key.labelView.setCompoundDrawables(
                    null,
                    iconDrawable(key.k.icon, keyTextColors(kind).defaultColor, size),
                    null,
                    null,
                )
            }
        }
    }

    /** 当前键盘 id（切方案时用来记住/还原用户原来用的键盘）。 */
    fun currentKeyboardId(): String = currentId

    /** 切键盘（小鹤的 select）。目标不存在时回退到默认键盘。 */
    fun showKeyboard(id: String) {
        val d = KeyboardRepo.load(context, id)
            ?: KeyboardRepo.load(context, KeyboardRepo.DEFAULT_ID)
            ?: return
        currentId = d.id
        def = d
        asciiMode = d.asciiDefault
        shift = false
        build()
    }

    fun setAscii(on: Boolean) {
        if (asciiMode == on) return
        asciiMode = on
        build()
    }

    /** shift 开/关。键面文字和大写要一起重算 —— 动作里的 SHIFT 掩码是 toAction() 在
     *  这里算进去的，只刷文字的话键面变大写了、发出去的按键却没带 shift（用户报「shift 不起作用」）。 */
    fun setShift(on: Boolean) {
        if (shift == on) return
        shift = on
        keys.forEach { key ->
            val k = key.k
            key.labelView.text = face(
                if (key.cursorDragging) "长按移动" else faceLabel(k),
                k.hint, k.style, shift, faceSymbol(key.kind),
            )
            key.click = toAction(k.click, shift)
            key.long = k.long?.let { toAction(it, shift) }
            key.composing = k.composing?.let { candToAction(it) }
            key.up = k.swipeUp?.let { toAction(it, shift) }
            key.down = k.swipeDown?.let { toAction(it, shift) }
            key.left = k.swipeLeft?.let { toAction(it, shift) }
            key.right = k.swipeRight?.let { toAction(it, shift) }
        }
    }

    /** 键盘高度设置变化后重建（键高是构建期算出来的）。 */
    fun rebuild() = build()

    // ---------------------------------------------------------------- 多点触控

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = ev.actionIndex
                handleDown(ev.getPointerId(i), ev.getX(i), ev.getY(i))
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until ev.pointerCount) {
                    handleMove(ev.getPointerId(i), ev.getX(i), ev.getY(i))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                handleUp(ev.getPointerId(ev.actionIndex))
            }
            MotionEvent.ACTION_CANCEL -> {
                val cursorKeys = ArrayList<KeyHolder>()
                for (i in 0 until activePointers.size()) {
                    val k = activePointers.valueAt(i)
                    if (k.cursorDragging) cursorKeys.add(k)
                }
                activePointers.clear()
                cancelAllLongPress()
                keys.forEach { it.view.isPressed = false; it.cursorDragging = false }
                stopRepeat()
                if (cursorKeys.isNotEmpty()) {
                    cursorKeys.forEach { restoreLabel(it) }
                    onCursorMode?.invoke(false)
                }
            }
        }
        return true
    }

    private fun handleDown(pointerId: Int, x: Float, y: Float) {
        val key = keyAt(x, y) ?: return
        key.firedOnDown = false
        key.longFired = false
        key.consumed = false
        key.downX = x
        key.downY = y
        key.lastX = x
        activePointers.put(pointerId, key)
        key.view.isPressed = true
        val action = resolveClick(key)
        if (action is KeyAction.Named && action.name == "BackSpace") {
            // 删除键：按下就删一次 + 长按连续删 —— 即使这个键还绑了滑动（小鹤的 ⌫ 绑了上滑），
            // 也要走这条，否则长按只会等松手，删不了。
            key.firedOnDown = true
            onKey?.invoke(action)
            startRepeat { resolveClick(key) }
            if (key.long != null || isSpaceKey(key)) scheduleLongPress(pointerId, key)
        } else if (key.hasGesture || isSpaceKey(key)) {
            // 有长按/滑动的键：等松手（或长按计时到）再定
            if (key.long != null || isSpaceKey(key)) scheduleLongPress(pointerId, key)
        } else {
            key.firedOnDown = true
            if (action !is KeyAction.None) onKey?.invoke(action)
        }
    }

    /** 真正要执行的动作：ascii 替身 > 组合中候选 > click。 */
    private fun resolveClick(key: KeyHolder): KeyAction {
        val k = key.k
        if (asciiMode && k.asciiAlt != null) return toAction(k.asciiAlt, shift)
        val composing = key.composing
        if (composing != null && isComposing?.invoke() == true) return composing
        return key.click
    }

    private fun handleMove(pointerId: Int, x: Float, y: Float) {
        val current = activePointers.get(pointerId) ?: return
        current.lastX = x
        if (current.cursorDragging) {
            // 长按空格后的横向拖动：每滑过一小段就发一次 Left/Right，连续移动光标。
            val step = CURSOR_STEP_DP * resources.displayMetrics.density
            var dx = x - current.cursorAnchorX
            while (abs(dx) >= step) {
                val dir = if (dx > 0) 1 else -1
                current.cursorAnchorX += dir * step
                onKey?.invoke(KeyAction.Named(if (dir > 0) "Right" else "Left"))
                dx = x - current.cursorAnchorX
            }
            return
        }
        if (current.consumed || current.longFired) return
        val dx = x - current.downX
        val dy = y - current.downY
        // 手指一动就先取消长按计时：否则慢一点的滑动会先被长按（400ms）吃掉，
        // 表现就是「a 键上滑全选没反应，反而蹦出长按的字符」。
        val moveSlop = 6f * resources.displayMetrics.density
        if (abs(dx) > moveSlop || abs(dy) > moveSlop) cancelLongPress(pointerId)
        val slop = SWIPE_SLOP_DP * resources.displayMetrics.density
        if (abs(dx) < slop && abs(dy) < slop) return
        val dir = if (abs(dx) > abs(dy)) {
            if (dx > 0) DIR_RIGHT else DIR_LEFT
        } else {
            if (dy > 0) DIR_DOWN else DIR_UP
        }
        // 1) 这个方向有滑动动作 → 触发（按下即触发的键也可能绑了滑动，比如小鹤的 ⌫ 上滑）
        val swipe = current.swipe(dir)
        if (swipe != null) {
            current.consumed = true
            cancelLongPress(pointerId)
            stopRepeat()
            current.view.isPressed = false
            onKey?.invoke(swipe)
            return
        }
        cancelLongPress(pointerId)
        // 2) 没有滑动动作：按下即触发的键沿用「手指滑到别的键就按那个键」
        if (!current.firedOnDown) return
        val target = keyAt(x, y)
        if (target == null || target === current) return
        current.view.isPressed = false
        stopRepeat()
        target.firedOnDown = true
        target.longFired = false
        target.consumed = false
        target.downX = x
        target.downY = y
        activePointers.put(pointerId, target)
        target.view.isPressed = true
        val action = resolveClick(target)
        if (action !is KeyAction.None) onKey?.invoke(action)
    }

    private fun handleUp(pointerId: Int) {
        val key = activePointers.get(pointerId)
        cancelLongPress(pointerId)
        if (key != null) {
            if (key.cursorDragging) {
                // 松手 = 光标移动结束；不能再补发空格。
                key.cursorDragging = false
                key.view.isPressed = false
                restoreLabel(key)
                onCursorMode?.invoke(false)
            } else {
                key.view.isPressed = false
                if (!key.firedOnDown && !key.consumed && !key.longFired) {
                    val action = resolveClick(key)
                    if (action !is KeyAction.None) onKey?.invoke(action)
                }
            }
        }
        activePointers.remove(pointerId)
        if (activePointers.size() == 0) stopRepeat()
    }

    private fun isSpaceKey(key: KeyHolder): Boolean {
        val c = key.k.click
        return c != null && c.kind == "key" && c.arg == "space"
    }

    private fun scheduleLongPress(pointerId: Int, key: KeyHolder) {
        val action = key.long
        val space = isSpaceKey(key)
        if (action == null && !space) return
        val runnable = Runnable {
            longPressRunnables.remove(pointerId)
            if (activePointers.get(pointerId) !== key) return@Runnable
            key.longFired = true
            if (space) {
                // 长按空格 = 进入移动光标模式：原地等手指左右滑，不触发原 long（切中英）。
                key.cursorDragging = true
                key.cursorAnchorX = key.lastX
                key.view.isPressed = false
                key.labelView.text = "长按移动"
                onCursorMode?.invoke(true)
            } else {
                key.view.isPressed = false
                onKey?.invoke(action!!)
            }
        }
        longPressRunnables.put(pointerId, runnable)
        handler.postDelayed(runnable, LONG_PRESS_MS)
    }

    /** 恢复空格键原本的键面字。 */
    private fun restoreLabel(key: KeyHolder) {
        key.labelView.text = face(faceLabel(key.k), key.k.hint, key.k.style, shift, faceSymbol(key.kind))
    }

    private fun cancelLongPress(pointerId: Int) {
        val runnable = longPressRunnables.get(pointerId) ?: return
        handler.removeCallbacks(runnable)
        longPressRunnables.remove(pointerId)
    }

    private fun cancelAllLongPress() {
        for (i in 0 until longPressRunnables.size()) {
            handler.removeCallbacks(longPressRunnables.valueAt(i))
        }
        longPressRunnables.clear()
    }

    private fun keyAt(x: Float, y: Float): KeyHolder? {
        val px = x.toInt()
        val py = y.toInt()
        for (bucket in buckets) {
            if (py < bucket.top || py > bucket.bottom) continue // 先按行过滤
            for (key in bucket.keys) {
                if (!key.rect.isEmpty && key.rect.contains(px, py)) return key
            }
        }
        // 兜底：点在键缝/行缝上时按最近的键算，别再出现「只有震动没有字」。
        // 只扫 y 距离最近的那一行（原来是扫全部键）。
        val tol = TOUCH_SLOP_DP * resources.displayMetrics.density
        var bestRow: RowBucket? = null
        var bestDy = Float.MAX_VALUE
        for (bucket in buckets) {
            if (bucket.keys.isEmpty() || bucket.bottom < bucket.top) continue
            val dy = when {
                py < bucket.top -> (bucket.top - py).toFloat()
                py > bucket.bottom -> (py - bucket.bottom).toFloat()
                else -> 0f
            }
            if (dy < bestDy) {
                bestDy = dy
                bestRow = bucket
            }
        }
        val row = bestRow ?: return null
        if (bestDy > tol) return null
        var best: KeyHolder? = null
        var bestScore = Float.MAX_VALUE
        for (key in row.keys) {
            if (key.rect.isEmpty) continue
            val dx = when {
                px < key.rect.left -> (key.rect.left - px).toFloat()
                px > key.rect.right -> (px - key.rect.right).toFloat()
                else -> 0f
            }
            if (dx > tol) continue
            val score = dx + bestDy
            if (score < bestScore) {
                bestScore = score
                best = key
            }
        }
        return best
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        for (key in keys) {
            // 必须先把 rect 填成子视图自身的大小，再转换到本视图坐标系；
            // 否则 rect 为空，命中测试永远失败。
            key.view.getDrawingRect(key.rect)
            offsetDescendantRectToMyCoords(key.view, key.rect)
        }
        // 更新每行的 y 范围，供命中测试快速过滤
        for (bucket in buckets) {
            var lo = Int.MAX_VALUE
            var hi = Int.MIN_VALUE
            for (key in bucket.keys) {
                if (key.rect.isEmpty) continue
                if (key.rect.top < lo) lo = key.rect.top
                if (key.rect.bottom > hi) hi = key.rect.bottom
            }
            bucket.top = lo
            bucket.bottom = hi
        }
    }

    private fun startRepeat(action: () -> KeyAction) {
        stopRepeat()
        val runnable = object : Runnable {
            override fun run() {
                val a = action()
                if (a !is KeyAction.None) onKey?.invoke(a)
                handler.postDelayed(this, REPEAT_INTERVAL_MS)
            }
        }
        repeatRunnable = runnable
        handler.postDelayed(runnable, REPEAT_DELAY_MS)
    }

    private fun stopRepeat() {
        repeatRunnable?.let { handler.removeCallbacks(it) }
        repeatRunnable = null
    }

    // ---------------------------------------------------------------- 渲染

    private fun build() {
        removeAllViews()
        keys.clear()
        buckets.clear()
        activePointers.clear()
        cancelAllLongPress()
        stopRepeat()
        val d = def ?: return
        buckets.clear()
        currentBucket = null
        for (row in d.rows) {
            val rl = LinearLayout(context).apply {
                orientation = HORIZONTAL
                setPadding(0, dp(2), 0, dp(2))
            }
            val bucket = RowBucket()
            buckets.add(bucket)
            currentBucket = bucket
            // 行高 = 键盘总高 × 该行 h%（小鹤的 h% 每页加起来都是 100，所以各页总高一致）
            val h = (totalHeightPx * row.heightPercent / 100f).toInt().coerceAtLeast(dp(16))
            // 半块模式：按累计宽度在 50% 处切开，只出自己那一半的键（左右两块是两个独立窗口）
            val rowTotal = row.keys.sumOf { it.width.toDouble() }.toFloat()
            val mid = rowTotal / 2f
            var splitAt = row.keys.size
            run {
                var a = 0f
                for (i in row.keys.indices) {
                    val kk = row.keys[i]
                    if (a + kk.width / 2f > mid) {
                        splitAt = i
                        break
                    }
                    a += kk.width
                }
            }
            for ((ki, k) in row.keys.withIndex()) {
                if (half == 0 && ki >= splitAt) continue
                if (half == 1 && ki < splitAt) continue
                val placeholder = isPlaceholder(k)
                val kind = kindOf(k)
                val iconSize = (h * 0.46f).toInt().coerceAtMost(dp(28))
                val labelView = TextView(context).apply {
                    if (k.icon.isNotEmpty()) {
                        // 图标键面：单色 PNG 按配色染色画在上，中文小字在下
                        setCompoundDrawables(
                            null,
                            iconDrawable(k.icon, keyTextColors(kind).defaultColor, iconSize),
                            null,
                            null,
                        )
                        compoundDrawablePadding = dp(1)
                        text = face("", k.hint, k.style, shift, faceSymbol(kind))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    } else {
                        text = face(faceLabel(k), k.hint, k.style, shift, faceSymbol(kind))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (k.hint.isNotEmpty()) 15f else 19f)
                    }
                    setTextColor(keyTextColors(kind))
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, 0)
                    isClickable = false
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    )
                }
                val corner: TextView? =
                    if (!placeholder && k.longLabel.isNotEmpty()) cornerLabel(k.longLabel, kind) else null
                val container = FrameLayout(context).apply {
                    isClickable = false
                    background = if (placeholder) null else keyBackground(kind)
                    addView(labelView)
                    // 键角上的长按字符（小鹤键盘绑定的长按内容）
                    corner?.let { addView(it) }
                }
                val lp = LayoutParams(0, h, k.width)
                lp.marginStart = dp(2)
                lp.marginEnd = dp(2)
                rl.addView(container, lp)
                val holder = KeyHolder(
                        view = container,
                        labelView = labelView,
                        k = k,
                        kind = kind,
                        cornerView = corner,
                        click = toAction(k.click, shift),
                        long = k.long?.let { toAction(it, shift) },
                        composing = k.composing?.let { candToAction(it) },
                        up = k.swipeUp?.let { toAction(it, shift) },
                        down = k.swipeDown?.let { toAction(it, shift) },
                        left = k.swipeLeft?.let { toAction(it, shift) },
                        right = k.swipeRight?.let { toAction(it, shift) },
                )
                keys.add(holder)
                currentBucket?.keys?.add(holder)
            }
            addView(rl)
        }
    }

    /** 键的种类：key / functional / enter / space 四套样式（底色和字色都不同）。 */
    private enum class KeyKind { NORMAL, FUNC, ENTER, SPACE }

    private fun kindOf(k: KeyDef): KeyKind {
        val c = k.click
        if (c is KbAction && c.kind == "key") {
            return when (c.arg) {
                "Return", "Enter", "KP_Enter" -> KeyKind.ENTER
                "space" -> KeyKind.SPACE
                else -> KeyKind.FUNC
            }
        }
        return KeyKind.NORMAL
    }

    private fun faceColor(kind: KeyKind) = when (kind) {
        KeyKind.FUNC -> palette.funcFace
        KeyKind.ENTER -> palette.enterFace
        KeyKind.SPACE -> palette.spaceFace
        KeyKind.NORMAL -> palette.keyFace
    }

    private fun facePressed(kind: KeyKind) = when (kind) {
        KeyKind.FUNC -> palette.funcPressed
        KeyKind.ENTER -> palette.enterPressed
        KeyKind.SPACE -> palette.keyPressed
        KeyKind.NORMAL -> palette.keyPressed
    }

    private fun faceText(kind: KeyKind) = when (kind) {
        KeyKind.FUNC -> palette.funcText
        KeyKind.ENTER -> palette.enterText
        KeyKind.SPACE -> palette.spaceText
        KeyKind.NORMAL -> palette.keyText
    }

    private fun faceSymbol(kind: KeyKind) =
        if (kind == KeyKind.FUNC) palette.funcSymbol else palette.keySymbol

    private fun facePressedText(kind: KeyKind) = when (kind) {
        KeyKind.FUNC -> palette.funcPressedText
        KeyKind.ENTER -> palette.enterPressedText
        KeyKind.SPACE -> palette.keyPressedText
        KeyKind.NORMAL -> palette.keyPressedText
    }

    /** 键角的长按字符（画在键角上，10sp）。 */
    private fun cornerLabel(text: String, kind: KeyKind) = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        setTextColor(faceSymbol(kind))
        alpha = 0.7f
        isClickable = false
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(1)
            marginEnd = dp(3)
        }
    }

    /** 图标缓存：单色 PNG（assets/icons/&lt;name&gt;.png），按「名字|颜色|尺寸」缓存染色结果。 */
    private val iconCache = HashMap<String, Drawable>()

    /**
     * 键面图标：读 assets/icons 下的 ic_*.png，缩到键高的一半，用 SRC_IN 套上按键文字色
     * （12 套配色自动跟着变）。
     */
    private fun iconDrawable(name: String, color: Int, sizePx: Int): Drawable? {
        val cacheKey = "$name|$color|$sizePx"
        iconCache[cacheKey]?.let { return it }
        val src = runCatching {
            context.assets.open("icons/$name.png").use { BitmapFactory.decodeStream(it) }
        }.getOrNull() ?: return null
        val scaled = Bitmap.createScaledBitmap(src, sizePx, sizePx, true)
        if (scaled !== src) src.recycle()
        val d = BitmapDrawable(context.resources, scaled).apply {
            colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
            setBounds(0, 0, sizePx, sizePx)
        }
        iconCache[cacheKey] = d
        return d
    }

    /** ascii 模式下的键面字：有 ascii 替身就用替身的字，中文标点映射成半角。 */
    private fun faceLabel(k: KeyDef): String {
        if (!asciiMode) return k.label
        val alt = k.asciiAlt
        if (alt != null && (alt.kind == "sym" || alt.kind == "text") && alt.arg.isNotEmpty()) {
            return alt.arg
        }
        val core = k.label.trim()
        if (core.isEmpty()) return k.label
        val map = mapOf(
            '，' to ',', '。' to '.', '？' to '?', '！' to '!', '：' to ':', '；' to ';',
            '、' to '\\', '（' to '(', '）' to ')', '“' to '"', '”' to '"', '‘' to '\'', '’' to '\'',
        )
        // 只有整串都是可映射的中文标点时才替换，避免把颜文字/词组里的标点改坏。
        if (core.any { it !in map }) return k.label
        return k.label.replace(core, core.map { map[it]!! }.joinToString(""))
    }

    /** 键面文字：主字 + 小号 hint（小鹤助记键盘的韵母/字根）。 */
    private fun face(
        label: String,
        hint: String,
        style: String,
        shift: Boolean,
        symbolColor: Int,
    ): CharSequence {
        val main = when {
            label.isEmpty() && style == "space" -> "空格"
            shift && label.length == 1 && label[0] in 'a'..'z' -> label.uppercase()
            else -> label
        }
        if (hint.isEmpty()) return main
        // 小字用 key_symbol_color（小鹤是灰的、孤寺是米白的），和主字分开上色
        if (main.isEmpty()) {
            val ss = SpannableStringBuilder(hint)
            ss.setSpan(RelativeSizeSpan(0.62f), 0, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ss.setSpan(ForegroundColorSpan(symbolColor), 0, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return ss
        }
        val ss = SpannableStringBuilder(main).append("\n")
        val start = ss.length
        ss.append(hint)
        ss.setSpan(RelativeSizeSpan(0.55f), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ss.setSpan(ForegroundColorSpan(symbolColor), start, ss.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return ss
    }

    private fun candToAction(a: KbAction): KeyAction =
        KeyAction.Cand(a.arg.toIntOrNull() ?: 0)

    private fun toAction(a: KbAction?, shift: Boolean): KeyAction {
        if (a == null) return KeyAction.None
        return when (a.kind) {
            "sym" -> if (a.arg.isEmpty()) {
                KeyAction.None
            } else {
                KeyAction.Sym(a.arg[0].code, if (shift || a.shift) InputEngine.MASK_SHIFT else 0)
            }
            "key" -> if (a.arg.isEmpty()) KeyAction.None else KeyAction.Named(a.arg)
            "ctrl" -> if (a.arg.isEmpty()) KeyAction.None else KeyAction.Ctrl(a.arg[0])
            "text" -> KeyAction.Text(a.arg)
            "kb" -> if (a.arg.isEmpty()) KeyAction.None else KeyAction.Kb(a.arg)
            "toggle" -> KeyAction.Toggle(a.arg)
            "cand" -> KeyAction.Cand(a.arg.toIntOrNull() ?: 0)
            "cmd" -> KeyAction.Cmd(a.arg, a.option)
            else -> KeyAction.None
        }
    }

    /**
     * 键底：圆角 + 1dp 边框。浅色那几套配色（小鹤/朝朝/纯白/谷歌/IOS）键面都接近白，
     * 差别主要就在边框色和功能键/回车键的底色上，所以这两样必须画出来。
     */
    private fun keyBackground(kind: KeyKind): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(facePressed(kind)))
        addState(intArrayOf(), rounded(faceColor(kind), palette.keyBorder))
    }

    private fun rounded(fill: Int, border: Int): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fill)
        cornerRadius = dp(KEY_RADIUS_DP).toFloat()
        if (border != fill) setStroke(dp(1), border)
    }

    /** 键面文字颜色：按下态用配色的 pressed 文字色（小鹤的按下态经常是反色）。 */
    private fun keyTextColors(kind: KeyKind): ColorStateList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
        intArrayOf(facePressedText(kind), faceText(kind)),
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val LONG_PRESS_MS = 400L
        const val REPEAT_DELAY_MS = 400L
        const val REPEAT_INTERVAL_MS = 55L

        /** 缝隙兜底命中的最大距离（dp）。 */
        const val TOUCH_SLOP_DP = 12f

        /** 判定滑动所需的最小位移（dp）。 */
        const val SWIPE_SLOP_DP = 16f
        /** 长按空格后拖动移动光标：每滑多少 dp 发一次 Left/Right。 */
        const val CURSOR_STEP_DP = 10f

        /** 键圆角（约 6dp）。 */
        const val KEY_RADIUS_DP = 6

        const val DIR_UP = 0
        const val DIR_DOWN = 1
        const val DIR_LEFT = 2
        const val DIR_RIGHT = 3
    }
}
