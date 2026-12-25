// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.logic.NodeClient
import cash.ombre.wallet.logic.SettingsFile
import cash.ombre.wallet.logic.Vault
import cash.ombre.wallet.ui.AskOwner
import cash.ombre.wallet.ui.OwnerQuestion
import java.io.File

/** Only a debug build may use regtest: [cash.ombre.wallet.core.Network.isAllowedIn]. */
val THIS_BUILD: BuildKind = if (BuildConfig.DEBUG) BuildKind.DEBUG else BuildKind.RELEASE

/** Puts the parts of the app together. The tests put others in their place. */
open class WalletApp : Application() {
    open fun nodesModel(): NodesModel {
        val file = SettingsFile(file("settings.json"), THIS_BUILD)
        return NodesModel(file, THIS_BUILD, { node, network, proxy ->
            NodeClient(proxy) { mayUseOwnNetwork }.check(node, network, THIS_BUILD)
        })
    }

    /** A vault for trying out. The wallet's own will have another file and another key. */
    open fun phoneModel(): PhoneModel = PhoneModel(Vault(file("vault-test"), AndroidKey(this, "vault-test")))

    open val askOwner: OwnerQuestion = { title, onAnswer -> AskOwner(title, onAnswer) }

    /** Android leaves this folder out of every backup, whatever the rules for backups say. */
    private fun file(name: String) = File(noBackupFilesDir, name)

    /** Since Android 17, an app needs a permission for other devices in the own network. */
    private val mayUseOwnNetwork: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
}
