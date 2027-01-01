package com.opentune.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import com.opentune.data.Pills
import com.opentune.data.releases.NewReleases
import com.opentune.i18n.Tr
import com.opentune.push.FriendPush
import com.opentune.push.UpdatePush
import com.opentune.ui.components.ToggleRow
import com.opentune.ui.theme.AppIcons
import kotlinx.coroutines.launch

/** [FriendPush] on or off, asking Android's leave to notify first. */
@Composable
internal fun FriendAlertRow() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val on by FriendPush.on.collectAsState()
    var busy by remember { mutableStateOf(false) }
    fun choose(want: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (!want) FriendPush.turnOff()
                else when (FriendPush.turnOn(context.applicationContext)) {
                    FriendPush.Result.ON -> Pills.done(Tr.t("You'll be notified about friends"), context)
                    FriendPush.Result.NO_GOOGLE -> Pills.error(Tr.t("Couldn't turn it on. It needs Google Play services and a connection."), context)
                    FriendPush.Result.NO_SERVER -> Pills.error(Tr.t("Couldn't reach NepTune's server. Check your connection and try again."), context)
                }
                // Word of new versions goes with this one until it's been set itself.
                UpdatePush.visit(context)
            } finally {
                busy = false
            }
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { yes ->
        if (yes) choose(true) else Pills.info(Tr.t("Allow notifications for NepTune in your phone's settings first"), context)
    }
    ToggleRow(
        "Notify me about friends", on, { want -> if (want && !NewReleases.canNotify(context)) ask.launch(android.Manifest.permission.POST_NOTIFICATIONS) else choose(want) },
        summary = "When someone adds you, asks for your card or sends theirs",
        icon = ImageVector.vectorResource(AppIcons.Notifications),
    )
}
