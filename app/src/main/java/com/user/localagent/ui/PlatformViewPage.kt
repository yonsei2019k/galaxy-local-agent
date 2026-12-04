package com.user.localagent.ui

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.user.localagent.runtime.R
import kotlin.math.roundToInt

/** Gives framework-view pages the same canvas and safe content gutter as the Compose destinations. */
internal fun Activity.setPlatformPage(content: View) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    val frame = FrameLayout(this).apply {
        setBackgroundColor(getColor(R.color.zip_token_page))
        addView(content)
    }
    val gutter = (ZipHapTokens.Gutter.value * resources.displayMetrics.density).roundToInt()
    ViewCompat.setOnApplyWindowInsetsListener(frame) { view, insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
        view.setPadding(safe.left + gutter, safe.top + gutter, safe.right + gutter, safe.bottom + gutter)
        insets.inset(safe.left, safe.top, safe.right, safe.bottom)
    }
    setContentView(frame)
    ViewCompat.requestApplyInsets(frame)
}
