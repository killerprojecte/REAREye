package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.media.MediaMetadata
import com.hchen.superlyricapi.Receiver
import com.hchen.superlyricapi.model.Word
import com.highcapable.kavaref.KavaRef.Companion.asResolver
import com.highcapable.kavaref.KavaRef.Companion.resolve
import hk.uwu.reareye.hook.support.YLog
import hk.uwu.reareye.hook.support.hookAppContext
import hk.uwu.reareye.hook.support.hookAppInfo
import hk.uwu.reareye.hook.support.hookPrefs
import hk.uwu.reareye.hook.support.hookSystemContext
import hk.uwu.reareye.hook.support.instanceClass
import hk.uwu.reareye.hook.utils.createDexKitCacheBridge
import hk.uwu.reareye.hook.utils.resolveDexKitClassValue
import hk.uwu.reareye.hook.utils.resolveHookPackageVersionCode
import hk.uwu.reareye.lyrics.LyricParser
import hk.uwu.reareye.lyrics.SuperLyricConnection
import hk.uwu.reareye.lyrics.SuperLyricSession
import hk.uwu.reareye.lyrics.SuperLyricSnapshot
import hk.uwu.reareye.ui.config.ConfigKeys
import hk.uwu.reareye.ui.config.LyricProvider
import hk.uwu.roxyhook.PackageScope
import hk.uwu.roxyhook.RoxyHooker
import hk.uwu.roxyhook.android.lifecycle.lifecycle
import hk.uwu.roxyhook.android.lifecycle.withAppContext
import io.github.proify.lyricon.central.BridgeCentral
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.subscriber.ActivePlayerListener
import io.github.proify.lyricon.subscriber.LyriconSubscriber
import io.github.proify.lyricon.subscriber.ProviderInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.luckypray.dexkit.DexKitCacheBridge
import org.luckypray.dexkit.annotations.DexKitExperimentalApi
import org.w3c.dom.Element
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(DexKitExperimentalApi::class)
class LyriconHook : RoxyHooker() {
    private val lyricParser = LyricParser()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var songUpdate: Job? = null
    private val mainScope by lazy(LazyThreadSafetyMode.NONE) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    @Volatile
    private var latestLyricLrc: String = ""

    @Volatile
    private var lastLyricId: String? = null

    @Volatile
    private var lastLyricLrc: String = ""

    @Volatile
    private var currentProvider: ProviderInfo? = null
    private val elements: CopyOnWriteArrayList<Any> = CopyOnWriteArrayList<Any>()
    private val managedElementStates =
        Collections.synchronizedMap(WeakHashMap<Any, ManagedElementState>())

    private var lyricServicesLifecycle: AutoCloseable? = null

    @Volatile
    var monitor: LyriconSubscriber? = null

    @Volatile
    private var superLyricConnection: SuperLyricConnection? = null

    @Volatile
    private var latestSuperLyric: SuperLyricSnapshot? = null
    private val superLyricFrames = SuperLyricFrames()
    private var wordMode = 0
    @Volatile private var lyricWords: Map<Int, List<Word>> = emptyMap()

    override fun onHotReloadQuiesce() {
        check(releaseForReload()) {
            "LyriconHook failed to release reload resources"
        }
    }

    private fun freezeLyricServicesInitialization() {
        lyricServicesLifecycle?.close()
    }

    private fun releaseForReload(): Boolean {
        // Wait for in-flight registration and freeze replay before releasing either provider.
        freezeLyricServicesInitialization()
        var success = true
        monitor?.let { subscriber ->
            var subscriberSuccess = true
            runCatching { subscriber.unregister() }
                .onFailure {
                    subscriberSuccess = false
                    YLog.error("Failed to unregister Lyricon subscriber during reload", it)
                }
            runCatching { subscriber.destroy() }
                .onFailure {
                    subscriberSuccess = false
                    YLog.error("Failed to destroy Lyricon subscriber during reload", it)
                }
            if (subscriberSuccess) {
                monitor = null
            } else {
                success = false
            }
        }

        if (!unregisterSuperLyric()) success = false
        latestSuperLyric = null

        val jobsToCancel = ArrayList<Job>()
        scope.coroutineContext[Job]?.let { jobsToCancel += it }
        scope.cancel()
        mainScope.coroutineContext[Job]?.let { jobsToCancel += it }
        mainScope.cancel()

        val elementsToClean = synchronized(managedElementStates) {
            managedElementStates.keys.toList()
        }
        var tickerCleanupSucceeded = true
        elementsToClean.forEach { element ->
            managedElementStates[element]?.stopAodFrames(element)
            if (!unregisterPreTicker(element)) tickerCleanupSucceeded = false
        }
        if (!tickerCleanupSucceeded) success = false

        synchronized(managedElementStates) {
            managedElementStates.values.forEach { state ->
                state.managedProgressJob?.let { job ->
                    job.cancel()
                    jobsToCancel += job
                }
            }
        }
        val cancellationBarrierSucceeded = awaitCancellationBarrier(jobsToCancel)
        if (!cancellationBarrierSucceeded) success = false

        synchronized(managedElementStates) {
            if (cancellationBarrierSucceeded) {
                managedElementStates.values.forEach { state ->
                    state.managedProgressJob = null
                }
            }
            if (tickerCleanupSucceeded && cancellationBarrierSucceeded) {
                managedElementStates.clear()
            }
        }
        if (tickerCleanupSucceeded && cancellationBarrierSucceeded) elements.clear()
        latestLyricLrc = ""
        lastLyricId = null
        lastLyricLrc = ""
        currentProvider = null
        return success
    }

    private fun awaitCancellationBarrier(jobs: List<Job>): Boolean {
        val distinctJobs = jobs.distinct()
        if (distinctJobs.isEmpty()) return true
        return runCatching {
            runBlocking {
                withTimeoutOrNull(CANCELLATION_BARRIER_TIMEOUT_MS.milliseconds) {
                    distinctJobs.joinAll()
                    true
                } ?: false
            }
        }.onFailure {
            YLog.error("Lyricon cancellation barrier failed", it)
        }.getOrDefault(false).also { completed ->
            if (!completed) {
                YLog.error(
                    "Lyricon cancellation barrier timed out: jobs=${distinctJobs.size} " +
                            "timeoutMs=$CANCELLATION_BARRIER_TIMEOUT_MS"
                )
            }
        }
    }

