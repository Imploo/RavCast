package nl.tv.ravcast

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.widget.TextView
import kotlin.math.max

/** The RavLauncher / RavTube look. */
object Rav {
    const val AMBER = 0xFFFFB46B.toInt()
    const val INK = 0xFF101020.toInt()
    const val ROW_FILL = 0x8C121217.toInt()
    const val ROW_FILL_FOCUSED = 0xF2FFFFFF.toInt()
    const val ROW_EDGE = 0x26FFFFFF
    const val SOFT = 0xB3FFFFFF.toInt()
    const val FAINT = 0x66FFFFFF

    private var lexend: Typeface? = null

    fun dp(ctx: Context, v: Number) = (v.toFloat() * ctx.resources.displayMetrics.density).toInt()

    /** Lexend Exa Light, the launcher's font. */
    fun <T : TextView> font(tv: T, weight: Int = 300): T {
        if (lexend == null) lexend = try { tv.context.resources.getFont(R.font.lexend_exa) } catch (e: Exception) { Typeface.DEFAULT }
        tv.typeface = lexend
        tv.fontVariationSettings = "'wght' $weight"
        return tv
    }

    /** RavTube's row labels. */
    fun <T : TextView> sansMedium(tv: T): T {
        tv.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        return tv
    }

    /** Small spaced capitals, like the launcher's section titles. */
    fun <T : TextView> caps(tv: T): T {
        tv.textSize = 9f
        tv.letterSpacing = 0.12f
        tv.setTextColor(FAINT)
        tv.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        tv.isAllCaps = true
        return tv
    }

    fun oval(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    fun row(ctx: Context, focused: Boolean) = GradientDrawable().apply {
        setColor(if (focused) ROW_FILL_FOCUSED else ROW_FILL)
        cornerRadius = dp(ctx, 12).toFloat()
        setStroke(max(1, dp(ctx, 0.75f)), ROW_EDGE)
    }

    /** Glass edge: hairline light edge all round plus a specular line along the top, brightest in the middle. */
    fun glassEdge(ctx: Context, radiusDp: Int = 12): Drawable {
        val edge = GradientDrawable().apply {
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setStroke(max(1, dp(ctx, 0.75f)), 0x2EFFFFFF)
            setColor(Color.TRANSPARENT)
        }
        val rim = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0x00FFFFFF, 0x99FFFFFF.toInt(), 0xF2FFFFFF.toInt(), 0x99FFFFFF.toInt(), 0x00FFFFFF))
        return LayerDrawable(arrayOf(edge, rim)).apply {
            val inset = dp(ctx, radiusDp)
            setLayerInset(1, inset, 0, inset, 0)
            setLayerHeight(1, max(2, dp(ctx, 1)))
            setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL)
        }
    }
}
