package moe.antimony.hoshi.features.audiobookshelf

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.antimony.hoshi.di.ApplicationScope

/** Badges the list's minified item can't give. */
internal data class AbsItemBadges(val hasSrt: Boolean, val hasPlayableAudio: Boolean) {
    constructor(item: AbsItemDetail) : this(AbsEligibility.of(item))
    private constructor(eligibility: AbsEligibility) : this(eligibility.srt.available != null, eligibility.audio.available != null)
}

/** Reads [AbsItemBadges] in batches, two at a time, and keeps them for the app session. Main thread only. */
@Singleton
internal class AbsItemDetailsStore @Inject constructor(
    private val auth: AbsAuthRepository,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    private val _badges = MutableStateFlow<Map<String, AbsItemBadges>>(emptyMap())
    val badges: StateFlow<Map<String, AbsItemBadges>> = _badges.asStateFlow()

    /** Queued ids and ids on their way. Removing one makes a late answer for it worthless. */
    private val pending = mutableMapOf<String, Any>()
    private val queue = ArrayDeque<String>()
    private val running = mutableSetOf<Job>()

    fun request(ids: List<String>) {
        ids.forEach { id ->
            if (id !in _badges.value && id !in pending) {
                pending[id] = Queued
                queue += id
            }
        }
        pump()
    }

    fun clear() {
        running.toList().forEach(Job::cancel)
        running.clear()
        pending.clear()
        queue.clear()
        _badges.value = emptyMap()
    }

    fun invalidate(id: String) {
        pending -= id
        _badges.update { it - id }
    }

    fun record(item: AbsItemDetail) {
        pending -= item.id
        _badges.update { it + (item.id to AbsItemBadges(item)) }
    }

    private fun pump() {
        while (running.size < MaxConcurrent) {
            val ids = buildList {
                while (size < BatchSize && queue.isNotEmpty()) queue.removeFirst().let { if (pending[it] === Queued) add(it) }
            }
            if (ids.isEmpty()) return
            val ticket = Any()
            ids.forEach { pending[it] = ticket }
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                val found = fetch(ids, 0)
                val current = ids.filter { pending[it] === ticket }
                pending -= current.toSet()
                _badges.update { it + found.filterKeys(current::contains) }
                running -= job
                pump()
            }
            running += job
            job.start()
        }
    }

    /** A failure only means no badges. One forbidden item fails its whole batch, so that is split. */
    private suspend fun fetch(ids: List<String>, depth: Int): Map<String, AbsItemBadges> = try {
        auth.client().batchItems(ids).associate { it.id to AbsItemBadges(it) }
    } catch (error: AbsException) {
        if (error is AbsException.Http && error.code == 403 && ids.size > 1 && depth < MaxSplitDepth) {
            ids.chunked((ids.size + 1) / 2).fold(emptyMap()) { found, half -> found + fetch(half, depth + 1) }
        } else {
            emptyMap()
        }
    }

    private companion object {
        val Queued = Any()
        const val BatchSize = 50
        const val MaxConcurrent = 2
        const val MaxSplitDepth = 3
    }
}
