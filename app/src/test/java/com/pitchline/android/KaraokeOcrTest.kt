package com.pitchline.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class KaraokeOcrTest {
    @Test fun parsesFullWidthJapaneseFieldsAndASeparateNumericLine() {
        val draft = parseKaraokeOcr("""
            ＤＡＭ　精密採点Ａｉ
            曲名：テスト曲
            採点日　２０２６年１２月７日
            総合点
            ９３．１２５ 点
            全国平均 ８６．２１２点
            音程正確率 ９０％
            安定性 82
            ロングトーン 8
        """.trimIndent())
        assertEquals(KaraokeService.DAM, draft.service)
        assertEquals("テスト曲", draft.song)
        assertEquals("2026-12-07", draft.date)
        assertEquals("93.125", draft.total)
        assertEquals("86.212", draft.metrics[KaraokeMetric.AVERAGE])
        assertEquals("90%", draft.metrics[KaraokeMetric.PITCH])
        assertEquals("8", draft.metrics[KaraokeMetric.SUSTAIN])
    }

    @Test fun doesNotTreatMultipleUnlabelledScoresOrAnAverageAsTheTotal() {
        val draft = parseKaraokeOcr("JOYSOUND 分析採点AI+\n全国平均 88.000点\n93.000 点\n98.000 点")
        assertEquals(KaraokeService.JOYSOUND, draft.service)
        assertEquals("分析採点AI+", draft.mode)
        assertNull(draft.total)
        assertFalse(parseKaraokeOcr("61 / 98\n曲の歌詞").hasValues)
    }
}
