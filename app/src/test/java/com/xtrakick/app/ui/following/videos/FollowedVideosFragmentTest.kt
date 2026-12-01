package com.xtrakick.app.ui.following.videos

import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.paging.LoadState
import com.xtrakick.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class FollowedVideosFragmentTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun hasSuitableSnackbarParentReturnsFalseWhenDetached() {
        val root = ConstraintLayout(context)
        assertFalse(hasSuitableSnackbarParent(root))
    }

    @Test
    fun hasSuitableSnackbarParentReturnsFalseWithoutFrameOrCoordinatorAncestor() {
        val root = ConstraintLayout(context)
        LinearLayout(context).addView(root)
        assertFalse(hasSuitableSnackbarParent(root))
    }

    @Test
    fun hasSuitableSnackbarParentReturnsTrueWithFrameLayoutParent() {
        val root = ConstraintLayout(context)
        FrameLayout(context).addView(root)
        assertTrue(hasSuitableSnackbarParent(root))
    }

    @Test
    fun hasSuitableSnackbarParentReturnsTrueWithNestedCoordinatorLayoutAncestor() {
        val root = ConstraintLayout(context)
        val inner = LinearLayout(context).apply { addView(root) }
        CoordinatorLayout(context).addView(inner)
        assertTrue(hasSuitableSnackbarParent(root))
    }

    @Test
    fun resolveFollowedVideosFailureMessagePrioritizesRefreshErrorOverPartialFailure() {
        assertNull(resolveFollowedVideosFailureMessage(partialFailure = false, refreshState = LoadState.NotLoading(false)))
        assertNull(resolveFollowedVideosFailureMessage(partialFailure = false, refreshState = LoadState.Loading))
        assertEquals(
            R.string.followed_videos_partial_failure,
            resolveFollowedVideosFailureMessage(partialFailure = true, refreshState = LoadState.NotLoading(false)),
        )
        assertEquals(
            R.string.videos_load_failed,
            resolveFollowedVideosFailureMessage(partialFailure = false, refreshState = LoadState.Error(RuntimeException("boom"))),
        )
        assertEquals(
            R.string.videos_load_failed,
            resolveFollowedVideosFailureMessage(partialFailure = true, refreshState = LoadState.Error(RuntimeException("boom"))),
        )
    }
}
