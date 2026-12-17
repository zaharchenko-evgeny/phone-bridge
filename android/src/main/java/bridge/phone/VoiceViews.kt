package bridge.phone

import android.content.Context
import android.graphics.*
import android.view.View
import kotlin.math.*

class Symbol(context: Context, private val kind: Int, private val color: Int) : View(context) {
    override fun onDraw(canvas: Canvas) = with(canvas) {
        translate(width/2f, height/2f)
        val factor = resources.displayMetrics.density
        scale(factor, factor)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = this@Symbol.color
            strokeWidth = 2f
            strokeCap = Paint.Cap.ROUND
        }
        when(kind) {
            0 -> listOf(3,7,10,5,3).forEachIndexed { i,v -> drawLine(i*4f-8,-v.toFloat(),i*4f-8,v.toFloat(),p) }
            1 -> for (x in listOf(-9f,2f)) for (y in listOf(-9f,2f)) drawRoundRect(x,y,x+7,y+7,2f,2f,p)
            2 -> {
                drawCircle(0f,-5f,4f,p)
                drawArc(-8f,2f,8f,15f,180f,180f,false,p)
                drawArc(3f,-9f,10f,-1f,-80f,160f,false,p)
                drawArc(2f,2f,12f,15f,-80f,80f,false,p)
            }
            else -> {
                for (i in 0..2) {
                    val y = i*7f-7
                    val x = if(i==1) 4f else -4f
                    drawLine(-10f,y,x-2.5f,y,p)
                    drawCircle(x,y,2.5f,p)
                    drawLine(x+2.5f,y,10f,y,p)
                }
            }
        }
    }
}

class VoiceButton(context: Context, private val fill: Int, private val ink: Int) : View(context) {
    var done = false
        set(value) { field = value; invalidate() }
    var working = false
        set(value) {
            field = value
            contentDescription = if (value) "Cancel task" else "Speak a task"
            invalidate()
        }
    init {
        isFocusable = true
        isClickable = true
        working = false
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    override fun getAccessibilityClassName() = "android.widget.Button"
    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
    override fun onDraw(canvas: Canvas) = with(canvas) {
        translate(width/2f,height/2f)
        val factor = min(width,height) / 240f * if (isPressed) .93f else 1f
        scale(factor,factor)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if(done) Color.rgb(27,119,63) else fill }
        val path = Path()
        for (i in 0..216) {
            val t = (i * PI / 108).toFloat()
            val r = if (working) 100f else 107f * (1 + .055f*cos(9*t))
            if (i==0) path.moveTo(r,0f) else path.lineTo(r*cos(t),r*sin(t))
        }
        path.close()
        drawPath(path,p)
        p.color = ink
        if (done) {
            p.color = Color.WHITE
            p.strokeWidth = 9f
            p.strokeCap = Paint.Cap.ROUND
            drawLine(-34f,1f,-10f,25f,p)
            drawLine(-10f,25f,35f,-23f,p)
        } else if (working) drawRoundRect(-21f,-21f,21f,21f,6f,6f,p)
        else {
            drawRoundRect(-15f,-40f,15f,12f,15f,15f,p)
            p.strokeWidth = 7f
            p.strokeCap = Paint.Cap.ROUND
            p.style = Paint.Style.STROKE
            drawArc(-29f,-32f,29f,26f,0f,180f,false,p)
            drawLine(0f,26f,0f,40f,p)
        }
    }
}
