package com.loopsai.chat.internal

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout

internal data class LoopsInsetsPadding(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

internal object LoopsWindowInsets {
    fun computeOverlapPadding(
        viewLeftInWindow: Int,
        viewTopInWindow: Int,
        viewWidth: Int,
        viewHeight: Int,
        rootWidth: Int,
        rootHeight: Int,
        barLeft: Int,
        barTop: Int,
        barRight: Int,
        barBottom: Int,
        imeBottom: Int
    ): LoopsInsetsPadding {
        if (viewWidth <= 0 || viewHeight <= 0 || rootWidth <= 0 || rootHeight <= 0) {
            return LoopsInsetsPadding(
                left = barLeft,
                top = barTop,
                right = barRight,
                bottom = maxOf(barBottom, imeBottom)
            )
        }
        val distFromLeft = maxOf(0, viewLeftInWindow)
        val distFromTop = maxOf(0, viewTopInWindow)
        val distFromRight = maxOf(0, rootWidth - (viewLeftInWindow + viewWidth))
        val distFromBottom = maxOf(0, rootHeight - (viewTopInWindow + viewHeight))
        return LoopsInsetsPadding(
            left = maxOf(0, barLeft - distFromLeft),
            top = maxOf(0, barTop - distFromTop),
            right = maxOf(0, barRight - distFromRight),
            bottom = maxOf(0, maxOf(barBottom, imeBottom) - distFromBottom)
        )
    }

    fun layoutOffsetInRoot(view: View): Pair<Int, Int> {
        var left = 0
        var top = 0
        val root = view.rootView
        var current: View? = view
        while (current != null && current !== root) {
            left += current.left
            top += current.top
            current = current.parent as? View
        }
        return left to top
    }
}

internal class LoopsChatRootLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    override fun dispatchApplyWindowInsets(insets: WindowInsets): WindowInsets {
        super.dispatchApplyWindowInsets(insets)
        return insets
    }
}
