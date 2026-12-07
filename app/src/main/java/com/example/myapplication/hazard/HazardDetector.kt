package com.example.myapplication.hazard

import android.util.Log
import com.example.myapplication.detection.Detection
import kotlin.math.abs

/**
 * One hazard in a frame.
 * secondsToReach: estimated time until it reaches the user (a close object counts as 0.5 s).
 * tier 1 = imminent, must be warned now; tier 2 = approaching, there is still time.
 */
data class Hazard(
    val detection: Detection,
    val reason: Reason,
    val secondsToReach: Float,
    val tier: Int
) {
    enum class Reason { CLOSE, APPROACHING }
    val label: String get() = detection.label
}

/**
 * flagged   = all hazards in this frame (drawn in red).
 * toAnnounce = at most 2 hazards to warn about now, in speaking order (empty if nothing new).
 * sentence  = the warning to speak for toAnnounce, or null.
 */
class HazardResult(
    val flagged: List<Detection>,
    val toAnnounce: List<Hazard>,
    val sentence: String?
) {
    val topTier: Int get() = toAnnounce.firstOrNull()?.tier ?: 99
}

/**
 * Decides which detections are dangerous and in which order to warn about them (FR-07).
 *
 * Tiered approach ("warning deadline"):
 *  - Tier 1, imminent: close, or will reach the user in under 2.5 s (1.5 s to speak + 1 s to react).
 *    These must be said now, so the one arriving soonest goes first; if two arrive within 0.5 s of
 *    each other, the more dangerous kind goes first.
 *  - Tier 2, approaching: will reach the user in 2.5 to 5 s. There is still time, so the more
 *    dangerous kind goes first, then the one arriving sooner.
 *  - Anything else is not a hazard and is left to the normal announcements.
 *
 * Until depth estimation is added, bounding-box height stands in for distance: a tall box means a
 * close object, and a box that grows quickly means the object is getting closer.
 */
class HazardDetector {

    // How bad a collision would be. Only these labels can be hazards.
    private val severity = mapOf(
        "car" to 10, "bus" to 10, "truck" to 10, "motorcycle" to 10,
        "bicycle" to 5,
        "person" to 3, "dog" to 3, "cat" to 2,
        "chair" to 1, "bench" to 1, "couch" to 1, "dining table" to 1,
        "potted plant" to 1, "suitcase" to 1
    )

    private val closeHeight = 0.55f       // box taller than 55% of the frame = close
    private val closeSeconds = 0.5f       // a close object counts as arriving in 0.5 s
    private val mustWarnSeconds = 2.5f    // tier 1 below this (1.5 s speech + 1 s reaction)
    private val approachSeconds = 5f      // tier 2 below this
    private val sameLevelGap = 0.5f       // arrival times closer than this count as "the same"
    private val minHeightToTrack = 0.15f  // ignore growth of very small (far) boxes
    private val minGrowthPerSec = 0.05f   // box must grow by at least 5% of the frame per second
    private val windowMs = 1_000L         // look at the last 1 second of box sizes
    private val minWindowMs = 400L        // need at least 0.4 s of history to judge growth
    private val confirmFrames = 2         // condition must hold this many frames in a row...
    private val confirmFramesUnsure = 3   // ...or this many if the detection is unsure
    private val unsureScore = 0.6f
    private val cooldownMs = 3_000L       // don't repeat a warning for the same label within 3 s

    private class Track {
        val samples = ArrayDeque<Pair<Long, Float>>()   // (time, box height)
        var hits = 0                                     // frames in a row that looked dangerous
        var lastSeen = 0L
    }

    private val tracks = mutableMapOf<String, Track>()
    private val lastWarned = mutableMapOf<String, Pair<Long, Int>>()   // label -> (time, tier)

    private fun sev(h: Hazard) = severity[h.label] ?: 1

    /** In the user's path = box centre in the middle third of the view (same zones as the audio). */
    private fun inPath(d: Detection): Boolean {
        val cx = (d.box.left + d.box.right) / 2
        return cx >= 0.33f && cx <= 0.66f
    }

