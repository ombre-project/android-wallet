// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.ui

import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import cash.ombre.wallet.NodesModel
import cash.ombre.wallet.PhoneModel
import kotlinx.serialization.Serializable

/** The screens of the app. */
@Serializable
sealed interface Screen : NavKey {
    /**
     * Whether nobody else may see this screen. Every new one has to answer this. A secret screen is not in screenshots,
     * screen recordings and the list of recent apps, and Android's content capture does not read it.
     */
    val isSecret: Boolean

    @Serializable
    data object Home : Screen {
        override val isSecret: Boolean get() = false
    }

    @Serializable
    data object Nodes : Screen {
        override val isSecret: Boolean get() = false
    }

    /** One node of the list, or a new one if [address] is null. */
    @Serializable
    data class OneNode(val address: String?) : Screen {
        override val isSecret: Boolean get() = false
    }

    /** It only tries out a password that protects nothing, but it is the pattern for the screens with real secrets. */
    @Serializable
    data object Phone : Screen {
        override val isSecret: Boolean get() = true
    }
}

/** Asks the owner of the phone to unlock a key, as long as it is shown: the question, and what to do with the answer. */
typealias OwnerQuestion = @Composable (String, (Boolean) -> Unit) -> Unit

@Composable
fun App(nodes: NodesModel, phone: PhoneModel, askOwner: OwnerQuestion) = OmbreTheme {
    val backStack = rememberNavBackStack(Screen.Home)
    val window = LocalActivity.current?.window
    val secrets = remember(window) { window?.let(::SecretScreens) }
    val back: () -> Unit = { if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(nodes, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { nodes.watch() } }

    @Composable
    fun Shown(screen: Screen, content: @Composable () -> Unit) {
        if (screen.isSecret && secrets != null) {
            DisposableEffect(secrets) {
                secrets.enter()
                onDispose { secrets.leave() }
            }
        }
        content()
    }

    NavDisplay(
        backStack = backStack,
        onBack = back,
        entryProvider = entryProvider {
            entry<Screen.Home> { screen ->
                Shown(screen) { HomeScreen(nodes, phone, { backStack.add(Screen.Nodes) }, { backStack.add(Screen.Phone) }) }
            }
            entry<Screen.Nodes> { screen ->
                Shown(screen) { NodesScreen(nodes, back) { backStack.add(Screen.OneNode(it?.toString())) } }
            }
            entry<Screen.OneNode> { screen -> Shown(screen) { OneNodeScreen(nodes, screen.address, back) } }
            entry<Screen.Phone> { screen -> Shown(screen) { PhoneScreen(phone, askOwner, back) } }
        },
    )
}

/** Hides the window as long as at least one secret screen is in it. While one slides over another, both are. */
class SecretScreens(private val window: Window) {
    private var count = 0

    fun enter() {
        if (count++ == 0) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun leave() {
        if (--count == 0) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
