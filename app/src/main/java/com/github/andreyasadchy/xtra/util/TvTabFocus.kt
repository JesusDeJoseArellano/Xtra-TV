package com.github.andreyasadchy.xtra.util

import android.graphics.Rect
import android.os.Build
import android.util.TypedValue
import android.view.FocusFinder
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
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
 * - Tabs are taller with larger text, so they are easy to see and land on from the couch.
 * - OK on a tab opens it and moves focus into its list.
 * - Up from the top row of the list moves focus to the tab bar (or the sort bar under it).
 * - Back from anywhere in a list jumps straight to the tab bar; Back again goes back as usual.
 * - Down from above the tabs (the search and menu buttons) goes to the selected tab, not the tab
 *   that happens to be below (which would switch tabs: Down on Live jumping to Channels).
 * - When the screen opens with nothing focused, focus starts on the selected tab.
 * - Down from the tab bar moves focus into the page that is showing. If that page has nothing to
 *   focus yet (still loading or refreshing), focus stays on the tab.
 * - Down, Left and Right never move focus out of the page that is showing (a "fence"): where
 *   Android's focus search would leave it (e.g. at the bottom of a list whose next rows are still
 *   loading), focus stays put and the list scrolls a bit instead, so more of it loads.
 * - Only the page that is showing can take focus. The pager keeps the other tabs' pages loaded
 *   next to it, and Android's own focus search could otherwise land on one of their cards and
 *   switch tabs (Down on Live jumping to Channels).
 *
 * Key handling is done by [handleTvTabKey], called from MainActivity.dispatchKeyEvent.
 * Call this right after TabLayoutMediator(...).attach().
 */
fun TabLayout.setupTvFocus(viewPager: ViewPager2) {
    if (!context.isTv()) return
    viewPager.setTag(R.id.tv_tab_layout, this)
    (parent as? View)?.setTag(R.id.tv_tab_pager, viewPager)
    // Bigger tab bar, easier to aim at with the remote
    val density = resources.displayMetrics.density
    layoutParams?.let {
        it.height = (TV_TAB_HEIGHT_DP * density).toInt()
        layoutParams = it
    }
    val strip = getChildAt(0) as? ViewGroup ?: return
    for (i in 0 until strip.childCount) {
        configureTvTabView(strip.getChildAt(i))
    }
    blockFocusOnHiddenPages(viewPager)
    // Start on the selected tab, not wherever Android puts focus first (the search button): it's
    // the screen's default focus, which Android uses whenever nothing has focus (also on the first
    // remote press), and it's focused once the screen is laid out.
    fun markDefault() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            for (i in 0 until tabCount) {
                getTabAt(i)?.view?.isFocusedByDefault = i == selectedTabPosition
            }
        }
    }
    markDefault()
    addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
        override fun onTabSelected(tab: TabLayout.Tab?) = markDefault()
        override fun onTabUnselected(tab: TabLayout.Tab?) {}
        override fun onTabReselected(tab: TabLayout.Tab?) {}
    })
    fun focusSelectedTab() {
        val focused = rootView?.findFocus()
        val appBar = findAppBar(this)
        if (isAttachedToWindow && isShown && (focused == null || (appBar != null && focused.isInside(appBar) && !focused.isInside(this)))) {
            getTabAt(selectedTabPosition)?.view?.requestFocus()
        }
    }
    post { focusSelectedTab() }
    // The window may get focus only later (when the app opens); focus the tab then too
    viewTreeObserver.addOnWindowFocusChangeListener(object : android.view.ViewTreeObserver.OnWindowFocusChangeListener {
        override fun onWindowFocusChanged(hasFocus: Boolean) {
            if (hasFocus) {
                post { focusSelectedTab() }
                if (viewTreeObserver.isAlive) viewTreeObserver.removeOnWindowFocusChangeListener(this)
            }
        }
    })
    // Tabs are rebuilt when the pager's adapter changes
    strip.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
        override fun onChildViewAdded(parent: View?, child: View?) {
            child?.let { configureTvTabView(it) }
        }

        override fun onChildViewRemoved(parent: View?, child: View?) {}
    })
}

/** Lets only the page that is showing take focus, now and whenever the page or the loaded pages change. */
private fun blockFocusOnHiddenPages(viewPager: ViewPager2) {
    val pages = viewPager.getChildAt(0) as? RecyclerView ?: return
    fun update() {
        for (i in 0 until pages.childCount) {
            val page = pages.getChildAt(i) as? ViewGroup ?: continue
            page.descendantFocusability = if (pages.getChildAdapterPosition(page) == viewPager.currentItem) {
                ViewGroup.FOCUS_AFTER_DESCENDANTS
            } else {
                ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
        }
    }
    viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            update()
        }
    })
    pages.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
        override fun onChildViewAttachedToWindow(view: View) {
            pages.post { update() }
        }

        override fun onChildViewDetachedFromWindow(view: View) {}
    })
    update()
}

private const val TV_TAB_HEIGHT_DP = 64
private const val TV_TAB_TEXT_SP = 20f

