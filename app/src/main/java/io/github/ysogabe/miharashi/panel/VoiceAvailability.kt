package io.github.ysogabe.miharashi.panel

import io.github.ysogabe.miharashi.panel.muse.MuseGuideKind
import io.github.ysogabe.miharashi.panel.muse.MuseStoreState
import io.github.ysogabe.miharashi.panel.muse.MuseText

data class VoiceAvailability(
    val route: VoiceRoute,
    val canStart: Boolean,
    val shouldFetchGreeting: Boolean,
    val guideTitle: String?,
    val museGuide: MuseGuideKind?,
    val runtimeKey: Pair<String, Any?>,
) {
    override fun toString(): String =
        "VoiceAvailability(route=$route, canStart=$canStart, greeting=$shouldFetchGreeting, guide=$museGuide)"

    companion object {
        fun evaluate(
            route: VoiceRoute,
            daidai: DaidaiSettings,
            museState: () -> MuseStoreState,
        ): VoiceAvailability = when (route) {
            VoiceRoute.MUSE -> when (val state = museState()) {
                is MuseStoreState.Connected -> VoiceAvailability(
                    route = VoiceRoute.MUSE,
                    canStart = true,
                    shouldFetchGreeting = false,
                    guideTitle = null,
                    museGuide = null,
                    runtimeKey = "muse" to state.pairing.pairingId,
                )
                MuseStoreState.Unregistered, is MuseStoreState.TokenRegistered -> VoiceAvailability(
                    route = VoiceRoute.MUSE,
                    canStart = false,
                    shouldFetchGreeting = false,
                    guideTitle = MuseText.GUIDE_UNREGISTERED,
                    museGuide = MuseGuideKind.UNREGISTERED,
                    runtimeKey = "muse" to "unregistered",
                )
                is MuseStoreState.Invalidated -> VoiceAvailability(
                    route = VoiceRoute.MUSE,
                    canStart = false,
                    shouldFetchGreeting = false,
                    guideTitle = if (state.within24hOfConfirm) MuseText.GUIDE_INVALIDATED_24H else MuseText.GUIDE_INVALIDATED,
                    museGuide = if (state.within24hOfConfirm) MuseGuideKind.INVALIDATED_24H else MuseGuideKind.INVALIDATED,
                    runtimeKey = "muse" to if (state.within24hOfConfirm) "invalidated_24h" else "invalidated",
                )
            }
            VoiceRoute.BRIDGE -> {
                val ok = daidai.isConfigured()
                VoiceAvailability(
                    route = VoiceRoute.BRIDGE,
                    canStart = ok,
                    shouldFetchGreeting = ok,
                    guideTitle = if (ok) null else DaidaiText.guideTitle(SetupGuide.NOT_CONFIGURED),
                    museGuide = null,
                    runtimeKey = "bridge" to (daidai.url to daidai.token),
                )
            }
            VoiceRoute.OFF -> VoiceAvailability(
                route = VoiceRoute.OFF,
                canStart = false,
                shouldFetchGreeting = false,
                guideTitle = MuseText.GUIDE_ROUTE_OFF,
                museGuide = MuseGuideKind.ROUTE_OFF,
                runtimeKey = "off" to "",
            )
        }

        fun forBridgeOnly(daidai: DaidaiSettings): VoiceAvailability =
            evaluate(VoiceRoute.BRIDGE, daidai) { MuseStoreState.Unregistered }
    }
}
