package io.github.ysogabe.miharashi.panel

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class VoiceRouteTest {

    private fun context(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun parseDefaultsNullToMuseAndUnknownToOff() {
        assertEquals(VoiceRoute.MUSE, VoiceRoute.parse(null))
        assertEquals(VoiceRoute.MUSE, VoiceRoute.parse("muse"))
        assertEquals(VoiceRoute.BRIDGE, VoiceRoute.parse("bridge"))
        assertEquals(VoiceRoute.OFF, VoiceRoute.parse("off"))
        assertEquals(VoiceRoute.OFF, VoiceRoute.parse(""))
        assertEquals(VoiceRoute.OFF, VoiceRoute.parse("auto"))
        assertEquals(VoiceRoute.OFF, VoiceRoute.parse("MUSE"))
    }

    @Test
    fun settingsDefaultsToMuseAndFailsClosedOnCorruptType() {
        val ctx = context()
        val prefs = ctx.getSharedPreferences("panel", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val settings = Settings(ctx)
        assertEquals(VoiceRoute.MUSE, settings.voiceRoute)

        settings.setVoiceRoute(VoiceRoute.BRIDGE)
        assertEquals(VoiceRoute.BRIDGE, settings.voiceRoute)

        settings.setVoiceRoute(VoiceRoute.OFF)
        assertEquals(VoiceRoute.OFF, settings.voiceRoute)

        prefs.edit().putString("voice_route", "unknown").commit()
        assertEquals(VoiceRoute.OFF, settings.voiceRoute)

        prefs.edit().putInt("voice_route", 123).commit()
        assertEquals(VoiceRoute.OFF, settings.voiceRoute)
    }

    @Test
    fun panelSettingsSavePreservesAndUpdatesVoiceRoute() {
        val ctx = context()
        val settings = Settings(ctx)
        val daidai = DaidaiSettings(url = "http://bridge.example:8800", token = "daidai-token-0123456789")
        val initial = PanelSettings(
            url = "http://panel.example:8790",
            token = "panel-token-0123456789",
            sleepMinutes = 5,
            autoBrightness = true,
            darkOff = true,
            darkLux = 1f,
            daidai = daidai,
            voiceRoute = VoiceRoute.BRIDGE,
        )
        settings.save(initial)
        assertEquals(VoiceRoute.BRIDGE, settings.load().voiceRoute)

        // 6-arg save preserves existing voiceRoute
        settings.save("http://panel.example:8790", "panel-token-0123456789", 10, false, true, 2f)
        assertEquals(VoiceRoute.BRIDGE, settings.load().voiceRoute)
        assertEquals(10, settings.load().sleepMinutes)
        assertFalse(settings.load().autoBrightness)

        // Updating via PanelSettings updates voiceRoute
        settings.save(initial.copy(voiceRoute = VoiceRoute.OFF))
        assertEquals(VoiceRoute.OFF, settings.voiceRoute)
    }
}
