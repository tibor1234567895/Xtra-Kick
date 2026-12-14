package com.xtrakick.app.ui.view

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.RecyclerView

/**
 * RecyclerView that wraps its content height up to [maxHeightPx] when set (> 0),
 * avoiding fixed-height blank voids on short lists while remaining scrollable on tall lists.
 */
class MaxHeightRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RecyclerView(context, attrs, defStyleAttr) {

    var maxHeightPx: Int = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val constrainedHeightSpec = if (maxHeightPx > 0) {
            val mode = MeasureSpec.getMode(heightSpec)
            val size = MeasureSpec.getSize(heightSpec)
            when (mode) {
                MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
                else -> MeasureSpec.makeMeasureSpec(minOf(size, maxHeightPx), mode)
            }
        } else {
            heightSpec
        }
        super.onMeasure(widthSpec, constrainedHeightSpec)
    }
}