    fun check(results: List<Detection>, now: Long = System.currentTimeMillis()): HazardResult {
        // For each hazard class in the path, keep its biggest (closest) box
        val nearest = results
            .filter { it.label in severity && inPath(it) }
            .groupBy { it.label }
            .mapValues { (_, list) -> list.maxByOrNull { it.box.height() }!! }

        val found = mutableListOf<Hazard>()
        for ((label, d) in nearest) {
            val t = tracks.getOrPut(label) { Track() }
            t.lastSeen = now
            t.samples.addLast(now to d.box.height())
            while (now - t.samples.first().first > windowMs) t.samples.removeFirst()

            val height = t.samples.takeLast(3).map { it.second }.average().toFloat()   // smooth jitter
            val reach = secondsToReach(t, height, now)

            val hazard = when {
                height >= closeHeight -> Hazard(d, Hazard.Reason.CLOSE, closeSeconds, 1)
                reach != null && reach < mustWarnSeconds -> Hazard(d, Hazard.Reason.APPROACHING, reach, 1)
                reach != null && reach < approachSeconds -> Hazard(d, Hazard.Reason.APPROACHING, reach, 2)
                else -> null
            }
            if (hazard == null) { t.hits = 0; continue }
            t.hits++
            val needed = if (d.score < unsureScore) confirmFramesUnsure else confirmFrames
            if (t.hits >= needed) found.add(hazard)
        }

        // Forget labels that left the path; reset the counter of those not seen this frame
        tracks.entries.removeAll { now - it.value.lastSeen > windowMs }
        for ((label, t) in tracks) if (label !in nearest) t.hits = 0

        // Speaking order, then keep those not in cooldown, at most 2 in one sentence
        val toAnnounce = order(found).filter { canWarn(it, now) }.take(2)
        val sentence = if (toAnnounce.isEmpty()) null else sentenceFor(toAnnounce)
        return HazardResult(found.map { it.detection }, toAnnounce, sentence)
    }

    /** Call this only when the warning was actually spoken, so a skipped warning is not lost. */
    fun markWarned(result: HazardResult, now: Long = System.currentTimeMillis()) {
        for (h in result.toAnnounce) {
            lastWarned[h.label] = now to h.tier
            Log.d("SVA_HAZARD", "tier %d %s %s reach=%.1fs severity=%d".format(
                h.tier, h.reason, h.label, h.secondsToReach, sev(h)))
        }
        Log.d("SVA_HAZARD", "said: ${result.sentence}")
    }

    /** Cooldown per label, but a hazard that becomes more urgent (tier 2 -> 1) is warned again at once. */
    private fun canWarn(h: Hazard, now: Long): Boolean {
        val last = lastWarned[h.label] ?: return true
        return now - last.first > cooldownMs || h.tier < last.second
    }

    private fun sameLevel(a: Hazard, b: Hazard) =
        a.tier == b.tier && abs(a.secondsToReach - b.secondsToReach) < sameLevelGap

    /** Tier 1 first (soonest first, ties by severity), then tier 2 (severity first, then soonest). */
    private fun order(list: List<Hazard>): List<Hazard> {
        val t1 = list.filter { it.tier == 1 }.sortedBy { it.secondsToReach }.toMutableList()
        if (t1.size >= 2 && sameLevel(t1[0], t1[1]) && sev(t1[1]) > sev(t1[0])) {
            val x = t1[0]; t1[0] = t1[1]; t1[1] = x
        }
        val t2 = list.filter { it.tier == 2 }
            .sortedWith(compareByDescending<Hazard> { sev(it) }.thenBy { it.secondsToReach })
        return t1 + t2
    }

    /**
     * Builds a warning that makes the order clear:
     *  "Stop! chair right in front, car further ahead"
     *  "Warning! dog very near, car further ahead"
     *  "Warning! car very near, dog also near"        (same level: more dangerous kind first)
     *  "Caution, car approaching, dog is nearer"      (tier 2: more dangerous kind said first)
     */
    private fun sentenceFor(hs: List<Hazard>): String {
        val a = hs[0]
        val first = when {
            a.reason == Hazard.Reason.CLOSE -> "Stop! ${a.label} right in front"
            a.tier == 1 -> "Warning! ${a.label} very near"
            else -> "Caution, ${a.label} approaching"
        }
        if (hs.size == 1) return first
        val b = hs[1]
        val second = when {
            sameLevel(a, b) -> "${b.label} also ${if (b.tier == 1) "near" else "approaching"}"
            b.secondsToReach > a.secondsToReach -> "${b.label} further ahead"
            else -> "${b.label} is nearer"
        }
        return "$first, $second"
    }

    /**
     * Time to reach the user = box height / how fast the height grows (time to collision).
     * Returns null when the box is too small, has too little history, or is not growing.
     */
    private fun secondsToReach(t: Track, height: Float, now: Long): Float? {
        if (height < minHeightToTrack) return null
        val oldest = t.samples.first()
        val dt = (now - oldest.first) / 1000f
        if (dt * 1000 < minWindowMs) return null
        val growthPerSec = (height - oldest.second) / dt
        if (growthPerSec < minGrowthPerSec) return null
        return (height / growthPerSec).coerceAtLeast(0.3f)
    }
}