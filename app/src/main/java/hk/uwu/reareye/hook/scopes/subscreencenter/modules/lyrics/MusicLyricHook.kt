package hk.uwu.reareye.hook.scopes.subscreencenter.modules.lyrics

import android.graphics.Canvas
import android.media.MediaMetadata
import com.highcapable.kavaref.KavaRef.Companion.asResolver
import com.highcapable.kavaref.KavaRef.Companion.resolve
import hk.uwu.reareye.hook.support.YLog
import hk.uwu.reareye.hook.support.hookAppInfo
import hk.uwu.reareye.hook.support.hookPrefs
import hk.uwu.reareye.hook.support.hookSystemContext
import hk.uwu.reareye.hook.support.instanceClass
import hk.uwu.reareye.hook.utils.createDexKitCacheBridge
import hk.uwu.reareye.hook.utils.resolveDexKitClassValue
import hk.uwu.reareye.hook.utils.resolveHookPackageVersionCode
import hk.uwu.reareye.lyrics.LyricParser
import hk.uwu.reareye.lyrics.LyriconCentralFallback
import hk.uwu.reareye.lyrics.LyriconSource
import hk.uwu.reareye.lyrics.SuperLyricSource
import hk.uwu.reareye.ui.config.ConfigKeys
import hk.uwu.reareye.ui.config.LyricProvider
import hk.uwu.roxyhook.PackageScope
import hk.uwu.roxyhook.RoxyHooker
import hk.uwu.roxyhook.android.lifecycle.lifecycle
import hk.uwu.roxyhook.android.lifecycle.withAppContext
import org.luckypray.dexkit.annotations.DexKitExperimentalApi
import org.w3c.dom.Element

@OptIn(DexKitExperimentalApi::class)
class MusicLyricHook : RoxyHooker() {
    private var startup: AutoCloseable? = null
    private var activeSession: LyricSession? = null
    private var centralFallback: LyriconCentralFallback? = null

    override fun onHotReloadQuiesce() {
        startup?.close()
        check(centralFallback?.close() != false) { "Failed to unregister Central fallback" }
        centralFallback = null
        check(activeSession?.stop() != false) { "Failed to release rear-screen lyric resources" }
        activeSession = null
    }

    private fun PackageScope.provider() = LyricProvider.fromValue(
        hookPrefs.getInt(ConfigKeys.LYRIC_PROVIDER, ConfigKeys.LYRIC_PROVIDER_DEFAULT)
    )

    override fun PackageScope.onHook() {
        loadApp("com.android.systemui") {
            if (processName != packageName) return@loadApp
            val fallback = LyriconCentralFallback(enabled = { provider() == LyricProvider.LYRICON })
            centralFallback = fallback
            startup = runtime.manage(withAppContext { fallback.listen(this) })
        }
        loadApp("com.xiaomi.subscreencenter") {
            val session = LyricSession {
                hookPrefs.getBoolean(ConfigKeys.HOOK_TAKE_OVER_BUILTIN_LYRIC_HANDLING, true)
            }
            activeSession = session
            val wordMode = hookPrefs.getInt(ConfigKeys.LYRIC_WORD_MODE, 0)
            val music = "com.miui.maml.elements.MusicControlScreenElement".toClass()
            installRendering(session, music, wordMode)
            installMusicControl(session, music)
            installMetadata(session)
            startSource(session, wordMode)
        }
    }

    private fun PackageScope.startSource(session: LyricSession, wordMode: Int) {
        val translated = {
            LyricParser.DisplayMode.shouldShowTranslation(hookPrefs.getInt(
                ConfigKeys.SUPER_LYRIC_DISPLAY_MODE, ConfigKeys.SUPER_LYRIC_DISPLAY_MODE_DEFAULT
            ))
        }
        startup = runtime.manage(withAppContext {
            val selected = provider()
            YLog.info("Starting rear-screen lyric provider: $selected")
            val source = when (selected) {
                LyricProvider.LYRICON -> LyriconSource(
                    context = this,
                    scope = session.scope,
                    displayMode = { hookPrefs.getInt(ConfigKeys.LYRIC_DISPLAY_MODE, ConfigKeys.LYRIC_DISPLAY_MODE_DEFAULT) },
                    showArtist = { hookPrefs.getBoolean(ConfigKeys.LYRIC_SHOW_ARTIST_BEFORE_FIRST_LINE, false) },
                    showTranslation = translated,
                    wordMode = wordMode,
                )
                LyricProvider.SUPER_LYRIC -> SuperLyricSource(translated)
            }
            session.start(source)
        })
        runtime.manage(lifecycle {
            onTerminate {
                startup?.close()
                if (!session.stop()) YLog.error("Failed to release rear-screen lyric resources")
            }
        })
    }

    private fun PackageScope.installRendering(session: LyricSession, music: Class<*>, wordMode: Int) {
        val animateAod = hookPrefs.getBoolean(ConfigKeys.LYRIC_AOD_ANIMATION, false)
        if (wordMode in 1..2) {
            val text = "com.miui.maml.elements.TextScreenElement".toClass()
            val renderer = WordLyricRenderer(text, dynamic = wordMode == 2, animateAod = animateAod)
            text.resolve().firstMethod { name = "doRender"; parameters(Canvas::class.java) }.hook {
                before {
                    val element = instance ?: return@before
                    if (!renderer.isCurrentLine(element)) return@before
                    val words = session[renderer.musicControl(element)]?.words ?: return@before
                    if (renderer.draw(element, args(0).cast<Canvas>(), words)) resultNull()
                }
            }
        }
        if (animateAod) {
            val frames = AodLyricFrames(music)
            music.resolve().firstMethod { name = "tick"; parameters(Long::class.java) }.hook {
                after { session[instance]?.updateAod(frames, wordMode in 1..2) }
            }
            music.resolve().firstMethod { name = "pause" }.hook {
                before { session[instance]?.updateAod(null) }
            }
        }
        "com.miui.maml.elements.FunctionElement".toClass().resolve().firstConstructor {
            parameters(Element::class.java, "com.miui.maml.ScreenElementRoot".toClass())
        }.hook {
            before {
                val function = args(0).cast<Element?>() ?: return@before
                if (animateAod) enableAodLyricTransitions(function)
                ImmersiveLyricApps.extend(function) { hookPrefs.getStringSet(ConfigKeys.LYRIC_EXTRA_APPS) }
            }
        }
    }