    override fun PackageScope.onHook() {
        loadApp("com.android.systemui") {
            this.lifecycle {
                onCreate {
                    val context = hookAppContext ?: this.context
                    if (LyricProvider.fromValue(
                            hookPrefs.getInt(
                                ConfigKeys.LYRIC_PROVIDER,
                                ConfigKeys.LYRIC_PROVIDER_DEFAULT
                            )
                        ) == LyricProvider.LYRICON
                    ) {
                        if (!(isPackageInstalled(
                                context,
                                TARGET_LYRICON_PACKAGE
                            ) || isPackageInstalled(context, LYRICON_CORE_PACKAGE))
                        ) {
                            YLog.info("Lyricon is not found, starting bundled central")
                            BridgeCentral.initialize(context)
                            BridgeCentral.sendBootCompleted()
                        } else {
                            YLog.info("Lyricon is found, skip to start central")
                        }
                    }
                }
            }
        }

        loadApp("com.xiaomi.subscreencenter") {
            wordMode = hookPrefs.getInt(ConfigKeys.LYRIC_WORD_MODE, 0)
            val animateAod = hookPrefs.getBoolean(ConfigKeys.LYRIC_AOD_ANIMATION, false)
            if (wordMode in 1..2) {
                val text = "com.miui.maml.elements.TextScreenElement".toClass()
                val renderer = WordLyricRenderer(text, dynamic = wordMode == 2, animateAod = animateAod)
                text.resolve().firstMethod {
                    name = "doRender"
                    parameters(Canvas::class.java)
                }.hook {
                    before {
                        val element = instance ?: return@before
                        if (!renderer.isCurrentLine(element)) return@before
                        val state = managedElementStates[renderer.musicControl(element)] ?: return@before
                        val words = state.currentWords ?: return@before
                        if (renderer.draw(element, args(0).cast<Canvas>(), words)) resultNull()
                    }
                }
            }

            "com.miui.maml.elements.FunctionElement".toClass().resolve().firstConstructor {
                parameters(Element::class.java, "com.miui.maml.ScreenElementRoot".toClass())
            }.hook {
                before {
                    val function = args(0).cast<Element>() ?: return@before
                    if (animateAod) enableAodLyricTransitions(function)
                    ImmersiveLyricApps.extend(function) {
                        hookPrefs.getStringSet(ConfigKeys.LYRIC_EXTRA_APPS)
                    }
                }
            }

            // The existing helper waits for cold onCreate and replays ready attach on reload.
            lyricServicesLifecycle = runtime.manage(
                this.withAppContext {
                    val context = this
                    val provider = LyricProvider.fromValue(
                        hookPrefs.getInt(
                            ConfigKeys.LYRIC_PROVIDER,
                            ConfigKeys.LYRIC_PROVIDER_DEFAULT
                        )
                    )
                    YLog.info("Starting rear-screen lyric provider: $provider")
                    when (provider) {
                        LyricProvider.LYRICON -> {
                            val listener = createLyricListener()
                            val lyriconMonitor =
                                io.github.proify.lyricon.subscriber.LyriconFactory.createSubscriber(
                                    context
                                )
                            lyriconMonitor.subscribeActivePlayer(listener)
                            lyriconMonitor.register()
                            monitor = lyriconMonitor
                            YLog.info("Registered lyricon player monitor")
                        }

                        LyricProvider.SUPER_LYRIC -> registerSuperLyric()
                    }
                }
            )
            runtime.manage(this.lifecycle {
                onTerminate {
                    freezeLyricServicesInitialization()
                    monitor?.also {
                        it.unregister()
                        it.destroy()
                    }
                    unregisterSuperLyric()
                    latestSuperLyric = null
                    YLog.debug("Terminated music lyric services")
                }
            })

            val versionCode = resolveHookPackageVersionCode(
                hookSystemContext,
                hookAppInfo.packageName,
                hookAppInfo.sourceDir,
            )
            val bridge = runtime.manage(
                createDexKitCacheBridge(
                    packageName = hookAppInfo.packageName,
                    packageVersionCode = versionCode,
                    sourceDir = hookAppInfo.sourceDir,
                    dataDir = hookAppInfo.dataDir,
                )
            )
            val progressUpdateClz =
                resolveMusicControlScreenElementProgressUpdateRunnableClassName(bridge)

            val clz = "com.miui.maml.elements.MusicControlScreenElement".toClass()
            val ref = clz.resolve()
            if (animateAod) {
                val frames = AodLyricFrames(clz)
                ref.firstMethod { name = "tick"; parameters(Long::class.java) }.hook {
                    after {
                        val element = instance ?: return@after
                        val state = stateOf(element)
                        val active = frames.needed(element, state.currentWords)
                        if (active && state.aodFrames == null) {
                            frames.start(element)
                            state.aodFrames = frames
                        } else if (!active && state.aodFrames != null) {
                            state.stopAodFrames(element)
                        }
                    }
                }
                listOf("pause", "finish").forEach { methodName ->
                    ref.firstMethod { name = methodName }.hook {
                        before { instance?.let { managedElementStates[it]?.stopAodFrames(it) } }
                    }
                }
            }
            ref.constructor().build().hook {
                after {
                    val element = instance ?: return@after
                    elements.addIfAbsent(element)
                    replaySuperLyric(element)
                    if (latestLyricLrc.isNotEmpty()) {
                        elements.forEach {
                            updateLyric(it, latestLyricLrc)
                        }
                    }
                }
            }

            ref.firstMethod {
                name = "resetLyric"
            }.hook {
                replaceUnit {
                    val element = instance!!
                    val state = stateOf(element)
                    if (state.superLyricSession != null || state.tempLyricLine != null) return@replaceUnit
                    val mediaId = element.readField<MediaMetadata>("mMetadata")?.description?.mediaId
                    if (state.tempLrc != null && !mediaId.isNullOrBlank() && state.oldMediaId == mediaId) return@replaceUnit
                    clearManagedLyricState(element)
                    callOriginal()
                }
            }

            val handleLyric = ref.optional(silent = true).firstMethodOrNull {
                name = "handleLyric"
                parameters(MediaMetadata::class.java)
                returnType = Boolean::class.java
            } ?: ref.firstMethod {
                name = "handleLyric"
                parameters(MediaMetadata::class.java, Boolean::class.java)
            }
            val reportsLyricChange = handleLyric.self.returnType == Boolean::class.java
            handleLyric.hook {
                before {
                    val element = instance!!
                    if (stateOf(element).superLyricSession != null || isManagedFullLyric(element)) {
                        // New hosts use the return value to decide whether to redraw.
                        result = if (reportsLyricChange) false else null
                    }
                }
            }

            ref.firstMethod {
                name = "updateLyricVar"
                parameters(Long::class.java)
            }.hook {
                replaceUnit {
                    if (stateOf(instance!!).superLyricSession != null) return@replaceUnit
                    if (!isManagedFullLyric(instance!!)) {
                        callOriginal(*args)
                        return@replaceUnit
                    }
                    queueLyricFrame(instance!!, args(0).cast<Long>() ?: 0L)
                }
            }

            ref.firstMethod {
                name = "startProgressUpdate"
                parameters(Boolean::class.java, Long::class.java)
            }.hook {
                replaceUnit {
                    if (!isManagedFullLyric(instance!!)) {
                        callOriginal(*args)
                        return@replaceUnit
                    }
                    val isPlaying = args(0).boolean()
                    if (isPlaying) {
                        ensurePreTickerRegistered(instance!!)
                        queueCurrentLyricSnapshot(instance!!)
                    }
                    scheduleManagedProgressTick(
                        element = instance!!,
                        isPlaying = isPlaying,
                        delayMs = args(1).cast<Long>() ?: 0L
                    )
                }
            }

            val seClz = "com.miui.maml.elements.ScreenElement".toClass().resolve()
            seClz.firstMethod {
                name = "show"
                parameters(Boolean::class.java)
            }.hook {
                after {
                    if (instanceClass == clz) {
                        val element = instance!!
                        if (args(0).boolean()) {
                            elements.addIfAbsent(element)
                            replaySuperLyric(element)
                        } else {
                            YLog.debug("Release music control instance: $element")
                            managedElementStates[element]?.stopAodFrames(element)
                            clearManagedLyricState(element)
                            elements.remove(element)
                            removeStateOf(element)
                        }
                    }
                }
            }


            progressUpdateClz.toClass().resolve().firstMethod {
                name = "run"
            }.hook {
                replaceUnit {
                    val element = instance!!.readFieldValue("this$0") ?: run {
                        callOriginal()
                        return@replaceUnit
                    }
                    if (!isManagedFullLyric(element)) {
                        callOriginal()
                        return@replaceUnit
                    }
                    runManagedProgressTick(element)
                }
            }

            val musicControlListenerClz =
                "com.miui.maml.elements.MusicControlScreenElement$1".toClass().resolve()
            listOf("onClientChange", "onSessionDestroyed").forEach { methodName ->
                musicControlListenerClz.firstMethod { name = methodName }.hook {
                    before {
                        val element = instance!!.asResolver().firstField {
                            name = "this$0"
                        }.get() ?: return@before
                        releaseTrackLyrics(element)
                    }
                }
            }
            musicControlListenerClz.firstMethod {
                name = "onClientMetadataUpdate"
                returnType = Void.TYPE
                parameters(MediaMetadata::class.java)
            }.hook {
                before {
                    val metadata = args(0).cast<MediaMetadata?>()
                    val i = instance!!.asResolver().firstField {
                        name = "this$0"
                    }.get() ?: return@before
                    elements.addIfAbsent(i)
                    val previousMetadata = i.readField<MediaMetadata>("mMetadata")
                    if (metadata == null || (previousMetadata != null && !isSameTrack(previousMetadata, metadata))) {
                        releaseTrackLyrics(i)
                    }
                    val moreDebug = hookPrefs.getBoolean(ConfigKeys.MORE_DEBUG, false)
                    val removeNativeLyric =
                        hookPrefs.getBoolean(ConfigKeys.HOOK_REMOVE_NATIVE_LYRIC_SUPPORT, false)
                    val skipTitleOnlyUpdate =
                        hookPrefs.getBoolean(
                            ConfigKeys.HOOK_SKIP_UNCHANGED_MEDIA_TITLE_UPDATE,
                            false
                        )
                    if (!removeNativeLyric && !skipTitleOnlyUpdate) return@before
                    val metadataForUpdate = if (
                        removeNativeLyric && metadata != null
                    ) {
                        val builder = MediaMetadata.Builder(metadata)
                        if (moreDebug) {
                            YLog.debug("Native lyric [0]: ${metadata.getString(XIAOMI_LYRIC_METADATA)}")
                            YLog.debug(
                                "Native lyric [1]: ${
                                    metadata.getString(
                                        XIAOMI_LYRIC_DESCRIPTION_METADATA
                                    )
                                }"
                            )
                        }
                        builder.putString(XIAOMI_LYRIC_METADATA, null)
                        builder.putString(XIAOMI_LYRIC_DESCRIPTION_METADATA, null)
                        if (moreDebug) {
                            YLog.debug("Force removed native lyric data")
                        }
                        builder.build()
                    } else {
                        metadata
                    }
                    if (skipTitleOnlyUpdate) {
                        if (shouldSkipTitleOnlyMetadataUpdate(
                                previousMetadata,
                                metadataForUpdate
                            )
                        ) {
                            if (moreDebug) {
                                YLog.debug("Skip metadata update: mediaId unchanged and only title changed")
                            }
                            resultNull()
                            return@before
                        }
                    }
                    // Let RoxyHook continue the call chain; callOriginal bypasses other hooks.
                    args(0).set(metadataForUpdate)
                }
                after {
                    if (hasThrowable) return@after
                    val metadata = args(0).cast<MediaMetadata?>()
                    val i = instance!!.asResolver().firstField {
                        name = "this$0"
                    }.get() ?: return@after
                    mainScope.launch {
                        if (metadata != null && i.readFieldValue("mMetadata") === metadata &&
                            stateOf(i).superLyricSession == null
                        ) {
                            checkLyricState(metadata, i)
                        }
                    }
                }
            }
        }
    }

    private fun unregisterSuperLyric(): Boolean {
        val connection = superLyricConnection ?: return true
        return runCatching { connection.unregister() }
            .onFailure { YLog.error("Failed to unregister SuperLyric receiver", it) }
            .getOrDefault(false)
            .also { if (it) superLyricConnection = null }
    }

    private fun PackageScope.registerSuperLyric() {
        if (superLyricConnection != null) return
        lateinit var connection: SuperLyricConnection
        connection = SuperLyricConnection(
            onLyric = { snapshot ->
                mainScope.launch {
                    // register() can call back synchronously; queued callbacks must not survive cleanup.
                    if (superLyricConnection !== connection || !connection.isActive) return@launch
                    latestSuperLyric = snapshot
                    if (hookPrefs.getBoolean(ConfigKeys.MORE_DEBUG, false)) {
                        YLog.debug("SuperLyric callback: elements=${elements.size}, hasText=${!snapshot.text.isNullOrBlank()}")
                    }
                    elements.forEach { element -> applySuperLyric(element, snapshot) }
                }
            },
            onStop = { stopped ->
                mainScope.launch {
                    if (superLyricConnection !== connection || !connection.isActive) return@launch
                    if (latestSuperLyric?.session?.acceptsStop(stopped) == true) {
                        latestSuperLyric = null
                    }
                    elements.forEach { element ->
                        if (stateOf(element).superLyricSession?.acceptsStop(stopped) == true) {
                            releaseTrackLyrics(element)
                        }
                    }
                }
            },
        )
        // Assign before register(), because an initial FULL callback can be delivered before it returns.
        superLyricConnection = connection
        val result = runCatching { connection.register() }
            .onFailure { YLog.error("Failed to register SuperLyric receiver", it) }
            .getOrDefault(Receiver.RegisterResult.SERVICE_UNAVAILABLE)
        if (result == Receiver.RegisterResult.OK) {
            YLog.info("Registered SuperLyric listener")
        } else {
            unregisterSuperLyric()
            latestSuperLyric = null
            YLog.warn("SuperLyric registration failed: $result")
        }
    }

    private fun PackageScope.replaySuperLyric(element: Any) {
        mainScope.launch {
            // show(false) can detach the element before this queued replay runs.
            if (superLyricConnection?.isActive == true && elements.contains(element)) {
                latestSuperLyric?.let { snapshot -> applySuperLyric(element, snapshot) }
            }
        }
    }

    private fun PackageScope.applySuperLyric(element: Any, snapshot: SuperLyricSnapshot) {
        if (!elements.contains(element)) return
        runCatching {
            val mode = hookPrefs.getInt(
                ConfigKeys.SUPER_LYRIC_DISPLAY_MODE,
                ConfigKeys.SUPER_LYRIC_DISPLAY_MODE_DEFAULT,
            )
            val frame = superLyricFrames.render(snapshot, LyricParser.DisplayMode.shouldShowTranslation(mode))
            val state = stateOf(element)
            if (state.superLyricSession != snapshot.session) {
                clearManagedLyricState(element)
                state.tempLrc = null
                state.tempLyricLine = null
                element.asResolver().firstField { name = "mLyric" }.set(null)
                state.superLyricSession = snapshot.session
                // New session: allow the new track's title/artist to be written.
                state.appliedTitle = null
                state.appliedArtist = null
            }
            state.currentWords = snapshot.words.takeIf { wordMode != 0 && it.isNotEmpty() }
            publishDirectFrame(element, frame)
            publishSuperLyricTitle(element, snapshot)
            if (hookPrefs.getBoolean(ConfigKeys.MORE_DEBUG, false)) {
                YLog.debug("onSuperLyric ${snapshot.session}: index=${frame.index}, rows=${snapshot.rows.size}")
            }
        }.onFailure { YLog.error(it) }
    }

    private fun PackageScope.checkLyricState(metadata: MediaMetadata?, instance: Any) {
        val moreDebug = hookPrefs.getBoolean(ConfigKeys.MORE_DEBUG, false)
        val iRef = instance!!.asResolver()
        val mLyric = iRef.firstField { name = "mLyric" }.get()
        val state = stateOf(instance!!)
        val lrc = state.tempLrc
        if (mLyric == null) {
            if (lrc != null || latestLyricLrc.isNotEmpty()) {
                if (moreDebug) {
                    YLog.debug("onUpdateLrc $mLyric ${lrc == null} ${latestLyricLrc.isEmpty()}")
                }
                updateLyric(instance, lrc ?: latestLyricLrc)
                return
            }
            val currentId = metadata?.description?.mediaId
            if (currentId != null && currentId == lastLyricId) {
                val lastLrc = lastLyricLrc
                if (moreDebug) {
                    YLog.debug("onUseLastLrc $lastLrc")
                }
                updateLyric(instance, lastLrc)
            }
            val line = state.tempLyricLine
            val mLyricCurrentVar =
                iRef.firstField { name = "mLyricCurrentVar" }.get() ?: return
            val currentLyric =
                mLyricCurrentVar.asResolver().firstMethod { name = "get" }.invoke()
            if (line != null && currentLyric == null) {
                if (moreDebug) {
                    YLog.debug("onUpdateLine $line")
                }
                updateFallbackLine(instance, line)
            }
        }
    }

    private fun PackageScope.shouldSkipTitleOnlyMetadataUpdate(
        previousMetadata: MediaMetadata?,
        nextMetadata: MediaMetadata?
    ): Boolean {
        if (previousMetadata == null || nextMetadata == null) {
            return false
        }
        val previousToken = buildMetadataCompareToken(previousMetadata)
        val nextToken = buildMetadataCompareToken(nextMetadata)
        if (previousToken.mediaId.isNullOrEmpty() || previousToken.mediaId != nextToken.mediaId) {
            return false
        }
        if (previousToken.title == nextToken.title) {
            return false
        }
        return true
    }

    private fun PackageScope.buildMetadataCompareToken(metadata: MediaMetadata): MetadataCompareToken {
        return MetadataCompareToken(
            mediaId = metadata.description.mediaId,
            title = resolveTrackTitle(metadata)
        )
    }

    private fun PackageScope.resolveTrackTitle(metadata: MediaMetadata): String? {
        val customTitle = metadata.getString(METADATA_CUSTOM_TITLE).normalizedMetadataText()
        return if (customTitle.isNullOrEmpty()) {
            metadata.getString(METADATA_TITLE).normalizedMetadataText()
        } else {
            customTitle
        }
    }

    private fun String?.normalizedMetadataText(): String? {
        return this?.trim()
    }

    private fun PackageScope.isPackageInstalled(context: Context, pkg: String): Boolean {
        return runCatching {
            val pm = context.packageManager
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        }.isSuccess
    }

    private fun PackageScope.createLyricListener(): ActivePlayerListener {
        return object : ActivePlayerListener {
            override fun onActiveProviderChanged(providerInfo: ProviderInfo?) {
                currentProvider = providerInfo
                if (hookPrefs.getBoolean(ConfigKeys.MORE_DEBUG, false)) {
                    YLog.debug("onProviderChanged $currentProvider")
                }
            }

            override fun onSongChanged(song: Song?) {
                mainScope.launch {
                    songUpdate?.cancel()
                    if (song == null) {
                        latestLyricLrc = ""
                        lastLyricLrc = ""
                        lyricWords = emptyMap()
                        lastLyricId = null
                        elements.forEach { releaseTrackLyrics(it) }
                        return@launch
                    }
                    songUpdate = scope.launch {
                        runCatching {
                            val timings = if (wordMode in 1..2) mutableMapOf<Int, List<Word>>() else null
                            val lrc = lyricParser.toLrc(
                                song = song,
                                wordTimings = timings,
                                displayMode = hookPrefs.getInt(
                                    ConfigKeys.LYRIC_DISPLAY_MODE,
                                    ConfigKeys.LYRIC_DISPLAY_MODE_DEFAULT,
                                ),
                                showArtistBeforeFirstLine = hookPrefs.getBoolean(
                                    ConfigKeys.LYRIC_SHOW_ARTIST_BEFORE_FIRST_LINE,
                                    false,
                                ),
                            )
                            val normalized = normalizeForMiuiParser(lrc)
                            withContext(Dispatchers.Main.immediate) {
                                lastLyricId = song.id
                                lastLyricLrc = normalized
                                lyricWords = timings.orEmpty()
                                latestLyricLrc = if (elements.isEmpty()) normalized else ""
                                if (isTitleFromProviderEnabled()) {
                                    elements.forEach {
                                        publishProviderTitle(it, song.name, song.artist)
                                    }
                                }
                                elements.forEach { updateLyric(it, normalized) }
                                delay(2.seconds)
                                elements.forEach { updateLyric(it, normalized, force = false, checkId = true) }
                            }
                        }.onFailure {
                            if (it !is kotlinx.coroutines.CancellationException) YLog.error(it)
                        }
                    }
                }
            }

            override fun onPlaybackStateChanged(isPlaying: Boolean) = Unit

            override fun onPositionChanged(position: Long) = Unit

            override fun onSeekTo(position: Long) {
                mainScope.launch {
                    elements.forEach { element ->
                        if (isManagedFullLyric(element)) queueLyricFrame(element, position)
                    }
                }
            }

            override fun onReceiveText(text: String?) {
                mainScope.launch {
                    runCatching {
                        if (hookPrefs.getBoolean(ConfigKeys.MORE_DEBUG, false)) {
                            YLog.debug("onSendText $text")
                        }
                        val mode = hookPrefs.getInt(
                            ConfigKeys.SUPER_LYRIC_DISPLAY_MODE,
                            ConfigKeys.SUPER_LYRIC_DISPLAY_MODE_DEFAULT
                        )
                        if (text != null) {
                            val originalLines = text.split("\n")
                            val lyric = when {
                                LyricParser.DisplayMode.shouldShowTranslation(mode) -> {
                                    if (originalLines.size > 1) {
                                        originalLines[1]
                                    } else {
                                        text
                                    }
                                }

                                else -> {
                                    originalLines[0]
                                }
                            }
                            updateFallbackLyric(lyric)
                        }
                    }.onFailure {
                        YLog.error(it)
                    }
                }
            }

            override fun onDisplayTranslationChanged(isDisplayTranslation: Boolean) = Unit

            override fun onDisplayRomaChanged(isDisplayRoma: Boolean) = Unit
        }
    }

    private fun PackageScope.isSameTrack(
        previous: MediaMetadata,
        next: MediaMetadata
    ): Boolean {
        val previousId = previous.description.mediaId
        val nextId = next.description.mediaId
        if (!previousId.isNullOrEmpty() && !nextId.isNullOrEmpty()) {
            return previousId == nextId
        }
        return resolveTrackTitle(previous) == resolveTrackTitle(next) &&
                previous.getString(MediaMetadata.METADATA_KEY_ARTIST) == next.getString(
            MediaMetadata.METADATA_KEY_ARTIST
        ) &&
                previous.getString(MediaMetadata.METADATA_KEY_ALBUM) == next.getString(MediaMetadata.METADATA_KEY_ALBUM)
    }

    private fun PackageScope.releaseTrackLyrics(element: Any) {
        val state = stateOf(element)
        if (state.superLyricSession == null && state.tempLrc == null && state.tempLyricLine == null) return
        clearManagedLyricState(element)
        val ref = element.asResolver()
        if (state.tempLrc != null) ref.firstField { name = "mLyric" }.set(null)
        ref.firstField { name = "mLastRawLyric" }.set(null)
        // Only a matching provider STOP clears the global replay snapshot.
        state.superLyricSession = null
        state.tempLrc = null
        state.tempLyricLine = null
        state.oldMediaId = null
        state.appliedTitle = null
        state.appliedArtist = null
        publishDirectFrame(element, LyricFrame())
    }

    private fun PackageScope.updateFallbackLyric(text: String) {
        elements.forEach { element ->
            updateFallbackLine(element, text)
        }
    }

    private fun PackageScope.updateFallbackLine(element: Any, text: String) {
        if (element.readFieldValue("mLyric") != null) return
        clearManagedLyricState(element)
        stateOf(element).tempLyricLine = text
        // Single-line providers have no timed neighbours. Clear any previous track's window.
        publishDirectFrame(element, LyricFrame(current = text))
    }

    private fun PackageScope.updateLyric(
        element: Any,
        lrc: String,
        force: Boolean = true,
        checkId: Boolean = false
    ) {
        val moreDebug = hookPrefs.getBoolean(ConfigKeys.MORE_DEBUG, false)
        if (moreDebug) {
            YLog.debug("handle instance: $element")
        }
        val ref = element.asResolver()
        val mLyric = ref.firstField { name = "mLyric" }
        val metadata = ref.firstField { name = "mMetadata" }.get<MediaMetadata>()
        if (!force && mLyric.get() != null) {
            if (moreDebug) {
                YLog.debug("Skip to update, in non-force mode")
            }
            return
        }
        if (checkId && (lastLyricId.isNullOrBlank() || metadata?.description?.mediaId != lastLyricId)) return
        val parserClz = runCatching {
            "com.miui.maml.elements.MusicLyricParser".toClass().resolve()
        }.getOrNull() ?: "com.miui.maml.music.MusicLyricParser".toClass().resolve()
        val nLyric = parserClz.firstMethod {
            name = "parseLyric"
            parameters(String::class.java)
        }.invoke(lrc)
        if (moreDebug) YLog.debug("parsed $nLyric")
        if (nLyric != null) {
            clearManagedLyricState(element)
            nLyric.asResolver().firstMethod { name = "decorate" }.invoke()
            mLyric.set(nLyric)
            ref.firstMethod { name = "updateLyric" }.invoke(nLyric)
            if (moreDebug) {
                YLog.debug("Force Update Lyric")
            }
            val state = stateOf(element)
            state.oldMediaId = metadata?.description?.mediaId
            state.tempLyricLine = null
            state.tempLrc = lrc
            if (isTakeOverBuiltinLyricHandlingEnabled()) {
                state.managedFullLyric = true
                ensurePreTickerRegistered(element)
                queueCurrentLyricSnapshot(element)
                if (element.readField<Boolean>("mPlaying") == true) {
                    scheduleManagedProgressTick(element, true, MIN_PROGRESS_INTERVAL_MS)
                }
            }
        } else {
            releaseTrackLyrics(element)
        }
    }

    private fun PackageScope.runManagedProgressTick(element: Any) {
        if (!isManagedFullLyric(element)) return
        val isPlaying = element.readField<Boolean>("mPlaying") == true
        if (!isPlaying) return
        val metadata = element.readField<MediaMetadata>("mMetadata")
        if (metadata == null) {
            scheduleManagedProgressTick(element, true, MIN_PROGRESS_INTERVAL_MS)
            return
        }
        val duration = metadata.getLong(DURATION_METADATA)
        val musicController = element.readFieldValue("mMusicController")
        if (musicController == null) {
            scheduleManagedProgressTick(element, true, MIN_PROGRESS_INTERVAL_MS)
            return
        }
        val position = musicController.invokeMethod("getPosition") as? Long
        if (position == null || duration <= 0 || position < 0) {
            scheduleManagedProgressTick(element, true, MIN_PROGRESS_INTERVAL_MS)
            return
        }

        setIndexedVariable(
            element.readFieldValue("mDurationVar"),
            duration.toDouble()
        )
        setIndexedVariable(
            element.readFieldValue("mPositionVar"),
            position.toDouble()
        )

        val offset = lyricOffset(element)
        queueLyricFrame(element, position, offset)
        val interval = (element.asResolver().optional(silent = true).firstMethodOrNull {
            name = "getProgressInterval"
        }?.invoke() as? Long ?: element.readFieldOrNull<Int>("mUpdateProgressInterval")?.toLong()
            ?: element.readFieldOrNull<Int>("mProgressInterval")?.toLong() ?: MIN_PROGRESS_INTERVAL_MS)
            .coerceAtLeast(MIN_PROGRESS_INTERVAL_MS)
        val delay = stateOf(element).timeline?.nextDelay(position, offset, interval) ?: interval
        scheduleManagedProgressTick(element, true, delay)
    }

    private fun PackageScope.scheduleManagedProgressTick(
        element: Any,
        isPlaying: Boolean,
        delayMs: Long
    ) {
        cancelManagedProgressJob(element)
        if (!isPlaying) return
        // Always suspend before scheduling the next job, including an immediate host refresh.
        val job = mainScope.launch {
            delay(delayMs.coerceAtLeast(1L).milliseconds)
            runManagedProgressTick(element)
        }
        stateOf(element).managedProgressJob = job
    }

    private fun lyricOffset(element: Any): Long =
        element.asResolver().optional(silent = true).firstMethodOrNull {
            name = "getLyricOffset"
        }?.invoke() as? Long ?: 0L

    private fun PackageScope.queueLyricFrame(element: Any, position: Long, offset: Long = lyricOffset(element)) {
        val lyric = element.readFieldValue("mLyric") ?: return
        val state = stateOf(element)
        val previous: LyricFrame?
        val frame: LyricFrame
        synchronized(state) {
            if (!state.managedFullLyric) return
            if (state.cachedLyric !== lyric) {
                val times = lyric.invokeMethod("getTimeArr") as? IntArray ?: return
                @Suppress("UNCHECKED_CAST")
                val lines = lyric.invokeMethod("getStringArr") as? List<CharSequence> ?: return
                state.timeline = ManagedLyricTimeline(times, lines)
                state.cachedLyric = lyric
                state.lastFrame = null
            }
            frame = state.timeline?.frameAt(position, offset) ?: return
            previous = state.lastFrame
            if (frame == (state.pendingSnapshot ?: state.lastFrame)) return
            state.pendingSnapshot = frame
        }
        requestLyricUpdate(element, frame, previous)
    }

    private fun PackageScope.publishDirectFrame(element: Any, frame: LyricFrame) {
        val state = stateOf(element)
        publishFrame(element, frame)
        requestLyricUpdate(element, frame, state.lastFrame)
        state.lastFrame = frame
    }

    /**
     * SuperLyric 的 Lyric 自带 title/artist（发布端校验 title 非空），优先于系统 MediaMetadata。
     * 只在值变化时才写界面变量，进度回调不会反复触碰 mTitleVar。
     */
    private fun PackageScope.publishSuperLyricTitle(element: Any, snapshot: SuperLyricSnapshot) {
        if (!isTitleFromProviderEnabled()) return
        publishProviderTitle(element, snapshot.title, snapshot.artist)
    }

    /**
     * 从当前歌词提供器取到的标题/歌手写入 mTitleVar/mArtistVar，覆盖被蓝牙歌词污染的 MediaMetadata。
     * 只在值变化时写，进度回调不会反复触碰界面变量。
     */
    private fun PackageScope.publishProviderTitle(element: Any, rawTitle: String?, rawArtist: String?) {
        val title = rawTitle?.takeIf { it.isNotBlank() } ?: return
        val artist = rawArtist?.takeIf { it.isNotBlank() }
        val state = stateOf(element)
        val titleChanged = state.appliedTitle != title
        val artistChanged = artist != null && state.appliedArtist != artist
        if (!titleChanged && !artistChanged) return
        if (titleChanged) {
            val target = state.titleVar ?: element.readFieldOrNull<Any>("mTitleVar")
                ?.also { state.titleVar = it }
            target?.let { setIndexedVariable(it, title) }
            state.appliedTitle = title
        }
        if (artistChanged) {
            val target = state.artistVar ?: element.readFieldOrNull<Any>("mArtistVar")
                ?.also { state.artistVar = it }
            target?.let { setIndexedVariable(it, artist) }
            state.appliedArtist = artist
        }
        val root = state.rootForUpdate ?: (element.readSuperFieldValue("mRoot") ?: element)
            .also { state.rootForUpdate = it }
        root.asResolver().firstMethod { name = "requestUpdate"; superclass() }.invoke()
    }

    private fun PackageScope.isTitleFromProviderEnabled(): Boolean {
        return hookPrefs.getBoolean(ConfigKeys.HOOK_TITLE_FROM_LYRIC_PROVIDER, false)
    }

    private fun PackageScope.applyPendingLyricSnapshot(element: Any) {
        val state = stateOf(element)
        synchronized(state) {
            val frame = state.pendingSnapshot ?: return
            state.pendingSnapshot = null
            if (frame.index != state.lastFrame?.index) state.currentWords = lyricWords[frame.index]
            publishFrame(element, frame, includeText = frame.index != state.lastFrame?.index)
            state.lastFrame = frame
        }
    }

    private fun PackageScope.publishFrame(element: Any, frame: LyricFrame, includeText: Boolean = true) {
        frame.publish(includeText) { field, value ->
            val variable = when (field) {
                "mLyricProgressVar" -> element.readFieldOrNull<Any>(field)
                    ?: element.readFieldOrNull<Any>("mLyricCurrentLineProgressVar")
                "mLyricNextNextVar", "mLyricLineIndexVar", "mLyricPrevVar" -> element.readFieldOrNull<Any>(field)
                else -> element.readFieldValue(field)
            }
            setIndexedVariable(variable, value)
        }
    }

    private fun PackageScope.isManagedFullLyric(element: Any): Boolean {
        val state = stateOf(element)
        if (!isTakeOverBuiltinLyricHandlingEnabled()) {
            if (state.managedFullLyric) {
                clearManagedLyricState(element)
            }
            return false
        }
        return state.managedFullLyric
    }

    private fun PackageScope.isTakeOverBuiltinLyricHandlingEnabled(): Boolean {
        return hookPrefs.getBoolean(ConfigKeys.HOOK_TAKE_OVER_BUILTIN_LYRIC_HANDLING, true)
    }

    private fun PackageScope.clearManagedLyricState(element: Any) {
        cancelManagedProgressJob(element)
        val state = stateOf(element)
        synchronized(state) {
            state.managedFullLyric = false
            state.cachedLyric = null
            state.timeline = null
            state.lastFrame = null
            state.currentWords = null
            state.pendingSnapshot = null
        }
        unregisterPreTicker(element)
    }

    private fun PackageScope.cancelManagedProgressJob(element: Any) {
        val state = stateOf(element)
        state.managedProgressJob?.cancel()
        state.managedProgressJob = null
    }

    private fun PackageScope.setIndexedVariable(target: Any?, value: Any?) {
        if (target == null) return
        val ref = target.asResolver()
        when (value) {
            is Number -> ref.firstMethod {
                name = "set"
                parameters(Double::class.javaPrimitiveType!!)
            }.invoke(value.toDouble())

            else -> ref.firstMethod {
                name = "set"
                parameters(Any::class.java)
            }.invoke(value)
        }
    }

    private fun stateOf(element: Any): ManagedElementState {
        return synchronized(managedElementStates) {
            managedElementStates.getOrPut(element) { ManagedElementState() }
        }
    }

    private fun PackageScope.ensurePreTickerRegistered(element: Any) {
        val state = stateOf(element)
        if (state.preTicker != null) return
        val root = element.readSuperFieldValue("mRoot") ?: return
        val tickerClass = "com.miui.maml.elements.ITicker".toClass()
        val weakElement = WeakReference(element)
        var proxyInstance: Any? = null
        proxyInstance = Proxy.newProxyInstance(
            tickerClass.classLoader,
            arrayOf(tickerClass)
        ) { _, method, args ->
            when (method.name) {
                "tick" -> {
                    weakElement.get()?.let { applyPendingLyricSnapshot(it) }
                    null
                }

                "hashCode" -> System.identityHashCode(proxyInstance)
                "equals" -> proxyInstance === args?.firstOrNull()
                "toString" -> "REAREyePreTicker($proxyInstance)"
                else -> null
            }
        }
        root.asResolver().firstMethod {
            name = "addPreTicker"
            parameters(tickerClass)
        }.invoke(proxyInstance)
        state.preTicker = proxyInstance
    }

    private fun unregisterPreTicker(element: Any): Boolean {
        val state = stateOf(element)
        val ticker = state.preTicker ?: return true
        val root = element.readSuperFieldValue("mRoot") ?: run {
            YLog.error("Failed to remove Lyricon pre-ticker: root is unavailable")
            return false
        }
        val removed = runCatching {
            root.asResolver().firstMethod {
                name = "removePreTicker"
                parameters(
                    Class.forName(
                        "com.miui.maml.elements.ITicker",
                        false,
                        root.javaClass.classLoader
                    )
                )
            }.invoke(ticker)
            true
        }.onFailure {
            YLog.error("Failed to remove Lyricon pre-ticker during reload", it)
        }.getOrDefault(false)
        if (removed) state.preTicker = null
        return removed
    }

    private fun PackageScope.queueCurrentLyricSnapshot(element: Any) {
        val controller = element.readFieldValue("mMusicController") ?: return
        val position = controller.invokeMethod("getPosition") as? Long ?: return
        if (position >= 0) queueLyricFrame(element, position)
    }

    private inline fun <reified T> Any.readField(name: String): T? {
        return asResolver().firstField { this.name = name }.get<T>()
    }

    private inline fun <reified T> Any.readFieldOrNull(name: String): T? {
        return asResolver().optional(silent = true).firstFieldOrNull { this.name = name }?.get<T>()
    }

    private fun PackageScope.removeStateOf(element: Any) {
        synchronized(managedElementStates) {
            managedElementStates.remove(element)
        }
    }

    private fun Any.readFieldValue(name: String): Any? {
        return asResolver().firstField { this.name = name }.get()
    }

    private fun Any.invokeMethod(name: String, vararg args: Any?): Any? {
        return asResolver().firstMethod { this.name = name }.invoke(*args)
    }

    private fun PackageScope.normalizeForMiuiParser(rawLrc: String): String {
        if (rawLrc.isEmpty()) return rawLrc
        return rawLrc
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("\n", "\r\n")
    }

    private data class MetadataCompareToken(
        val mediaId: String?,
        val title: String?
    )

    private class ManagedElementState {
        @Volatile var currentWords: List<Word>? = null
        var aodFrames: AodLyricFrames? = null
        var tempLrc: String? = null
        var tempLyricLine: String? = null
        var oldMediaId: String? = null
        var managedFullLyric = false
        var cachedLyric: Any? = null
        var timeline: ManagedLyricTimeline? = null
        var lastFrame: LyricFrame? = null
        var managedProgressJob: Job? = null
        var pendingSnapshot: LyricFrame? = null
        var preTicker: Any? = null
        var superLyricSession: SuperLyricSession? = null
        /** SuperLyric title/artist 已写入时的值，用于判重，避免进度回调重复触碰界面变量。 */
        var appliedTitle: String? = null
        var appliedArtist: String? = null
        /** 缓存 mTitleVar/mArtistVar 的字段引用，避免每次切歌重新反射查找。 */
        var titleVar: Any? = null
        var artistVar: Any? = null
        /** 缓存 mRoot.requestUpdate 的调用目标，避免每次切歌重新反射查找。 */
        var rootForUpdate: Any? = null

        fun stopAodFrames(element: Any) {
            aodFrames?.stop(element)
            aodFrames = null
        }
    }

    private fun PackageScope.resolveMusicControlScreenElementProgressUpdateRunnableClassName(
        bridge: DexKitCacheBridge.RecyclableBridge,
    ): String {
        return resolveDexKitClassValue(
            bridge = bridge,
            cacheKey = LYRICON_PROGRESS_UPDATE_CACHE_KEY,
        ) {
            findClass {
                searchPackages("com.miui.maml.elements")
                matcher {
                    usingStrings(
                        "android.media.metadata.DURATION",
                    )
                }
            }.let {
                val r = {
                    it.forEach { d ->
                        YLog.debug("Found ${d.name}")
                    }
                    null
                }
                it.singleOrNull { data -> data.name.matches("com.miui.maml.elements.MusicControlScreenElement\\$\\d+".toRegex()) }
                    ?: r()
            }
        } ?: error("DexKit failed to resolve $LYRICON_PROGRESS_UPDATE_CACHE_KEY")
    }

    private companion object {
        private const val CANCELLATION_BARRIER_TIMEOUT_MS = 1500L
        private const val LYRICON_PROGRESS_UPDATE_CACHE_KEY =
            "LYRICON_PROGRESS_UPDATE_RUNNABLE_CLASS"
        private const val TARGET_LYRICON_PACKAGE = "io.github.proify.lyricon"
        private const val LYRICON_CORE_PACKAGE = "io.github.proify.lyricon.core"
        private const val METADATA_CUSTOM_TITLE = "android.media.metadata.CUSTOM_FIELD_TITLE"
        private const val METADATA_TITLE = "android.media.metadata.TITLE"
        private const val XIAOMI_LYRIC_METADATA = "android.media.metadata.LYRIC"
        private const val XIAOMI_LYRIC_DESCRIPTION_METADATA =
            "android.media.metadata.DISPLAY_DESCRIPTION"
        private const val DURATION_METADATA = "android.media.metadata.DURATION"
        private const val MIN_PROGRESS_INTERVAL_MS = 100L
    }
}

private fun Any.readSuperFieldValue(name: String): Any? = asResolver().firstField {
    this.name = name
    superclass()
}.get()

internal fun requestLyricUpdate(element: Any, frame: LyricFrame, previous: LyricFrame?) {
    // Only the root sets mShouldUpdate. At 0 FPS, forceUpdate alone skips the pre-ticker.
    val windowChanged = previous == null || frame.index != previous.index ||
        frame.current != previous.current || frame.previous != previous.previous ||
        frame.next != previous.next || frame.nextNext != previous.nextNext
    val target = if (windowChanged) element.readSuperFieldValue("mRoot") ?: return else element
    target.asResolver().firstMethod { name = "requestUpdate"; superclass() }.invoke()
}
