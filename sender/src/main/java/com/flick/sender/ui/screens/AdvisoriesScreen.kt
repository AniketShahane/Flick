package com.flick.sender.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.flick.sender.R
import com.flick.sender.ui.components.AdvisoryCard
import com.flick.sender.ui.components.AdvisoryTone
import com.flick.sender.ui.theme.FlickIcons
import com.flick.sender.ui.theme.FlickText

/**
 * S11 — advisories. Tinted, actionable cards; casting is never blocked.
 *
 * A column body rather than a surface of its own: the settings destination that hosts it
 * owns the scroll, the heading and the clearance the floating chrome needs. It was a
 * bottom sheet until Settings became a nav peer, and nothing summons it as one any more.
 *
 * Each card carries its fix and nothing else, and none is drawn unless its condition holds:
 * on a seat the user can walk onto at any time, a card or banner that reports nothing wrong
 * is one more thing to read on the way to the setting they came for.
 */
@Composable
internal fun Advisories(
    batteryExempt: Boolean,
    notificationsGranted: Boolean,
    tvLibraryEnabled: Boolean,
    onOpenWifiSettings: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
) {
    val signal = rememberSignalInfo()
    // `on24GHz` and not `!healthy`: an unknown band must not raise a band advisory.
    val showBand = signal.on24GHz
    val showBattery = !batteryExempt
    val showNotifications = !notificationsGranted
    // Nothing at all rather than an empty column, so the screen's spacing closes up over it.
    if (!showBand && !showBattery && !showNotifications) return

    Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
        if (showBand) {
            AdvisoryCard(
                icon = FlickIcons.Wifi,
                title = stringResource(R.string.advisory_band_title),
                titleStyle = FlickText.titleSmall,
                body = stringResource(R.string.advisory_band_body),
                tone = AdvisoryTone.CAUTION,
                primaryLabel = stringResource(R.string.advisory_band_primary),
                onPrimary = onOpenWifiSettings,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // The one battery ask on this screen. The TV library needs the same exemption for the
        // TV to wake Flick, so while it is on, this card names that too rather than the library
        // asking a second time.
        if (showBattery) {
            AdvisoryCard(
                icon = FlickIcons.Battery,
                title = stringResource(R.string.advisory_battery_title),
                titleStyle = FlickText.titleSmall,
                body = stringResource(
                    if (tvLibraryEnabled) R.string.advisory_battery_body_tv else R.string.advisory_battery_body,
                ),
                tone = AdvisoryTone.INFO,
                primaryLabel = stringResource(R.string.advisory_battery_primary),
                onPrimary = onRequestBatteryExemption,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // INFO and not CAUTION: the band card sets the precedent that only a cast-threatening
        // fact takes the caution fill, and a denied notification costs the lock-screen
        // controls and nothing else. The second sentence of the body exists to say exactly that.
        if (showNotifications) {
            AdvisoryCard(
                icon = FlickIcons.Warning,
                title = stringResource(R.string.advisory_notifications_title),
                titleStyle = FlickText.titleSmall,
                body = stringResource(R.string.advisory_notifications_body),
                tone = AdvisoryTone.INFO,
                primaryLabel = stringResource(R.string.advisory_notifications_action),
                onPrimary = onOpenNotificationSettings,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
