package com.example.fishmacro

import kotlin.math.max

/**
 * ROI 픽셀(ARGB)에서 트랙 / 알약 / 물고기를 찾는다.
 *
 * 색 기준(Config)은 게임 화면에 맞게 조절해야 한다.
 *  - 알약  : 밝고 채도가 낮은(흰색 계열) 세로 줄무늬가 가장 넓게 이어진 구간
 *  - 물고기: 채도가 높은(색이 있는) 픽셀이 모인 구간
 *  - 트랙  : 어두운 픽셀 + 위 둘이 이어진 가장 긴 구간
 */
object Detector {

    object Config {
        @Volatile var darkLuma = 70
        @Volatile var lightLuma = 190
        @Volatile var lightMaxSat = 0.30f
        @Volatile var accentMinSat = 0.45f
        @Volatile var accentMinLuma = 90

        /** 한 열에서 해당 색 픽셀이 차지해야 하는 세로 비율 */
        @Volatile var pillRowFrac = 0.55f
        @Volatile var fishRowFrac = 0.25f
        @Volatile var trackRowFrac = 0.50f

        /** 알약으로 인정할 최소 폭 (ROI 폭 대비) */
        @Volatile var minPillWidthFrac = 0.04f

        /** 구간 사이의 작은 틈을 메우는 폭(px) */
        @Volatile var maxGap = 3
    }

    fun detect(px: IntArray, w: Int, h: Int): BarState? {
        if (w < 40 || h < 4 || px.size < w * h) return null
        val c = Config

        val dark = IntArray(w)
        val light = IntArray(w)
        val accent = IntArray(w)

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val p = px[row + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val mx = max(r, max(g, b))
                val mn = minOf(r, minOf(g, b))
                val luma = (r * 299 + g * 587 + b * 114) / 1000
                val sat = if (mx == 0) 0f else (mx - mn).toFloat() / mx
                when {
                    luma <= c.darkLuma -> dark[x]++
                    luma >= c.lightLuma && sat <= c.lightMaxSat -> light[x]++
                    sat >= c.accentMinSat && luma >= c.accentMinLuma -> accent[x]++
                }
            }
        }

        // 알약
        val pillMin = max(1, (h * c.pillRowFrac).toInt())
        val pillRuns = runs(BooleanArray(w) { light[it] >= pillMin }, c.maxGap)
        val pill = pillRuns.maxByOrNull { it.last - it.first } ?: return null
        if (pill.last - pill.first + 1 < w * c.minPillWidthFrac) return null

        // 물고기
        val fishMin = max(1, (h * c.fishRowFrac).toInt())
        val fishRuns = runs(BooleanArray(w) { accent[it] >= fishMin }, c.maxGap)
        val fish = fishRuns.maxByOrNull { r ->
            var s = 0
            for (x in r) s += accent[x]
            s
        } ?: return null
        var sw = 0L
        var sx = 0L
        for (x in fish) {
            sw += accent[x]
            sx += accent[x].toLong() * x
        }
        if (sw == 0L) return null
        val fishX = (sx / sw).toInt()

        // 트랙
        val trackMin = max(1, (h * c.trackRowFrac).toInt())
        val trackRuns = runs(
            BooleanArray(w) { dark[it] + light[it] + accent[it] >= trackMin },
            c.maxGap * 3,
        )
        val pc = (pill.first + pill.last) / 2
        val track = trackRuns.firstOrNull { pc in it }
            ?: trackRuns.maxByOrNull { it.last - it.first }
        val tl = track?.first ?: 0
        val tr = track?.last ?: (w - 1)

        return BarState(tl, tr, pill.first, pill.last, fishX, h / 2, h)
    }

    /** true가 이어진 구간들. maxGap 이하의 틈은 같은 구간으로 본다. */
    private fun runs(f: BooleanArray, maxGap: Int): List<IntRange> {
        val out = ArrayList<IntRange>()
        var start = -1
        var last = -1
        for (x in f.indices) {
            if (f[x]) {
                if (start < 0) start = x
                last = x
            } else if (start >= 0 && x - last > maxGap) {
                out.add(start..last)
                start = -1
            }
        }
        if (start >= 0) out.add(start..last)
        return out
    }
}