private fun TabLayout.configureTvTabView(tabView: View) {
    tabView.isFocusable = true
    tabView.foreground = ContextCompat.getDrawable(context, R.drawable.tv_tab_focus)
    tabView.enlargeTabText()
    tabView.post { tabView.enlargeTabText() }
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

private fun View.enlargeTabText() {
    when (this) {
        is TextView -> setTextSize(TypedValue.COMPLEX_UNIT_SP, TV_TAB_TEXT_SP)
        is ViewGroup -> for (i in 0 until childCount) getChildAt(i).enlargeTabText()
    }
}

/**
 * Returns true if the key was used to move focus between a tab bar and its pages.
 */
fun handleTvTabKey(focused: View, event: KeyEvent): Boolean {
    return when (event.keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> openFocusedTab(focused, event)
        KeyEvent.KEYCODE_BACK -> backToTabs(focused, event)
        KeyEvent.KEYCODE_DPAD_UP -> event.action == KeyEvent.ACTION_DOWN && moveUpToTabs(focused)
        KeyEvent.KEYCODE_DPAD_DOWN -> event.action == KeyEvent.ACTION_DOWN && (moveDownToPage(focused) || keepInPage(focused, View.FOCUS_DOWN))
        KeyEvent.KEYCODE_DPAD_LEFT -> event.action == KeyEvent.ACTION_DOWN && keepInPage(focused, View.FOCUS_LEFT)
        KeyEvent.KEYCODE_DPAD_RIGHT -> event.action == KeyEvent.ACTION_DOWN && keepInPage(focused, View.FOCUS_RIGHT)
        else -> false
    }
}

/**
 * OK on a tab: open that tab and move focus into its list.
 * Done on key up (and key down is swallowed) so the press never reaches the card that gets focus.
 */
private fun openFocusedTab(focused: View, event: KeyEvent): Boolean {
    val tabLayout = focused.parent?.parent as? TabLayout ?: return false
    val viewPager = (tabLayout.parent as? View)?.getTag(R.id.tv_tab_pager) as? ViewPager2 ?: return false
    val index = (0 until tabLayout.tabCount).firstOrNull { tabLayout.getTabAt(it)?.view === focused } ?: return false
    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
        if (tabLayout.selectedTabPosition != index) {
            tabLayout.getTabAt(index)?.select()
        }
        // The page may still be loading; try now and again once it is laid out
        if (!focusPage(viewPager)) {
            viewPager.post { focusPage(viewPager) }
        }
    }
    return true
}

/**
 * Back while in a list under a tab bar: jump to the selected tab instead of leaving the screen.
 * Done on key up (and key down is swallowed), like the system Back.
 */
private fun backToTabs(focused: View, event: KeyEvent): Boolean {
    var parent = focused.parent
    while (parent is View) {
        if (parent is ViewPager2) {
            val tabLayout = parent.getTag(R.id.tv_tab_layout) as? TabLayout ?: return false
            if (tabLayout.visibility != View.VISIBLE || !tabLayout.isAttachedToWindow) return false
            val selectedTab = tabLayout.getTabAt(tabLayout.selectedTabPosition)?.view ?: return false
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                findAppBar(tabLayout)?.setExpanded(true, true)
                selectedTab.requestFocus()
            }
            return true
        }
        parent = parent.parent
    }
    return false
}

/**
 * Returns true (the key is used up) if moving focus in [direction] from [focused], a view in a
 * pager page, would leave that page; focus then stays, and for Down the list scrolls by about a
 * row. Returns false to let the move happen normally.
 */
private fun keepInPage(focused: View, direction: Int): Boolean {
    // Text fields use Left / Right to move the cursor
    if (focused is android.widget.EditText) return false
    var list: RecyclerView? = null
    var parent = focused.parent
    while (parent is View) {
        if (parent is ViewPager2) {
            if (parent.getTag(R.id.tv_tab_layout) !is TabLayout) return false
            val pages = parent.getChildAt(0) as? RecyclerView ?: return false
            val page = pages.layoutManager?.findViewByPosition(parent.currentItem) ?: return false
            if (!focused.isInside(page)) return false
            val next = focused.focusSearch(direction)
            if (next == null || next.isInside(page)) return false
            if (direction == View.FOCUS_DOWN) {
                list?.smoothScrollBy(0, focused.height.coerceAtLeast(1))
            }
            return true
        }
        if (list == null && parent is RecyclerView && parent.layoutManager?.canScrollVertically() == true) {
            list = parent
        }
        parent = parent.parent
    }
    return false
}

private fun focusPage(viewPager: ViewPager2): Boolean {
    val pages = viewPager.getChildAt(0) as? RecyclerView ?: return false
    val page = pages.layoutManager?.findViewByPosition(viewPager.currentItem) as? ViewGroup ?: return false
    val target = FocusFinder.getInstance().findNextFocus(page, null, View.FOCUS_DOWN) ?: return false
    return target.requestFocus()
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
    if (focused.isInside(viewPager)) return false
    val tabLayout = viewPager.getTag(R.id.tv_tab_layout) as? TabLayout
    // Something else in the header below this view (e.g. the tabs below the search button, or the
    // sort bar below the tabs): go there first. Into the tab bar always on the selected tab, so
    // moving down never switches tabs.
    FocusFinder.getInstance().findNextFocus(area, focused, View.FOCUS_DOWN)?.takeUnless { it.isInside(viewPager) }?.let { next ->
        val target = if (tabLayout != null && next.isInside(tabLayout) && !focused.isInside(tabLayout)) {
            tabLayout.getTabAt(tabLayout.selectedTabPosition)?.view ?: next
        } else next
        return target.requestFocus()
    }
    // Nothing to focus in the page yet (loading or refreshing): stay here rather than letting
    // Android's focus search pick something else, such as a card of another tab's page.
    focusPage(viewPager)
    return true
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
