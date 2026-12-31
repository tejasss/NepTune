package com.opentune.ui.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.data.together.Together
import com.opentune.i18n.Tr
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text

/** Listen together, a tap from Home: what it is, or the room you're in and how many are there. */
@Composable
internal fun TogetherCard(onOpen: () -> Unit) {
    val room by Together.room.collectAsState()
    val scheme = MaterialTheme.colorScheme
    Card(onClick = onOpen, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), shape = AppShapes.large) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).background(scheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Icon(ImageVector.vectorResource(AppIcons.Groups), null, Modifier.size(24.dp), tint = scheme.onPrimaryContainer)
            }
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text("Listen together", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    room?.let(::roomLine) ?: Tr.t("Rooms with friends, in sync"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (room != null) scheme.primary else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(ImageVector.vectorResource(AppIcons.ChevronRight), null, Modifier.size(24.dp), tint = scheme.onSurfaceVariant)
        }
    }
}

/** The room you're in, in a few words: the channel's name, yours, or whose it is. */
internal fun roomLine(room: Together.Room): String = when {
    !room.channel.isNullOrBlank() -> Tr.f("In {0} · {1}", room.channel.orEmpty(), room.members.size)
    room.hosting -> Tr.f("Your room · {0} in", room.members.size)
    else -> Tr.f("In {0}'s room", room.hostName ?: Tr.t("a friend"))
}
