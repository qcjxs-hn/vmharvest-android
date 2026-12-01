package com.vmharvest.agent

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * 界面构造小工具：全部走 Material 3 组件。
 *
 * 手机端只有这一屏，所以不引 Compose（要加编译器插件、和现有 View 代码两套心智），
 * 用 Material Components 的 View 版即可：MaterialCardView / MaterialButton /
 * TextInputLayout 都需要的东西它都有，而且能直接替换掉手绘的圆角。
 */
object Ui {

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(),
            context.resources.displayMetrics).toInt()

    /** 从主题取色，避免各处硬编码色值。 */
    fun color(context: Context, attr: Int): Int = MaterialColors.getColor(context, attr, Color.GRAY)

    fun surface(context: Context): Int = color(context, com.google.android.material.R.attr.colorSurface)

    fun surfaceVariant(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorSurfaceVariant)

    fun outline(context: Context): Int = color(context, com.google.android.material.R.attr.colorOutline)

    fun onSurface(context: Context): Int = color(context, com.google.android.material.R.attr.colorOnSurface)

    fun onSurfaceVariant(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorOnSurfaceVariant)

    fun primary(context: Context): Int = color(context, com.google.android.material.R.attr.colorPrimary)

    fun error(context: Context): Int = color(context, com.google.android.material.R.attr.colorError)

    // --- 卡片 -------------------------------------------------------------

    /**
     * 卡片。返回的 [Card] 是个小包装：`view` 是外层 MaterialCardView（挂到页面用这个），
     * 往里塞控件用 `card.add(...)`。
     *
     * 为什么要包装一层：MaterialCardView 自己的 `setContentPadding` 和直接
     * `addView` 子控件会互相打架（子控件按 padding 计算位置，导致标题和内容叠在一起），
     * 所以里面固定放一个带 padding 的纵向 LinearLayout，所有内容都塞它。
     * 同时把「外层挂页面、内层装内容」这两件事绑在一起，避免再出现
     * 「把已有父容器的子控件又 addView 一次」的崩溃。
     */
    class Card(val view: MaterialCardView, val column: LinearLayout) {
        fun add(child: android.view.View) = column.addView(child)
        fun add(child: android.view.View, params: ViewGroup.LayoutParams) =
            column.addView(child, params)
    }

    /** 便捷构造：[Card] 版本。 */
    fun card(context: Context): Card {
        val (view, column) = cardWrapped(context)
        return Card(view, column)
    }

    /** 把卡片挂到页面上。 */
    fun addCard(page: LinearLayout, card: Card) {
        val parent = card.view.parent as? ViewGroup
        if (parent != null) parent.removeView(card.view)
        page.addView(card.view)
    }

    /** 底层构造：返回外层 MaterialCardView 和它内部的纵向容器。 */
    fun cardWrapped(context: Context): Pair<MaterialCardView, LinearLayout> {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        }
        val card = MaterialCardView(context).apply {
            setCardBackgroundColor(surface(context))
            strokeColor = outline(context)
            radius = dp(context, 14).toFloat()
            strokeWidth = dp(context, 1).coerceAtLeast(1)
            cardElevation = 0f
            setContentPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(column, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return card to column
    }

    /** 卡片里的小标题。 */
    fun sectionTitle(context: Context, text: String): android.widget.TextView =
        android.widget.TextView(context).apply {
            this.text = text
            textSize = 11f
            setTextColor(primary(context))
            letterSpacing = 0.1f
            typeface = Typeface.DEFAULT_BOLD
        }

    fun caption(context: Context, text: String): android.widget.TextView =
        android.widget.TextView(context).apply {
            this.text = text
            textSize = 11f
            setTextColor(onSurfaceVariant(context))
        }

    fun spacer(context: Context, height: Int = 10): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, height))
    }

    // --- 按钮 -------------------------------------------------------------

    /** 按钮：去掉多余的最小宽度，否则三个中文按钮排一行会互相压住。 */
    private fun tune(b: MaterialButton): MaterialButton = b.apply {
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(context, 6), dp(context, 8), dp(context, 6), dp(context, 8))
        maxLines = 1
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** M3 填充按钮。 */
    fun filledButton(context: Context, text: String, onClick: () -> Unit): MaterialButton =
        tune(MaterialButton(context)).apply {
            this.text = text
            textSize = 13f
            setOnClickListener { onClick() }
        }

    /** M3 描边按钮。 */
    fun outlinedButton(context: Context, text: String, onClick: () -> Unit): MaterialButton =
        tune(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)).apply {
            this.text = text
            textSize = 13f
            setOnClickListener { onClick() }
        }

    /** M3 文字按钮（次要操作用，弱化视觉权重）。 */
    fun textButton(context: Context, text: String, onClick: () -> Unit): MaterialButton =
        tune(MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle)).apply {
            this.text = text
            textSize = 12f
            setOnClickListener { onClick() }
        }

    /** 危险动作：红字描边。 */
    fun dangerButton(context: Context, text: String, onClick: () -> Unit): MaterialButton =
        outlinedButton(context, text, onClick).apply {
            setTextColor(error(context))
            strokeColor = ColorStateList.valueOf(error(context))
        }

    fun buttonRow(context: Context, vararg views: View): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEachIndexed { index, view ->
                val params = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                if (index > 0) params.marginStart = dp(context, 8)
                view.layoutParams = params
                addView(view)
            }
        }

    // --- 输入 -------------------------------------------------------------

    /**
     * 输入框：标签 + 输入框 + 说明，三段明确分开。
     *
     * 为什么不用 `TextInputLayout`：代码里 new 出来的 TextInputLayout 对主题属性
     * 解析不稳定——试过 Outlined 和 Filled 两种，都退化成「一条下划线」甚至
     * 标签和内容叠字。这里自己画：标签是独立 TextView，输入框是带圆角背景的
     * EditText，位置关系完全可预期，深色主题下也看得清边框。
     */
    fun inputField(context: Context, label: String, value: String, helper: String = ""): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 8), 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

            addView(TextView(context).apply {
                text = label
                textSize = 11f
                setTextColor(onSurfaceVariant(context))
                setPadding(dp(context, 2), 0, 0, dp(context, 4))
            })

            addView(android.widget.EditText(context).apply {
                setText(value)
                textSize = 13f
                setTextColor(onSurface(context))
                setSingleLine(true)
                setPadding(dp(context, 10), dp(context, 9), dp(context, 10), dp(context, 9))
                background = boxDrawable(context)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            if (helper.isNotBlank()) {
                addView(TextView(context).apply {
                    text = helper
                    textSize = 10f
                    setTextColor(withAlpha(onSurfaceVariant(context), 0.8f))
                    setPadding(dp(context, 2), dp(context, 3), 0, 0)
                })
            }
        }

    fun editTextOf(field: LinearLayout): android.widget.EditText = field.getChildAt(1) as android.widget.EditText

    /** 取输入框里的文字。 */
    fun textOf(field: LinearLayout): String = editTextOf(field).text?.toString().orEmpty()

    /** 输入框底：圆角 + 描边。 */
    private fun boxDrawable(context: Context): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(surfaceVariant(context))
            cornerRadius = dp(context, 8).toFloat()
            setStroke(dp(context, 1).coerceAtLeast(1), outline(context))
        }

    // --- 徽标 -------------------------------------------------------------

    /** 状态徽标：小圆点 + 文字 + 淡色底，一眼看出状态。 */
    fun badge(context: Context, text: String, tint: Int): android.widget.TextView =
        android.widget.TextView(context).apply {
            this.text = text
            textSize = 11f
            setTextColor(tint)
            setPadding(dp(context, 10), dp(context, 5), dp(context, 10), dp(context, 5))
            background = com.google.android.material.shape.MaterialShapeDrawable().apply {
                shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                    .setAllCornerSizes(dp(context, 20).toFloat())
                    .build()
                fillColor = ColorStateList.valueOf(withAlpha(tint, 0.14f))
                strokeColor = ColorStateList.valueOf(withAlpha(tint, 0.45f))
                strokeWidth = dp(context, 1).toFloat()
            }
        }

    fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }
}
