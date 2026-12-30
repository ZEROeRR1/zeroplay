package com.zeroplay.app.ui.components
import com.zeroplay.app.i18n.tr

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.zeroplay.app.ui.GITHUB_REPO_URL
import com.zeroplay.app.ui.TELEGRAM_CHANNEL_URL
import com.zeroplay.app.ui.openTelegram
import com.zeroplay.app.ui.openUrl

@Composable
fun TelegramDialog(
    context: Context,
    onDismiss: () -> Unit,
    onDontShowAgain: () -> Unit,
) {
    var dontShow by remember { mutableStateOf(false) }
    val closeFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(250L)
        runCatching { closeFocus.requestFocus() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Filled.Send,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
        },
        title = { Text(tr("Join the ZeroPlay community")) },
        text = {
            Column {
                Text(
                    tr(
                        "For any query, support, bug reports, title requests or feature " +
                            "ideas — or just to keep up with new releases — join us on " +
                            "Telegram or check GitHub."
                    )
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .padding(top = 14.dp)
                        .clickable { dontShow = !dontShow },
                ) {
                    Checkbox(checked = dontShow, onCheckedChange = { dontShow = it })
                    Text(tr("Don't show this again"))
                }
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = {
                    openTelegram(context, TELEGRAM_CHANNEL_URL)
                    if (dontShow) onDontShowAgain() else onDismiss()
                }) { Text(tr("Join Telegram")) }
                TextButton(onClick = {
                    openUrl(context, GITHUB_REPO_URL)
                    if (dontShow) onDontShowAgain() else onDismiss()
                }) {
                    Icon(
                        Icons.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp).padding(end = 4.dp),
                    )
                    Text(tr("GitHub"))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    if (dontShow) onDontShowAgain() else onDismiss()
                },
                modifier = Modifier.focusRequester(closeFocus)
            ) { Text(tr("Close")) }
        },
    )
}
