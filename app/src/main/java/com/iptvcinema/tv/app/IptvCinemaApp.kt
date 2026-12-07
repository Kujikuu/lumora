package com.iptvcinema.tv.app

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Looper
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.iptvcinema.tv.core.data.local.LocalCredentialsStore
import com.iptvcinema.tv.core.data.repository.AuthRepository
import com.iptvcinema.tv.core.di.ApplicationScope
import com.iptvcinema.tv.core.metadata.MetadataEnrichScheduler
import com.iptvcinema.tv.core.network.StreamingDownloader
import com.iptvcinema.tv.core.player.PlayerManager
import com.iptvcinema.tv.core.sync.CloudSyncInitializer
import com.iptvcinema.tv.core.tvhome.WatchNextSync
import com.iptvcinema.tv.core.tvhome.HomeChannelsSync
import com.iptvcinema.tv.core.reminders.ProgramReminderAlerts
import com.iptvcinema.tv.core.util.safeSummary
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject
import kotlin.system.exitProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@HiltAndroidApp
class IptvCinemaApp : Application(), ImageLoaderFactory, Configuration.Provider {
    // Lazy: nothing heavy is built in onCreate, which runs on the main thread before the
    // first frame. Each one is built where and when it is first needed.
    @Inject lateinit var imageLoader: Lazy<ImageLoader>
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var cloudSyncInitializer: Lazy<CloudSyncInitializer>
    @Inject lateinit var watchNextSync: Lazy<WatchNextSync>
    @Inject lateinit var homeChannelsSync: Lazy<HomeChannelsSync>
    @Inject lateinit var programReminderAlerts: Lazy<ProgramReminderAlerts>
    @Inject lateinit var authRepository: Lazy<AuthRepository>
    @Inject lateinit var localCredentialsStore: Lazy<LocalCredentialsStore>
    @Inject lateinit var firstFrameSignal: FirstFrameSignal
    @Inject lateinit var streamingDownloader: Lazy<StreamingDownloader>
    @Inject lateinit var metadataEnrichScheduler: Lazy<MetadataEnrichScheduler>
    @Inject lateinit var playerManager: Lazy<PlayerManager>

    @Inject
    @field:ApplicationScope
    lateinit var applicationScope: CoroutineScope

    override fun onCreate() {
        super.onCreate()
        installUncaughtExceptionGuard()
        startDeferredInit()
    }

    override fun newImageLoader(): ImageLoader = imageLoader.get()

    // Low-end TVs share about 1.5 GB between the app and the TV's own services. Giving memory
    // back when asked keeps the low memory killer away from both.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            playerManager.get().trimForBackground()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            imageLoader.get().memoryCache?.clear()
        }
    }

    private fun startDeferredInit() {
        applicationScope.launch {
            // Building the auth repository builds the Supabase client, which starts loading the
            // saved session. Doing it now, beside the first screen, gets auth ready sooner and
            // keeps the client (Ktor, Auth, Realtime) and the Keystore off the main thread.
            warmUp("auth") { authRepository.get() }
            warmUp("credentials") { localCredentialsStore.get().warmUp() }
            // Sync scheduling, realtime and Watch Next compete with the first screen for CPU
            // and disk, so they start once it has drawn.
            val drawn = firstFrameSignal.await(FIRST_FRAME_TIMEOUT_MS)
            // The home rows sync also serves the launcher, so it runs however the process started.
            homeChannelsSync.get()
            // A process started only for the launcher's provider must stay light: no realtime,
            // no sync scheduling, no Watch Next, so it does not compete with the launcher.
            if (!drawn) return@launch
            // Ready before Home asks for its first poster, so the main thread never builds it.
            warmUp("images") { imageLoader.get() }
            cloudSyncInitializer.get()
            watchNextSync.get()
            programReminderAlerts.get()
            warmUp("sync temp files") { streamingDownloader.get().sweepLeftovers() }
            warmUp("tmdb metadata") { metadataEnrichScheduler.get().schedule() }
        }
    }

    // A failed warm-up is not fatal: the same object is built again on first real use.
    private suspend fun warmUp(name: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Start-up warm-up '$name' failed: ${error.safeSummary()}")
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    private fun installUncaughtExceptionGuard() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Uncaught exception on ${thread.name}", throwable)
            // A background thread can die quietly after a network teardown. The main thread
            // cannot: its looper would be gone, the app would freeze and Android would kill it.
            val isMainThread = thread === Looper.getMainLooper().thread
            if (!isMainThread && throwable.isKnownNetworkTeardownFailure()) {
                return@setDefaultUncaughtExceptionHandler
            }
            CrashLogFile.write(this, thread, throwable)
            previousHandler?.uncaughtException(thread, throwable) ?: run {
                android.os.Process.killProcess(android.os.Process.myPid())
                exitProcess(10)
            }
        }
    }

    private fun Throwable.isKnownNetworkTeardownFailure(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (current is IOException ||
                current is SocketTimeoutException ||
                current is UnknownHostException ||
                current is CancellationException
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    companion object {
        private const val TAG = "IptvCinemaApp"
        private const val FIRST_FRAME_TIMEOUT_MS = 5_000L
    }
}
