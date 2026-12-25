// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cash.ombre.wallet.R

/** A screen with a title, an arrow back if there is a way back, and content that scrolls. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Page(title: String, onBack: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    if (onBack != null) IconButton(onBack) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back)) }
                },
            )
        },
    ) { bars ->
        Box(Modifier.fillMaxSize().padding(bars).imePadding(), Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

/** A title above a group of cards. */
@Composable
fun Title(text: String) = Text(
    text, Modifier.padding(top = 12.dp).semantics { heading() }, MaterialTheme.colorScheme.primary,
    style = MaterialTheme.typography.titleMedium,
)

@Composable
fun Group(content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp), content = content)
}

/** How something went: good, bad, or not known yet. The words say it, too, not only the color. */
enum class Mood { GOOD, BAD, WAITING }

@Composable
fun Remark(mood: Mood, text: String, modifier: Modifier = Modifier) = Row(
    modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    @Composable
    fun Sign(@DrawableRes icon: Int, color: Color) = Icon(painterResource(icon), null, Modifier.size(20.dp), color)
    when (mood) {
        Mood.GOOD -> Sign(R.drawable.ic_good, MaterialTheme.colorScheme.primary)
        Mood.BAD -> Sign(R.drawable.ic_bad, MaterialTheme.colorScheme.error)
        Mood.WAITING -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
    }
    Text(text, style = MaterialTheme.typography.bodyMedium)
}
