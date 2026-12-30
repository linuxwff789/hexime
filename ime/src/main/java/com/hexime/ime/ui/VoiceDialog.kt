package com.hexime.ime.ui

import android.app.Dialog
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 语音输入窗口：顶栏「语音」键弹出。
 *
 * - 听写期间实时把识别文字写进下方 EditText；
 * - 结束后自动变回可编辑状态，点文字会正常弹出当前输入法（Hexime/其他）修改；
 * - 点「发送」把修改后的文字提交回原输入框（窗口先关掉、焦点回到原编辑器再上屏）。
 *
 * 窗口类型与 AddWordDialog 一样必须是 TYPE_APPLICATION_OVERLAY（IME 里弹可聚焦窗口）。
 */
class VoiceDialog(
    private val context: Context,
    private val palette: Palette,
    private val onStop: () -> Unit,
    private val onSend: (String) -> Unit,
    private val onCancel: () -> Unit,
) {
    private var dialog: Dialog? = null
    private var edit: EditText? = null
    private var statusView: TextView? = null
    private var stopBtn: Button? = null
    private var sendBtn: Button? = null
    private var silentClose = false

    /** 还在录音/识别中：此时不允许发送。 */
    private var recording = true

    fun show() {
        dismissSilently()
        silentClose = false
        recording = true

        val pad = dp(14)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(palette.candidateBg)
                cornerRadius = dp(18).toFloat()
            }
            clipToOutline = true
            // 自己拿焦点：弹窗刚出现时不主动弹输入法，点文字（EditText）才弹
            isFocusable = true
            isFocusableInTouchMode = true
        }

        root.addView(TextView(context).apply {
            text = "语音输入"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(palette.candidateText)
            setPadding(dp(2), 0, dp(2), dp(4))
        })

        val status = TextView(context).apply {
            text = "正在听写…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.candidateComment)
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        statusView = status
        root.addView(status)

        val box = EditText(context).apply {
            hint = "识别结果会显示在这里，可修改"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(palette.keyText)
            setHintTextColor(palette.candidateComment)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            isFocusable = true
            isFocusableInTouchMode = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(palette.keyFace)
                cornerRadius = dp(10).toFloat()
                if (palette.keyBorder != palette.keyFace) setStroke(dp(1), palette.keyBorder)
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    sendBtn?.isEnabled = !recording && !s.isNullOrBlank()
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        edit = box
        root.addView(
            box,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(2); bottomMargin = dp(8) },
        )

        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        buttons.addView(button("取消") { dismiss() })
        val stop = button("完成") { onStop() }
        stopBtn = stop
        buttons.addView(stop)
        val send = button("发送") { send() }
        send.isEnabled = false
        send.alpha = 0.4f
        sendBtn = send
        buttons.addView(send)
        root.addView(buttons)

        val d = Dialog(context)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        d.setContentView(root)
        d.setCanceledOnTouchOutside(true)
        d.setOnDismissListener {
            dialog = null
            if (!silentClose) onCancel()
        }
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(0x00000000))
            val lp = attributes
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            lp.gravity = Gravity.CENTER
            lp.width = (context.resources.displayMetrics.widthPixels * 0.92f).toInt()
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            // 初始不自动弹输入法：先让 root 拿焦点，点 EditText 才弹
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            )
            attributes = lp
        }
        d.show()
        dialog = d
        root.requestFocus()
        setSendEnabled(false)
    }

    /** 开始录音（已启动时由服务调用）。 */
    fun setListening() {
        recording = true
        statusView?.text = "正在听写…"
        stopBtn?.let { it.text = "完成"; it.isEnabled = true }
        setSendEnabled(false)
    }

    /** 用户点了完成 / 自动停顿，正在等最终结果。 */
    fun setIdentifying() {
        statusView?.text = "识别中…"
        stopBtn?.isEnabled = false
        setSendEnabled(false)
    }

    /** 实时中间结果（整段替换）。 */
    fun setPartial(text: String) {
        val e = edit ?: return
        e.setText(text)
        e.setSelection(e.text?.length ?: 0)
    }

    /** 最终结果：文字填进可编辑框，允许修改后发送。 */
    fun setFinal(text: String) {
        recording = false
        val e = edit ?: return
        if (e.text?.toString() != text) {
            e.setText(text)
            e.setSelection(e.text?.length ?: 0)
        }
        statusView?.text = "识别完成，可修改后点「发送」"
        stopBtn?.isEnabled = false
        setSendEnabled(text.isNotBlank())
    }

    /** 出错/模型未下载等：保留已有文字，仍可编辑发送。 */
    fun setError(message: String) {
        recording = false
        statusView?.text = message
        stopBtn?.isEnabled = false
        setSendEnabled(!(edit?.text?.toString()?.trim().isNullOrEmpty()))
    }

    fun setStatus(message: String) {
        statusView?.text = message
    }

    /** 取消（不发送）；会触发 onCancel 回调。 */
    fun dismiss() {
        silentClose = false
        dialog?.dismiss()
        dialog = null
    }

    /** 发送/服务主动关闭：不触发 onCancel。 */
    fun dismissSilently() {
        silentClose = true
        dialog?.dismiss()
        dialog = null
    }

    private fun send() {
        val text = edit?.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) onSend(text)
    }

    private fun setSendEnabled(enabled: Boolean) {
        val b = sendBtn ?: return
        b.isEnabled = enabled
        b.alpha = if (enabled) 1f else 0.4f
    }

    private fun button(text: String, onClick: () -> Unit) = Button(context).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
