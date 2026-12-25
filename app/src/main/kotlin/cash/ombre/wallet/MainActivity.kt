// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import cash.ombre.wallet.ui.App

class MainActivity : ComponentActivity() {
    private val app get() = application as WalletApp
    private val nodes: NodesModel by viewModels { viewModelFactory { initializer { app.nodesModel() } } }
    private val phone: PhoneModel by viewModels { viewModelFactory { initializer { app.phoneModel() } } }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { App(nodes, phone, app.askOwner) }
    }
}