    private fun PackageScope.installMusicControl(session: LyricSession, music: Class<*>) {
        val ref = music.resolve()
        ref.constructor().build().hook {
            after { session.attach(instance!!) }
        }
        ref.firstMethod { name = "finish" }.hook {
            before { session.detach(instance!!) }
        }
        "com.miui.maml.elements.ScreenElement".toClass().resolve().firstMethod {
            name = "show"; parameters(Boolean::class.java)
        }.hook {
            after {
                if (instanceClass != music) return@after
                if (args(0).boolean()) session.attach(instance!!) else session.detach(instance!!)
            }
        }
        ref.firstMethod { name = "resetLyric" }.hook {
            before { if (session[instance]?.protectsReset == true) resultNull() }
        }
        val handle = ref.optional(silent = true).firstMethodOrNull {
            name = "handleLyric"; parameters(MediaMetadata::class.java); returnType = Boolean::class.java
        } ?: ref.firstMethod {
            name = "handleLyric"; parameters(MediaMetadata::class.java, Boolean::class.java)
        }
        val reportsChange = handle.self.returnType == Boolean::class.java
        handle.hook {
            before {
                if (session[instance]?.ownsLyrics == true) result = if (reportsChange) false else null
            }
        }
        ref.firstMethod { name = "updateLyricVar"; parameters(Long::class.java) }.hook {
            before {
                val binding = session[instance] ?: return@before
                if (binding.ownsLyrics) {
                    binding.refresh(args(0).cast<Long>())
                    resultNull()
                }
            }
        }
        // A paused seek still calls startProgressUpdate(false, 0) but never runs the runnable.
        ref.firstMethod {
            name = "startProgressUpdate"; parameters(Boolean::class.java, Long::class.java)
        }.hook {
            after { if (!args(0).boolean()) session[instance]?.refresh() }
        }
        progressRunnable().toClass().resolve().firstMethod { name = "run" }.hook {
            after { if (!hasThrowable) session[instance!!.owner()]?.refresh() }
        }
    }

    private fun PackageScope.installMetadata(session: LyricSession) {
        val listener = "com.miui.maml.elements.MusicControlScreenElement$1".toClass().resolve()
        for (event in listOf("onClientChange", "onSessionDestroyed")) {
            listener.firstMethod { name = event }.hook {
                before { session[instance!!.owner()]?.reset(session.current) }
            }
        }
        listener.firstMethod {
            name = "onClientMetadataUpdate"; returnType = Void.TYPE; parameters(MediaMetadata::class.java)
        }.hook {
            before {
                val element = instance!!.owner() ?: return@before
                val incoming = args(0).cast<MediaMetadata?>()
                if (incoming == null) {
                    session[element]?.reset(session.current)
                    return@before
                }
                val skip = hookPrefs.getBoolean(ConfigKeys.HOOK_SKIP_UNCHANGED_MEDIA_TITLE_UPDATE, false)
                val remove = hookPrefs.getBoolean(ConfigKeys.HOOK_REMOVE_NATIVE_LYRIC_SUPPORT, false)
                // A hot reload may have missed construction. Hidden controls stay detached.
                val binding = session[element] ?: if (element.isMusicControlVisible()) session.attach(element) else null
                val updated = if (binding != null) {
                    binding.prepareMetadata(incoming, session.current, skip, remove)
                } else {
                    // A hidden control can still receive metadata. Do not reattach its ticker.
                    val previous = element.asResolver().firstField { name = "mMetadata" }.get<MediaMetadata>()
                    incoming.forMusicControl(previous, skip, session.current?.document?.track?.title, remove)
                }
                // Preserve other hooks on the same listener; do not callOriginal here.
                if (updated == null) resultNull() else if (updated !== incoming) args(0).set(updated)
            }
            after {
                if (hasThrowable) return@after
                val metadata = args(0).cast<MediaMetadata?>() ?: return@after
                val binding = session[instance!!.owner()] ?: return@after
                if (binding.metadata === metadata) binding.show(session.current)
            }
        }
    }

    private fun Any.owner(): Any? = asResolver().firstField { name = "this$0" }.get()

    private fun PackageScope.progressRunnable(): String {
        val app = hookAppInfo
        val bridge = runtime.manage(createDexKitCacheBridge(
            packageName = app.packageName,
            packageVersionCode = resolveHookPackageVersionCode(hookSystemContext, app.packageName, app.sourceDir),
            sourceDir = app.sourceDir,
            dataDir = app.dataDir,
        ))
        return resolveDexKitClassValue(bridge = bridge, cacheKey = "LYRICON_PROGRESS_UPDATE_RUNNABLE_CLASS") {
            findClass {
                searchPackages("com.miui.maml.elements")
                matcher { usingStrings("android.media.metadata.DURATION") }
            }.singleOrNull { it.name.matches(Regex("com.miui.maml.elements.MusicControlScreenElement\\$\\d+")) }
        } ?: error("Cannot resolve music progress runnable")
    }
}
