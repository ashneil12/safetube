package app.safetube.core

import java.util.concurrent.ExecutorService

/**
 * Decides, for each video, whether the child may see it. In order:
 *
 * 1. A parent's manual allow/block for this exact video always wins.
 * 2. Videos from channels the parent blocked are hidden.
 * 3. The keyword list hides matches instantly, offline.
 * 4. With no AI rules configured, everything else is allowed.
 * 5. A cached AI score for these exact rules is reused.
 * 6. Everything left is sent to the AI in batches.
 *
 * Anything that can't be decided comes back [Verdict.UNKNOWN], which the page keeps hidden.
 * This class blocks; call it off the main thread. Pass [aiPool] to check AI batches side by side.
 */
class DecisionEngine(
    private val store: VerdictStore,
    private val classifierFactory: (ProviderConfig) -> VideoClassifier? = Classifiers::create,
    private val metadata: MetadataFetcher? = YouTubeOEmbed,
    private val batchSize: Int = 12,
    private val aiPool: ExecutorService? = null,
) {
    fun decide(input: List<VideoInfo>, settings: FilterSettings, bypassCache: Boolean = false): List<Decision> {
        val all = LinkedHashMap<String, Decision>()
        decide(input, settings, bypassCache) { part -> synchronized(all) { part.forEach { all[it.id] = it } } }
        return input.distinctBy { it.id }.mapNotNull { all[it.id] }
    }

    /**
     * Checks recovery when every visible video has a local decision. The probe uses a real
     * video's metadata and the saved AI policy, but never changes local overrides or emits
     * its classification to the page. An empty/failed response cannot restore access.
     */
    fun probeAiAvailability(input: List<VideoInfo>, settings: FilterSettings): Boolean {
        val valid = input.filter { VideoInfo.isValidId(it.id) }
        val video = valid.firstOrNull { it.title.isNotBlank() } ?: valid.firstOrNull()?.let { raw ->
            try { metadata?.fetch(raw.id)?.mergeInto(raw) } catch (e: Exception) { null }
        } ?: return false
        if (video.title.isBlank()) return false
        return try {
            DecisionEngine(InMemoryVerdictStore(), classifierFactory, metadata = null)
                .decide(listOf(video), settings.copy(blockedKeywords = emptyList(), blockedChannels = emptyList()), bypassCache = true)
                .singleOrNull()?.let { it.freshAi && it.source == DecisionSource.AI } == true
        } catch (e: Exception) { false }
    }

    /**
     * Same as [decide], but hands results over as soon as they're known: everything that needs
     * no AI first, then each AI batch as it comes back. Returns once every video has been sent.
     * [emit] may be called from several threads at once when [aiPool] is set.
     */
    fun decide(input: List<VideoInfo>, settings: FilterSettings, bypassCache: Boolean = false, emit: (List<Decision>) -> Unit) {
        val videos = input.filter { VideoInfo.isValidId(it.id) }.distinctBy { it.id }
        val decisions = LinkedHashMap<String, Decision>()
        val keywords = KeywordFilter(settings.blockedKeywords)
        val channels = ChannelBlocklist(settings.blockedChannels)
        val aiOn = settings.allowedContent.isNotBlank() ||
            (settings.effectiveRules().isNotBlank() && (settings.provider.type != ProviderType.NONE || settings.fallbackProvider.type != ProviderType.NONE)) ||
            (settings.provider.type != ProviderType.NONE && !settings.provider.isAiEnabled)
        val hash = settings.aiConfigHash()
        val needAi = ArrayList<VideoInfo>()
        val needMetadata = ArrayList<VideoInfo>()
        val byId = HashMap<String, VideoInfo>()
        val hasLocalBlocklists = settings.blockedChannels.isNotEmpty() || settings.blockedKeywords.isNotEmpty()
        val canCheckThumbnail = (settings.provider.isAiEnabled && settings.provider.usesThumbnails) ||
            (settings.fallbackProvider.isAiEnabled && settings.fallbackProvider.usesThumbnails)

        // Keep input order; record hidden ones for the parent's review list.
        fun send(list: List<VideoInfo>, found: Map<String, Decision>) {
            val out = list.mapNotNull { v ->
                found[v.id]?.also { d ->
                    if (d.verdict == Verdict.BLOCK && d.source != DecisionSource.PARENT) {
                        store.recordHidden(byId[v.id] ?: v, d)
                    }
                }
            }
            if (out.isNotEmpty()) emit(out)
        }

        fun evaluateResolved(v: VideoInfo, target: MutableMap<String, Decision>) {
            byId[v.id] = v
            val channel = channels.match(v)
            if (channel != null) {
                target[v.id] = Decision(v.id, Verdict.BLOCK, DecisionSource.CHANNEL, reason = "Blocked channel: $channel")
                return
            }
            val kw = keywords.firstMatch(v.allText)
            if (kw != null) {
                target[v.id] = Decision(v.id, Verdict.BLOCK, DecisionSource.KEYWORD, reason = "Keyword: $kw")
                return
            }
            if (!aiOn) {
                target[v.id] = Decision(v.id, Verdict.ALLOW, DecisionSource.NO_RULES)
                return
            }
            if (!settings.provider.isAiEnabled && !settings.fallbackProvider.isAiEnabled) {
                target[v.id] = Decision(v.id, Verdict.UNKNOWN, DecisionSource.ERROR, reason = "AI rules require a configured checker", checkerFailed = true)
                return
            }
            val cached = if (bypassCache) null else store.cachedScore(v.id, hash)
            if (cached != null) {
                target[v.id] = fromScore(cached, settings.strictness)
                return
            }
            if (v.title.isBlank() && !canCheckThumbnail) {
                target[v.id] = Decision(v.id, Verdict.UNKNOWN, DecisionSource.ERROR, reason = "No title to check")
                return
            }
            needAi += v
        }

        // Pass 1: Resolve everything we already know locally (parent overrides, locally stored
        // metadata, channel/keyword rules, cached AI scores) BEFORE making any oEmbed network call.
        for (raw in videos) {
            val parent = store.override(raw.id)
            if (parent != null) {
                decisions[raw.id] = Decision(raw.id, parent, DecisionSource.PARENT, reason = "Set by parent")
                continue
            }
            val v = if (raw.title.isBlank()) store.cachedVideoInfo(raw.id)?.mergeInto(raw) ?: raw else raw
            if (v.title.isBlank()) {
                // Without metadata we can only decide locally if no channel/keyword blocklist is
                // active and either AI is off or we already have a cached score for this config.
                if (!hasLocalBlocklists) {
                    if (!aiOn) {
                        byId[v.id] = v
                        decisions[v.id] = Decision(v.id, Verdict.ALLOW, DecisionSource.NO_RULES)
                        continue
                    }
                    if (!bypassCache && (settings.provider.isAiEnabled || settings.fallbackProvider.isAiEnabled)) {
                        val cached = store.cachedScore(v.id, hash)
                        if (cached != null) {
                            byId[v.id] = v
                            decisions[v.id] = fromScore(cached, settings.strictness)
                            continue
                        }
                    }
                }
                needMetadata += raw
                continue
            }
            val missingChannelIdentity = (channels.hasIds && v.channelId.isBlank()) ||
                (channels.hasNames && v.channel.isBlank())
            if (raw.title.isBlank() && channels.match(v) == null && missingChannelIdentity) {
                // Cached metadata lacked the channel field needed by the active channel blocklist:
                // fetch authoritative oEmbed metadata instead of risking a blocklist bypass.
                needMetadata += v
                continue
            }
            evaluateResolved(v, decisions)
        }

        send(videos, decisions)

        // Pass 2: Fetch oEmbed titles only for genuinely unknown blank-title videos.
        if (needMetadata.isNotEmpty()) {
            val looked = lookUpTitles(needMetadata)
            val lookedDecisions = LinkedHashMap<String, Decision>()
            for (raw in needMetadata) {
                val v = looked[raw.id]?.mergeInto(raw) ?: raw
                evaluateResolved(v, lookedDecisions)
            }
            send(needMetadata, lookedDecisions)
        }

        if (needAi.isEmpty()) return

        val classifier = try { if (settings.provider.isAiEnabled) classifierFactory(settings.provider) else null } catch (e: Exception) { null }
        val batches = if (classifier is DecisionModelClassifier && settings.provider.needsBoundedDecisionState) {
            try {
                val rules = if (settings.allowedContent.isBlank()) settings.effectiveRules() else settings.hideRules()
                val onlyShow = settings.allowedContent.trim()
                classifier.requestGroups(needAi, rules, onlyShow)
            } catch (e: Exception) {
                needAi.chunked(batchSize)
            }
        } else {
            needAi.chunked(batchSize)
        }
        fun run(batch: List<VideoInfo>) = send(batch, classifyBatch(classifier, batch, settings, hash))
        if (aiPool == null || batches.size == 1) {
            batches.forEach(::run)
        } else {
            batches.map { b -> aiPool.submit { run(b) } }.forEach { it.get() }
        }
    }

    /** Titles for videos the page couldn't read, fetched side by side when there's a pool. */
    private fun lookUpTitles(videos: List<VideoInfo>): Map<String, VideoInfo> {
        val m = metadata ?: return emptyMap()
        if (videos.isEmpty()) return emptyMap()
        val fetch = { v: VideoInfo -> v.id to m.fetch(v.id) }
        val got = if (aiPool == null || videos.size == 1) videos.map(fetch)
        else videos.map { v -> aiPool.submit<Pair<String, VideoInfo?>> { fetch(v) } }.map { it.get() }
        return got.mapNotNull { (id, info) -> info?.let { id to it } }.toMap()
    }

    private fun classifyBatch(
        classifier: VideoClassifier?,
        batch: List<VideoInfo>,
        settings: FilterSettings,
        hash: String,
    ): Map<String, Decision> {
        var failure = "AI skipped this video or returned an invalid score"
        var checkerFailed = false
        fun attempt(checker: VideoClassifier?, config: ProviderConfig, videos: List<VideoInfo>): Map<String, Score> {
            val eligible = videos.filter { it.title.isNotBlank() || (config.isAiEnabled && config.usesThumbnails) }
            if (eligible.isEmpty()) {
                failure = "No title to check with this provider"
                return emptyMap()
            }
            if (checker == null) {
                checkerFailed = true
                failure = "No working smart checker"
                return emptyMap()
            }
            return try {
                checker.classify(eligible, settings)
                    .filter { it.p.isFinite() && it.p in 0.0..1.0 && eligible.any { v -> v.id == it.id } }
                    .associateBy { it.id }
            } catch (e: Exception) {
                checkerFailed = true
                failure = e.message ?: "AI error"
                emptyMap()
            }
        }
        val got = (if (settings.provider.isAiEnabled) attempt(classifier, settings.provider, batch) else emptyMap()).toMutableMap()
        val missing = batch.filter { it.id !in got }
        if (missing.isNotEmpty() && settings.fallbackProvider.isAiEnabled) {
            // The backup gets its own chance: only its result decides whether the checkers are down.
            checkerFailed = false
            val fallback = try { classifierFactory(settings.fallbackProvider) } catch (e: Exception) { null }
            got.putAll(attempt(fallback, settings.fallbackProvider, missing))
        }
        return batch.associate { v ->
            val score = got[v.id]
            v.id to if (score == null) {
                Decision(v.id, Verdict.UNKNOWN, DecisionSource.ERROR, reason = failure, checkerFailed = checkerFailed)
            } else {
                store.saveScore(score, hash, v)
                fromScore(score, settings.strictness).copy(freshAi = true)
            }
        }
    }

    private fun fromScore(s: Score, strictness: Strictness) =
        Decision(s.id, strictness.verdictFor(s.p), DecisionSource.AI, s.p, s.reason)

    private fun VideoInfo.mergeInto(page: VideoInfo) = page.copy(
        title = title.ifBlank { page.title },
        channel = page.channel.ifBlank { channel },
        channelId = page.channelId.ifBlank { channelId },
    )
}
