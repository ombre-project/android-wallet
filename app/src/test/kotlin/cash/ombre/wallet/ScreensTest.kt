// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet

import android.view.WindowManager
import androidx.annotation.StringRes
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.NodeVerdict
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.logic.ConnectionProblem
import cash.ombre.wallet.logic.ProxyAddress
import cash.ombre.wallet.logic.VaultProblem
import cash.ombre.wallet.ui.OwnerQuestion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app with nodes and a phone of its own. Its owner always says yes, and that unlocks the key if it is there. */
class TestApp : WalletApp() {
    val nodes = TestNodes()
    val phone = TestPhone()
    var isOwner = true

    override fun nodesModel() = nodes.model(Dispatchers.Main.immediate)

    override fun phoneModel() = phone.model(Dispatchers.Main.immediate)

    override val askOwner: OwnerQuestion = { _, onAnswer ->
        LaunchedEffect(Unit) {
            phone.isUnlocked = isOwner
            onAnswer(isOwner)
        }
    }
}

/** What people see and touch, on the screens of the real activity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = TestApp::class)
class ScreensTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as TestApp

    private fun words(@StringRes id: Int, vararg values: Any) = compose.activity.getString(id, *values)

    private fun find(@StringRes id: Int, vararg values: Any): SemanticsNodeInteraction =
        compose.onNodeWithText(words(id, *values), substring = true)

    private fun touch(@StringRes id: Int) = find(id).performScrollTo().performClick()

    private fun back() = compose.onNodeWithContentDescription(words(R.string.back)).performClick()

    @Test
    fun `mainnet is closed and says why`() {
        find(R.string.status_text).assertIsDisplayed()
        touch(R.string.nodes_title)
        compose.onNodeWithText(words(R.string.network_mainnet)).assertIsNotEnabled()
        find(R.string.network_mainnet_text).assertIsDisplayed()
        compose.onNodeWithText(words(R.string.network_testnet)).assertIsEnabled().assertIsSelected()
        touch(R.string.network_stagenet_text)
        find(R.string.nodes_of, words(R.string.network_stagenet)).assertExists()
        assertEquals(Network.STAGENET, app.nodes.stored.network)
    }

    @Test
    fun `a node is added, marked as the user's own, and removed`() {
        val text = "http://192.168.1.10:29744"
        app.nodes.answers[text] = Outcome.Ok(NodeVerdict.Ready)
        touch(R.string.nodes_title)
        touch(R.string.node_add)
        val field = compose.onNode(hasSetTextAction())
        field.performTextReplacement("http://node.example.org")
        find(R.string.address_plain_http).assertIsDisplayed()
        touch(R.string.node_save)
        assertNull(app.nodes.stored.node)
        field.performTextReplacement("no address")
        find(R.string.address_format).assertIsDisplayed()
        field.performTextReplacement("192.168.1.10")
        find(R.string.node_address_meant, text).assertIsDisplayed()
        compose.onNode(isToggleable()).assertIsOff()   // nobody's node is trusted unless the user says so
        touch(R.string.node_save)
        find(R.string.check_ready).assertExists()
        assertEquals(false, app.nodes.stored.node?.isMine)

        touch(R.string.node_change)
        compose.onNode(isToggleable()).performClick().assertIsOn()
        touch(R.string.node_save)
        find(R.string.node_mine).assertExists()
        assertEquals(true, app.nodes.stored.node?.isMine)
        touch(R.string.node_change)
        touch(R.string.node_remove)
        find(R.string.nodes_empty).assertExists()
        assertNull(app.nodes.stored.node)
    }

    @Test
    fun `the app says what is wrong with a node`() {
        app.nodes.answers["http://nas:29744"] = Outcome.Bad(ConnectionProblem.PERMISSION)
        app.nodes.answers["https://node.example.org:29744"] = Outcome.Ok(NodeVerdict.Syncing(1234, 56789))
        touch(R.string.nodes_title)
        for (text in listOf("nas", "node.example.org")) {
            touch(R.string.node_add)
            compose.onNode(hasSetTextAction()).performTextReplacement(text)
            touch(R.string.node_save)
        }
        find(R.string.problem_permission).assertExists()
        find(R.string.problem_permission_button).assertExists()
        find(R.string.check_syncing, "1,234", "56,789").assertExists()
        back()
        find(R.string.home_node, words(R.string.network_testnet), "http://nas:29744").assertIsDisplayed()
        find(R.string.problem_permission).assertIsDisplayed()

        // The user gives the permission in Android's settings and comes back.
        app.nodes.answers["http://nas:29744"] = Outcome.Ok(NodeVerdict.Ready)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        find(R.string.check_ready).assertIsDisplayed()
    }

    @Test
    fun `a proxy on the internet is not taken`() {
        touch(R.string.nodes_title)
        touch(R.string.proxy_switch)
        assertEquals(ProxyAddress.ORBOT, app.nodes.stored.proxy)
        val field = compose.onNode(hasSetTextAction())
        field.performTextReplacement("8.8.8.8:9050")
        find(R.string.proxy_plain).assertExists()
        assertEquals(ProxyAddress.ORBOT, app.nodes.stored.proxy)
        field.performTextReplacement("127.0.0.1:9150")
        assertEquals("127.0.0.1:9150", app.nodes.stored.proxy.toString())
        touch(R.string.proxy_switch)
        assertNull(app.nodes.stored.proxy)
    }

    private fun isSecret() = compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test
    fun `nobody can take a picture of a secret screen`() {
        assertEquals(false, isSecret())
        touch(R.string.phone_title)
        compose.waitForIdle()
        assertEquals(true, isSecret())
        back()
        compose.waitForIdle()
        assertEquals(false, isSecret())
        touch(R.string.nodes_title)
        compose.waitForIdle()
        assertEquals(false, isSecret())
    }

    @Test
    fun `the phone test, from the first try to a lost key`() {
        touch(R.string.phone_title)
        app.phone.problem = VaultProblem.NO_SCREEN_LOCK
        touch(R.string.phone_test)
        find(R.string.vault_no_screen_lock).assertExists()
        find(R.string.vault_settings).assertExists()
        app.phone.problem = null
        app.isOwner = false
        touch(R.string.phone_test)
        find(R.string.vault_owner_needed).assertExists()
        app.isOwner = true
        touch(R.string.phone_test)
        find(R.string.phone_good_text).assertExists()
        find(R.string.key_strongbox).assertExists()
        app.phone.hasKey = false
        touch(R.string.phone_open_again)
        find(R.string.vault_key_lost_title).assertExists()
        find(R.string.vault_key_lost).assertExists()
        back()
        find(R.string.home_phone_bad).assertIsDisplayed()
        touch(R.string.phone_title)
        touch(R.string.phone_delete)
        find(R.string.phone_test).assertExists()
    }
}
