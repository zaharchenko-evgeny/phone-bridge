package bridge.phone

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.*
import android.os.Build
import android.view.*
import android.widget.*

@Suppress("DEPRECATION")
open class PhoneUi : Activity() {
    protected fun dp(n: Int) = (resources.displayMetrics.density * n).toInt()
    protected val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun tone(light: Int, night: Int, dayHex: String, nightHex: String) =
        if (Build.VERSION.SDK_INT >= 31) getColor(if (dark) night else light)
        else Color.parseColor(if (dark) nightHex else dayHex)

    protected val primary by lazy { tone(android.R.color.system_accent1_600, android.R.color.system_accent1_200, "#00685E", "#79D8C6") }
    protected val onPrimary by lazy { tone(android.R.color.system_accent1_0, android.R.color.system_accent1_800, "#FFFFFF", "#00382F") }
    protected val tint by lazy { tone(android.R.color.system_accent1_100, android.R.color.system_accent1_800, "#A3F3DF", "#005046") }
    protected val surface by lazy { tone(android.R.color.system_neutral1_10, android.R.color.system_neutral1_900, "#F6FBF8", "#101513") }
    protected val card by lazy { tone(android.R.color.system_neutral1_50, android.R.color.system_neutral2_800, "#E8F1ED", "#202C28") }
    protected val ink by lazy { tone(android.R.color.system_neutral1_900, android.R.color.system_neutral1_50, "#14201D", "#E1EAE6") }

    protected fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    protected fun android.app.AlertDialog.rounded() = apply {
        window?.setBackgroundDrawable(android.graphics.drawable.InsetDrawable(shape(surface, 28), dp(10)))
    }
    protected fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    protected fun LinearLayout.panel(accent: Boolean = false) = column().also {
        it.background = shape(if (accent) tint else card, 26)
        it.setPadding(dp(18), dp(12), dp(18), dp(16))
        addView(it, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(14) })
    }
    protected fun LinearLayout.label(value: String, size: Float = 16f) = TextView(context).also {
        it.text = value
        it.textSize = size
        it.setTextColor(ink)
        if (size >= 19f) it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        it.setPadding(0, dp(5), 0, dp(5))
        addView(it)
    }
    protected fun LinearLayout.button(value: String, filled: Boolean = false, action: () -> Unit) = Button(context).also {
        it.text = value
        it.isAllCaps = false
        it.textSize = 15f
        it.minHeight = dp(50)
        it.setPadding(dp(14), dp(8), dp(14), dp(8))
        it.backgroundTintList = null
        it.stateListAnimator = null
        it.background = RippleDrawable(ColorStateList.valueOf(0x27000000),
            shape(if (filled) primary else surface, 32), null)
        it.setTextColor(if (filled) onPrimary else primary)
        it.setOnClickListener { action() }
        addView(it, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(8) })
    }
    protected fun LinearLayout.toggle(title: String, checked: Boolean = false) = Switch(context).also {
        it.text = title
        it.isChecked = checked
        it.thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(primary, surface))
        it.minHeight = dp(52)
        it.switchPadding = dp(12)
        it.setTextColor(ink)
        addView(it)
    }
    protected fun page(title: String, full: Boolean = false): LinearLayout {
        val root = column().apply { setBackgroundColor(surface) }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val body = column()
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1,0,1f))
        if (!full) {
            val nav = LinearLayout(this).apply {
                setBackgroundColor(card)
                setPadding(dp(6),dp(10),dp(6),dp(10))
            }
            val screens = listOf(LocalActivity::class.java, AppsActivity::class.java, MainActivity::class.java)
            val labels = listOf("Assistant", "Apps", "Agents")
            screens.forEachIndexed { index, screen ->
                val selected = javaClass == screen
                val tab = column().apply {
                    gravity = Gravity.CENTER
                    isSelected = selected
                    isFocusable = true
                    contentDescription = labels[index]
                    addView(Symbol(context,index,if(selected) primary else ink).apply {
                        if (selected) background = shape(tint,18)
                    }, dp(66), dp(34))
                    label(labels[index],13f).apply { gravity = Gravity.CENTER; setPadding(0,dp(3),0,0) }
                    setOnClickListener {
                        if (!selected) {
                            if (screen != LocalActivity::class.java) startActivity(Intent(context,screen))
                            if (this@PhoneUi !is LocalActivity) finish()
                        }
                    }
                }
                nav.addView(tab,LinearLayout.LayoutParams(0,-2,1f))
            }
            root.addView(nav)
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        body.setPadding(dp(20),dp(20),dp(20),dp(16))
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val margin = maxOf(dp(20), (resources.displayMetrics.widthPixels - dp(580)) / 2)
                root.setPadding(bars.left,bars.top,bars.right,bars.bottom)
                body.setPadding(margin,dp(20),margin,dp(16))
                insets
            }
        }
        window.decorView.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        setContentView(root)
        if (title.isNotEmpty()) body.label(title, 31f)
        return body
    }

    protected fun LinearLayout.illustration() {
        addView(object : View(context) {
            override fun onDraw(c: Canvas) {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primary }
                c.translate(width/2f, height/2f)
                val scale = height / 108f
                c.scale(scale, scale)
                c.drawCircle(-62f,0f,42f,p)
                p.color = onPrimary
                p.strokeWidth = 3f
                p.style = Paint.Style.STROKE
                p.strokeCap = Paint.Cap.ROUND
                c.drawRoundRect(-78f,-27f,-46f,27f,6f,6f,p)
                c.drawLine(-66f,21f,-58f,21f,p)
                p.color = primary
                c.drawCircle(62f,0f,34f,p)
                c.drawOval(46f,-34f,78f,34f,p)
                for (y in listOf(-12f,12f)) c.drawLine(31f,y,93f,y,p)
                for (x in -12..20 step 8) c.drawPoint(x.toFloat(),0f,p)
                for (x in listOf(-111f,109f)) {
                    val y = if (x < 0) -27f else 25f
                    c.drawLine(x-5,y,x+5,y,p)
                    c.drawLine(x,y-5,x,y+5,p)
                }
            }
        }, -1, dp(108))
    }
}
