package app.pi.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.piClickable
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * The `@` mention list: the files fd offered for the token being typed.
 */
@Composable
fun MentionPalette(
    candidates: List<PiFileMentions.Item>,
    onPick: (PiFileMentions.Item) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .piSurface(
                depth = PiDepth.Floating,
                shape = PiShapes.card,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                borderColor = PiTheme.palette.borderMuted.copy(alpha = 0.60f),
            ),
    ) {
        LazyColumn(
            modifier = Modifier
                .heightIn(max = 260.dp)
                .padding(vertical = 4.dp),
        ) {
            itemsIndexed(candidates, key = { idx, it -> "$idx:${it.value}" }, contentType = { _, _ -> "mention_row" }) { _, item ->
                MentionPaletteRow(
                    item = item,
                    onClick = { onPick(item) },
                )
            }
        }
    }
}

@Composable
private fun MentionPaletteRow(item: PiFileMentions.Item, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .piClickable(
                role = Role.Button,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onClick,
            )
            .padding(horizontal = PiSpacing.pageHorizontal, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                item.label,
                style = PiTheme.text.mono.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            item.description?.let { description ->
                Text(
                    description,
                    style = PiTheme.text.meta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
        }
    }
}
