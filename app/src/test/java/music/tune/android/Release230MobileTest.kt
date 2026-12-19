package music.tune.android

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class Release230MobileTest {
    private val a=Track("12","A",duration=180_000L,album=Card(Kind.ALBUM,"45","Album"))
    private val b=Track("34","B",duration=200_000L)

    @Test fun rememberedReportsAreBoundToTheAccountAndEditionAndBounded() {
        val drafts=ReportDrafts()
        drafts.useAccount("a")
        val entry=ReportDrafts.Entry("00:58","Нет текста","abcd".repeat(90))
        drafts.set("a",a,entry)
        assertEquals(entry.copy(note=entry.note.take(180)),drafts.get("a",a))
        assertNull(drafts.get("b",a))
        assertNull(drafts.get("a",a.copy(album=null)))
        assertNull(drafts.get("a",a.copy(duration=200_000L)))
        repeat(12){ drafts.set("a",b.copy(id="extra$it"),entry) }
        assertNull(drafts.get("a",a))
        drafts.set("a",a,entry)
        drafts.useAccount(null)
        drafts.set("a",a,entry)
        drafts.useAccount("a")
        assertNull(drafts.get("a",a))
    }

    @Test fun previewRequiresExactEditionAndGoodCueAndWillNeverSeekBackToZero() {
        val issue=PublicIssues.Issue(1,"[T12A45]","    Момент: 02:58")
        assertTrue(issue.matches(a))
        assertFalse(issue.matches(b))
        assertFalse(issue.matches(a.copy(album=null)))
        assertEquals(PreviewSpan(178_000L,180_000L),PreviewSpan.at(a.duration,issue.moment))
        assertEquals(PreviewSpan(0L,15_000L),PreviewSpan.at(a.duration,0L))
        assertNull(PreviewSpan.at(a.duration,a.duration))
        assertNull(PreviewSpan.at(a.duration,-1))
        assertNull(PublicIssues.Issue(1,"[T12A45]","Момент: 09:61").cue)
    }

    private fun edge(vocal:Float,beat:Double=500.0)=DjEdge(null,80,.8f,-14f,180000L,
        grid=DjGrid(beat,0.0,.8),phrases=DjPhrases(0.0,25.0,FloatArray(200){.8f},
            FloatArray(200){.1f},FloatArray(200){vocal},null))

    @Test fun manualSkipProtectsVocalsAndOnlyLocksMeasuredCompatibleBeats() {
        val duet=quickDjCues(a,b,0,edge(.65f),edge(.65f))
        assertEquals(340L,duet.spanMs)
        assertEquals(0L,duet.entryMs)
        assertNull(duet.timing)
        val cue=quickDjCues(a,b,0,edge(0f),edge(0f))
        assertNotNull(cue.timing)
        assertEquals(80L,cue.holdMs(0,1f))
        assertEquals(0L,cue.holdMs(150,1f))
        assertNull(quickDjCues(a,b,0,edge(0f),edge(0f,425.0)).timing)
        assertEquals(750L,quickDjCues(a,b,0,null,null).spanMs)
    }

    @Test fun androidDropsOnlyLegacyPlayerVolumeAndLeavesWatchGainIntact() {
        val settings = mutableMapOf<String, Any>("normalize" to true, "speed" to 1.25f)
        val otherSettings = settings.toMap()
        val prefs = Proxy.newProxyInstance(javaClass.classLoader,
            arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "contains" -> settings.containsKey(args[0] as String)
                "getInt" -> settings[args[0] as String] ?: args[1]
                "edit" -> proxy
                "remove" -> proxy.also { settings.remove(args[0] as String) }
                "apply" -> null
                else -> error(method.name)
            }
        } as SharedPreferences
        val legacyKey = "player.volume.step"
        for (old in listOf(0, 1, 100, 500, 1000, 0.1f)) {
            settings[legacyKey] = old
            assertEquals(1f, AsisVolume.playbackGain(prefs), 0f)
            assertEquals(otherSettings, settings)
            assertEquals(1f, AsisVolume.playbackGain(prefs), 0f)
        }
        settings[legacyKey] = 500
        assertEquals(.125f, AsisVolume.playbackGain(prefs, watch = true), 0f)
        assertEquals(500, settings[legacyKey])
    }

    @Test fun namedSqOutputBindingsDoNotOverlapOtherAccountsOrTypes() {
        val route=requireNotNull(SqRoute.named(3," Car "))
        assertTrue(route.manual)
        assertEquals("Car",route.name)
        assertEquals(route.key("a"),SqRoute.named(3,"Car")?.key("a"))
        assertNotEquals(route.key("b"),route.key("a"))
        assertNotEquals(route.key("a"),SqRoute.named(4,"Car")?.key("a"))
        assertNull(SqRoute.named(3,"  "))
        assertNull(SqRoute.named(3,"Ca\u0000r"))
    }

    @Test fun resetDropsBothEqAndStageAttenuationWithoutExtraGain() {
        val dsp=SoundDsp(48000,2)
        val mixer=SqMixer(48000,SqMix(delay=-70,leftLevel=-10,rightLevel=-20))
        dsp.update(PcmTuning(gains=List(10){2f},preamp=.6f))
        fun sample()=floatArrayOf(.75f,-.5f).also { dsp.process(it); mixer.process(it) }
        repeat(200){sample()}
        dsp.update(PcmTuning())
        mixer.configure(SqMix())
        repeat(4096){sample()}
        assertArrayEquals(floatArrayOf(.75f,-.5f),sample(),0f)
    }

    @Test fun profileTuningDoesNotAccumulateGainOrLeakAfterDisablingEq() {
        val cache=ProfileTuning()
        val global=PcmTuning(gains=List(10){3f},preamp=.8f,reverb=.15f)
        val override=SqEqualizer(List(10){-2f},.65f)
        val combined=cache.apply(global,override)
        assertSame(combined,cache.apply(global,override))
        assertSame(global,cache.apply(global,null))
        assertEquals(.65f,combined.preamp,0f)
        assertEquals(override.gains,combined.gains)
        assertEquals(.15f,combined.reverb,0f)
        assertEquals(.1f,cache.apply(global.copy(reverb=.1f),override).reverb,0f)
        assertEquals(1f,cache.apply(global,SqEqualizer()).preamp,0f)
    }

    @Test fun fallbackPickerDoesNotMixUpVolumesOrExceedImportLimit() {
        val one=DeviceSong(1L,"external_primary","Song","<unknown>")
        val usb=one.copy(volume="usb")
        val single=DeviceSongSelection(false)
        single.select(one,true)
        single.select(usb,true)
        assertEquals(listOf(usb),single.result())
        val many=DeviceSongSelection(true)
        repeat(ImportLimits.batch){assertTrue(many.select(one.copy(id=it+1L),true))}
        assertFalse(many.select(usb,true))
        many.select(one,false)
        assertTrue(many.select(usb,true))
        assertFalse(many.contains(one))
        assertEquals(ImportLimits.batch,many.count)
    }

    @Test fun gridAlwaysKeepsItsOwnFourCellLayout() {
        for(w in listOf(70,110,220,410)) for(h in listOf(90,110,160,230)) {
            assertEquals(WidgetSize.GRID,WidgetSize.GRID.resized(w,h))
            assertTrue(WidgetSize.GRID.hasCover)
        }
    }
}
