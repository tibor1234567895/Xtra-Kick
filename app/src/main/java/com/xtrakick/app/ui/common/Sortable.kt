package com.xtrakick.app.ui.common

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import com.xtrakick.app.databinding.SortBarBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job

interface Sortable {
    fun setupSortBar(sortBar: SortBarBinding, scope: CoroutineScope)
}

// Offscreen pages stay STARTED. Scope the observers to the current binding as well as the child view.
fun SortBarBinding.bindPage(page: Fragment?) {
    (sortText.tag as? Job)?.cancel()
    sortText.tag = null
    root.setOnClickListener(null)
    root.visibility = View.GONE
    filtersText.visibility = View.GONE
    filtersText.text = null
    sortText.text = null
    if (page is Sortable && page.view != null) {
        val pageJob = SupervisorJob(page.viewLifecycleOwner.lifecycleScope.coroutineContext.job)
        sortText.tag = pageJob
        page.setupSortBar(this, CoroutineScope(pageJob + Dispatchers.Main.immediate))
    }
}

fun Fragment.observeSortPage(pager: ViewPager2, bar: SortBarBinding, onBound: (Fragment) -> Unit) {
    val manager = childFragmentManager
    fun select(page: Fragment?) {
        bar.bindPage(page)
        if (page?.view != null) onBound(page)
    }
    val selection = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) = select(manager.findFragmentByTag("f$position"))
    }
    // A direct jump can select a destination before the fragment has a view.
    val creation = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
            if (f.tag == "f${pager.currentItem}") select(f)
        }
    }
    manager.registerFragmentLifecycleCallbacks(creation, false)
    pager.registerOnPageChangeCallback(selection)
    selection.onPageSelected(pager.currentItem)
    viewLifecycleOwner.lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            manager.unregisterFragmentLifecycleCallbacks(creation)
            pager.unregisterOnPageChangeCallback(selection)
            bar.bindPage(null)
        }
    })
}
