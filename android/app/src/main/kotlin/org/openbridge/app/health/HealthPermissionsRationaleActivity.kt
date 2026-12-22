package org.openbridge.app.health

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.openbridge.app.R

/**
 * What Health Connect and the permission screen open when the user asks why OpenBridge needs its
 * permissions. Health Connect answers a request only for apps that have such an activity (see the
 * manifest). The theme gives the colors, from the wallpaper on Android 12 and later.
 */
class HealthPermissionsRationaleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(R.string.health_rationale_title, size = 24f, above = 0))
            addView(text(R.string.health_rationale_data, size = 14f, above = 12))
            addView(text(R.string.health_rationale_permissions, size = 14f, above = 12))
        }
        val page = ScrollView(this).apply {
            clipToPadding = false
            addView(texts)
        }
        setContentView(page)
        keepOutOfSystemBars(page)
    }

    private fun text(@StringRes content: Int, size: Float, above: Int) = TextView(this).apply {
        setText(content)
        textSize = size
        setTextColor(getColor(R.color.openbridge_text))
        setLineSpacing(0f, 1.2f)
        setPadding(0, pixels(above), 0, 0)
    }

    /** Android 15 and later draw every window under the system bars, so the page keeps its text out of them. */
    private fun keepOutOfSystemBars(page: ScrollView) {
        WindowCompat.enableEdgeToEdge(window)
        val margin = pixels(24)
        ViewCompat.setOnApplyWindowInsetsListener(page) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(margin + bars.left, margin + bars.top, margin + bars.right, margin + bars.bottom)
            insets
        }
    }

    private fun pixels(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
