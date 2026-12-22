package app.qingyi

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Debug-only English page for automated overlay tests (Story list + complex layout). */
class TestPageActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 36, 48, 80)
            setBackgroundColor(Color.WHITE)
        }
        fun addText(s: String, sp: Float, color: Int = Color.rgb(27, 30, 32), bold: Boolean = false, top: Int = 18, bg: Int? = null) {
            root.addView(TextView(this).apply {
                text = s; textSize = sp; setTextColor(color)
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                if (bg != null) { setBackgroundColor(bg); setPadding(24, 18, 24, 18) }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = top }
            })
        }
        addText("The Morning Gazette", 30f, Color.WHITE, true, 0, Color.rgb(25, 28, 30))
        addText("Library opening hours change this week", 15f, Color.rgb(161, 161, 161))
        addText("Section note 1: small gray text should stay readable", 13f, Color.rgb(161, 161, 161))
        addText("Breaking: the city library opens a new reading room for everyone", 19f, Color.WHITE, true, 24, Color.rgb(38, 70, 83))
        for (i in 1..27) {
            text("Story $i", 18f, bold = true, top = 34)
            text("Story $i paragraph: the quick brown fox jumps over the lazy dog near the river bank today.", 16f)
            text("Section note $i: opening hours and ticket prices are listed below the main hall.", 13f, Color.rgb(140, 140, 140))
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }
}
