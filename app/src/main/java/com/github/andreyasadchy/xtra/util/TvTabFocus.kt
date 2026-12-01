package com.github.andreyasadchy.xtra.util

import android.graphics.Rect
import android.view.FocusFinder
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.github.andreyasadchy.xtra.R
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.tabs.TabLayout

/**
 * D-pad (Android TV remote) support for a TabLayout + ViewPager2 screen.
 *
 * - Each tab can take focus, shows a focus ring and opens its page when focused.
 * - Up from the top row of the list moves focus to the tab bar (or the sort bar under it).
 * - Down from the tab bar moves focus into the page that is showing.
 *
 * Key handling is done by [handleTvTabKey], called from MainActivity.dispatchKeyEvent.
 * Call this right after TabLayoutMediator(...).attach().
 */
fun TabLayout.setupTvFocus(viewPager: ViewPager2) {
    if (!context.isTv()) return
    viewPager.setTag(R.id.tv_tab_layout, this)
    (parent as? View)?.setTag(R.id.tv_tab_pager, viewPager)
    val strip = getChildAt(0) as? ViewGroup ?: return
    for (i in 0 until strip.childCount) {
        configureTvTabView(strip.getChildAt(i))
    }
    // Tabs are rebuilt when the pager's adapter changes
    strip.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
        override fun onChildViewAdded(parent: View?, child: View?) {
            child?.let { configureTvTabView(it) }
        }

        override fun onChildViewRemoved(parent: View?, child: View?) {}
    })
}

private fun TabLayout.configureTvTabView(tabView: View) {
    tabView.isFocusable = true
    tabView.foreground = ContextCompat.getDrawable(context, R.drawable.tv_tab_focus)
    tabView.setOnFocusChangeListener { view, hasFocus ->
        if (hasFocus) {
            (0 until tabCount).firstOrNull { getTabAt(it)?.view === view }?.let { index ->
                if (selectedTabPosition != index) {
                    getTabAt(index)?.select()
                }
            }
        }
    }
}

/**
 * Returns true if the key was used to move focus between a tab bar and its pages.
 */
fun handleTvTabKey(focused: View, event: KeyEvent): Boolean {
    if (event.action != KeyEvent.ACTION_DOWN) return false
    return when (event.keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> moveUpToTabs(focused)
        KeyEvent.KEYCODE_DPAD_DOWN -> moveDownToPage(focused)
        else -> false
    }
}

private fun moveUpToTabs(focused: View): Boolean {
    var list: RecyclerView? = null
    var parent = focused.parent
    while (parent is View) {
        if (parent is ViewPager2) {
            val tabLayout = parent.getTag(R.id.tv_tab_layout) as? TabLayout ?: return false
            list?.let {
                // Still more of the list above: let it scroll / move normally
                if (it.canScrollVertically(-1) || FocusFinder.getInstance().findNextFocus(it, focused, View.FOCUS_UP) != null) {
                    return false
                }
            }
            val area = tabLayout.parent as? ViewGroup ?: return false
            // Prefer whatever sits just above the list in the header (e.g. the sort bar), else the selected tab
            // (always the selected tab, not the one that happens to be above, so the page doesn't change)
            val selectedTab = tabLayout.takeIf { it.visibility == View.VISIBLE }?.let { it.getTabAt(it.selectedTabPosition)?.view }
            val target = findInAreaFromView(area, focused, View.FOCUS_UP)
                ?.let { if (it.isInside(tabLayout)) selectedTab else it }
                ?: selectedTab
                ?: return false
            findAppBar(tabLayout)?.setExpanded(true, false)
            return target.requestFocus()
        }
        if (list == null && parent is RecyclerView && parent.layoutManager?.canScrollVertically() == true) {
            list = parent
        }
        parent = parent.parent
    }
    return false
}

private fun moveDownToPage(focused: View): Boolean {
    var area: ViewGroup? = null
    var view: View? = focused
    while (view != null) {
        if (view.getTag(R.id.tv_tab_pager) is ViewPager2) {
            area = view as? ViewGroup
            break
        }
        view = view.parent as? View
    }
    area ?: return false
    val viewPager = area.getTag(R.id.tv_tab_pager) as ViewPager2
    // Something else in the header below this view (e.g. the sort bar): go there first
    FocusFinder.getInstance().findNextFocus(area, focused, View.FOCUS_DOWN)?.let {
        return it.requestFocus()
    }
    val pages = viewPager.getChildAt(0) as? RecyclerView ?: return false
    val page = pages.layoutManager?.findViewByPosition(viewPager.currentItem) as? ViewGroup ?: return false
    val target = FocusFinder.getInstance().findNextFocus(page, null, View.FOCUS_DOWN) ?: return false
    return target.requestFocus()
}

private fun findInAreaFromView(area: ViewGroup, focused: View, direction: Int): View? {
    if (area.visibility != View.VISIBLE) return null
    val focusedLocation = IntArray(2).also { focused.getLocationOnScreen(it) }
    val areaLocation = IntArray(2).also { area.getLocationOnScreen(it) }
    val left = focusedLocation[0] - areaLocation[0]
    val top = focusedLocation[1] - areaLocation[1]
    val rect = Rect(left, top, left + focused.width, top + focused.height)
    return FocusFinder.getInstance().findNextFocusFromRect(area, rect, direction)
}

private fun View.isInside(ancestor: View): Boolean {
    var view: View? = this
    while (view != null) {
        if (view === ancestor) return true
        view = view.parent as? View
    }
    return false
}

private fun findAppBar(view: View): AppBarLayout? {
    var parent = view.parent
    while (parent is View) {
        if (parent is AppBarLayout) return parent
        parent = parent.parent
    }
    return null
}
