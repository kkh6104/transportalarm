package kr.transportalarm.alarm

import kr.transportalarm.tracking.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AudioPolicyTest {
    private val connected = AudioPolicy("유선 이어폰", 40, 70, false, true)
    private val phone = connected.copy(headset = null)
    private val prefer = AlarmConfig(mode = AlarmMode.SOUND)
    private val only = prefer.copy(output = AudioOutput.ONLY)
    private val system = prefer.copy(output = AudioOutput.SYSTEM)
    private val plan = TripPlan("146", "BUS", "146", "강남", listOf(
        TripStop("출발", 37.0, 127.0, 1), TripStop("도착", 37.1, 127.1, 2)
    ), 1, only)

    @Test fun androidEightCannotVerifyMediaRoute() {
        val legacy = connected.copy(routingSupported = false)
        assertEquals(OutputTarget.VIBRATION, legacy.target(only))
        assertEquals(OutputTarget.VIBRATION, legacy.target(prefer))
        assertEquals(OutputTarget.SYSTEM, legacy.target(system))
    }
    @Test fun defaultPrefersHeadset() = assertEquals(AudioOutput.PREFER, AlarmConfig().output)
    @Test fun preferUsesHeadset() = assertEquals(OutputTarget.HEADSET, connected.target(prefer))
    @Test fun preferUsesSpeakerWithoutHeadset() = assertEquals(OutputTarget.SPEAKER, phone.target(prefer))
    @Test fun onlyNeedsHeadset() = assertEquals(OutputTarget.VIBRATION, phone.target(only))
    @Test fun onlyWithHeadset() = assertEquals(OutputTarget.HEADSET, connected.target(only))
    @Test fun missingVibratorNeverPermitsSpeaker() =
        assertEquals(OutputTarget.VIBRATION, phone.copy(canVibrate = false).target(only))
    @Test fun systemUsesAlarmStream() = assertEquals(70, connected.volume(system))
    @Test fun headsetUsesMediaStream() = assertEquals(40, connected.volume(only))
    @Test fun systemIgnoresMutedMedia() = assertEquals(OutputTarget.SYSTEM, connected.copy(mediaVolume = 0).target(system))
    @Test fun headsetIgnoresMutedAlarm() = assertEquals(OutputTarget.HEADSET, connected.copy(alarmVolume = 0).target(only))
    @Test fun mutedMediaFallsBack() = assertEquals(OutputTarget.VIBRATION, phone.copy(mediaVolume = 0).target(prefer))
    @Test fun mutedAlarmFallsBack() = assertEquals(OutputTarget.VIBRATION, connected.copy(alarmVolume = 0).target(system))
    @Test fun callOverridesEveryOutput() {
        AudioOutput.entries.forEach {
            assertEquals(OutputTarget.VIBRATION, connected.copy(inCall = true).target(prefer.copy(output = it)))
        }
    }
    @Test fun vibrateDoesNotNeedHeadset() {
        val config = only.copy(mode = AlarmMode.VIBRATE)
        assertNull(phone.fallbackReason(config))
        assertEquals(OutputTarget.VIBRATION, phone.target(config))
    }
    @Test fun restoredHeadsetNeverSwitchesToSpeaker() =
        assertEquals(OutputTarget.VIBRATION, phone.target(prefer.forPlayback(false, true)))
    @Test fun restoredFallbackSurvivesReconnect() =
        assertEquals(OutputTarget.VIBRATION, connected.target(only.forPlayback(true, true)))
    @Test fun restoredNormalPlayback() = assertEquals(prefer, prefer.forPlayback(false, false))
    @Test fun emptyRouteIsUnsafe() = assertFalse(routeMatches(2, emptyList()))
    @Test fun wrongRouteIsUnsafe() = assertFalse(routeMatches(2, listOf(1)))
    @Test fun mirroredSpeakerIsUnsafe() = assertFalse(routeMatches(2, listOf(2, 1)))
    @Test fun verifiedRoute() = assertTrue(routeMatches(2, listOf(2)))
    @Test fun outputRoundTrip() {
        AudioOutput.entries.forEach {
            val trip = plan.copy(alarm = only.copy(output = it))
            assertEquals(trip, TripPlan.fromJson(trip.toJson()))
        }
    }
    @Test fun legacyTrip() {
        val json = JSONObject(plan.toJson()).apply { remove("output") }
        assertEquals(prefer, TripPlan.fromJson(json.toString()).alarm)
    }
    @Test fun unknownOutput() = assertEquals(AudioOutput.PREFER, AudioOutput.parse("future"))
}
