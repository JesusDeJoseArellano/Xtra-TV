package com.github.andreyasadchy.xtra.tv

import android.content.Intent
import android.view.KeyEvent
import android.view.View
import androidx.core.content.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.viewpager2.widget.ViewPager2
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.XtraModule
import com.github.andreyasadchy.xtra.model.ui.LocalChannelFollow
import com.github.andreyasadchy.xtra.ui.main.MainActivity
import com.github.andreyasadchy.xtra.ui.settings.SettingsActivity
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.prefs
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/**
 * Uses the app with a (virtual) TV remote on an Android TV emulator, with [FakeTwitch] instead of
 * Twitch: 30 followed channels, all live. Each test is a bug that reached a TV once.
 */
@RunWith(AndroidJUnit4::class)
class TvRemoteTest {

    private val app = ApplicationProvider.getApplicationContext<XtraApp>()
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        XtraModule.testInterceptor = FakeTwitch
        applyTestSettings()
        val follows = app.xtraModule.localChannelFollowsRepository
        runBlocking {
            follows.getAll().forEach { follows.delete(it) }
            repeat(FakeTwitch.CHANNELS) {
                follows.save(LocalChannelFollow(FakeTwitch.channelId(it), "testchannel$it", FakeTwitch.channelName(it)))
            }
        }
        device.pressHome()
        launchApp()
        // A freshly booted emulator's very first app start can show an empty list; open it once more then
        // The app's very first start sets its own network library (not the one FakeTwitch can
        // answer); set the test settings again and start it once more then
        if (!waitUntil(30_000) { device.hasObject(channelCard(0)) }) {
            scenario?.close()
            applyTestSettings()
            launchApp()
        }
        waitFor("the Live list") { device.hasObject(channelCard(0)) }
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        device.waitForIdle(2_000)
    }

    private fun applyTestSettings() {
        app.prefs().edit(commit = true) {
            putString(C.NETWORK_LIBRARY, C.OKHTTP)
            putBoolean(C.UPDATE_CHECK_ENABLED, false)
            putString(C.PLAYER_AD_FILTER_CONFIG_URL, "")
            putBoolean(C.UI_FOLLOW_PAGER, true)
            putBoolean(C.PLAYER_MATCH_FRAME_RATE, false)
        }
    }

    private fun launchApp() {
        // Like a TV used with its remote: not in touch mode (where focus only shows after the first key press)
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        scenario = ActivityScenario.launch(
            Intent(app, MainActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    @After
    fun tearDown() {
        scenario?.close()
        XtraModule.testInterceptor = null
    }

    /** Down right after the app opens used to land on the Channels tab (below the search button). */
    @Test
    fun downAfterOpeningStaysOnLive() {
        assertEquals("Live", selectedTab())
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("Live", selectedTab())
        assertTrue("Focus should be on a Live card. ${describeFocus()}", focusInList())
    }

    /** Scrolling down the Live list used to jump to the Channels tab before the end. */
    @Test
    fun scrollingToTheEndStaysOnLive() {
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        repeat(FakeTwitch.CHANNELS) {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals("Tab after ${it + 1} presses of Down. ${describeFocus()}", "Live", selectedTab())
        }
        assertTrue("Focus should still be on a Live card. ${describeFocus()}", focusInList())
        assertTrue("The last channel should be reachable", device.hasObject(channelCard(FakeTwitch.CHANNELS - 1)))
    }

    /** Back used to shrink the player into a small window in the corner. */
    @Test
    fun backClosesThePlayerCompletely() {
        openFirstStream()
        var presses = 0
        while (playerOpen() && presses < 3) {
            press(KeyEvent.KEYCODE_BACK)
            presses++
        }
        assertTrue("The player should be closed after Back. ${describeFocus()}", !playerOpen())
        assertEquals("Live", selectedTab())
    }

    @Test
    fun channelUpSwitchesChannel() {
        openFirstStream()
        val first = onMain { it.supportFragmentManager.findFragmentById(R.id.playerContainer) }
        press(KeyEvent.KEYCODE_CHANNEL_UP)
        waitFor("another channel's player") {
            onMain { it.supportFragmentManager.findFragmentById(R.id.playerContainer) }.let { it != null && it !== first }
        }
    }

    @Test
    fun errorLogOpens() {
        scenario?.close()
        scenario = null
        ActivityScenario.launch(SettingsActivity::class.java).use {
            val playback = By.text(app.getString(R.string.playback_settings))
            waitFor("Playback in Settings") {
                device.hasObject(playback) || run {
                    device.pressDPadDown()
                    false
                }
            }
            device.findObject(playback).click()
            val log = By.text(app.getString(R.string.ad_filter_log))
            waitFor("the log setting") {
                device.hasObject(log) || run {
                    device.pressDPadDown()
                    false
                }
            }
            device.findObject(log).click()
            waitFor("the log") { device.hasObject(By.text(app.getString(R.string.ad_filter_log_close))) }
        }
    }

    /** A channel's card: its name is shown as "Name(login)". */
    private fun channelCard(index: Int) = By.textStartsWith(FakeTwitch.channelName(index) + "(")

    private fun openFirstStream() {
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Focus should be on a Live card. ${describeFocus()}", focusInList())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("the player") { playerOpen() }
        Thread.sleep(2_000)
    }

    private fun playerOpen() = onMain { it.supportFragmentManager.findFragmentById(R.id.playerContainer) != null }

    private fun selectedTab(): String? = onMain { activity ->
        activity.findViewById<TabLayout>(R.id.tabLayout)?.let { it.getTabAt(it.selectedTabPosition)?.text?.toString() }
    }

    /** Focus is on something in the page of the selected tab. */
    private fun focusInList(): Boolean = onMain { activity ->
        val focused = activity.currentFocus ?: return@onMain false
        var parent = focused.parent
        while (parent is View) {
            if (parent is ViewPager2) return@onMain true
            parent = parent.parent
        }
        false
    }

    private fun describeFocus(): String = onMain { activity ->
        val focused = activity.currentFocus
        val text = (focused as? android.widget.TextView)?.text ?: focused?.contentDescription
        "Focused: ${focused?.javaClass?.simpleName} ${focused?.let { runCatching { activity.resources.getResourceEntryName(it.id) }.getOrNull() }} '$text', selected tab: ${selectedTabOn(activity)}"
    }

    private fun selectedTabOn(activity: MainActivity) =
        activity.findViewById<TabLayout>(R.id.tabLayout)?.let { it.getTabAt(it.selectedTabPosition)?.text?.toString() }

    private fun press(key: Int) {
        device.pressKeyCode(key)
        device.waitForIdle(2_000)
        Thread.sleep(300)
    }

    private fun <T> onMain(block: (MainActivity) -> T): T {
        val current = scenario ?: fail("No activity").let { throw IllegalStateException() }
        var result: Result<T>? = null
        current.onActivity { result = runCatching { block(it) } }
        return result!!.getOrThrow()
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) return false
            Thread.sleep(250)
        }
        return true
    }

    private fun waitFor(what: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) {
                val follows = runBlocking { app.xtraModule.localChannelFollowsRepository.getAll().size }
                fail("Timed out waiting for $what.\nScreen:\n${screenTexts()}\nFollows in the database: $follows, network library: ${app.prefs().getString(C.NETWORK_LIBRARY, null)}\nRequests:\n" + synchronized(FakeTwitch.seen) { FakeTwitch.seen.takeLast(15).joinToString("\n") })
            }
            Thread.sleep(250)
        }
    }

    /** The texts on screen, for failure messages (the test log is all there is to go on). */
    private fun screenTexts(): String {
        val out = ByteArrayOutputStream()
        device.dumpWindowHierarchy(out)
        return Regex("text=\"([^\"]+)\"").findAll(out.toString()).map { it.groupValues[1] }.joinToString(" | ").take(3000)
    }
}
