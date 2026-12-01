package com.mobilesentinel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * The ring: sound, vibration and the foreground notification of every alarm
 * that is ringing. Runs in `:sentinel`, the one process without the UI
 * framework, so nothing that happens to the UI can stop the sound, and it needs
 * no Rust: an alarm rings from the plan Rust wrote when it armed it (see
 * [SentinelRing]). All policy is in that plan; this service only executes it.
 *
 * Several alarms can ring at once. One of them owns the sound and vibration, and
 * when it ends the next one takes over. The service stops when none is left.
 */
class SentinelForegroundService : Service() {

    companion object {
        private const val TAG = "MobileSentinel.Service"
        /**
         * Two ids, in turn whenever the notification gains its full-screen intent. The system only
         * acts on a full-screen intent of a notification it sees for the first time: an update
         * under the same id becomes a banner at most, and would leave a screen that went dark
         * during the ring dark. `startForeground` under a new id takes the old one down, banner
         * and all, which is also how a loud one goes when the plan wants no banner over the app.
         */
        private const val NOTIFICATION_ID = 9001
        private const val OTHER_NOTIFICATION_ID = 9002
        private const val TICK_MS = 1_000L
        private const val WATCHDOG_EVERY_TICKS = 2
        private const val CPU_RENEW_EVERY_TICKS = 60
        /** The sound is on by then. */
        private const val CPU_HOLD_MS = 2 * 60 * 1000L
        /** Long enough for the system to hand over a command it is holding. */
        private const val RESTART_GRACE_MS = 300L
        /** What Android needs to see a foreground service as one that has while-in-use, after it was posted again. */
        private const val FOCUS_RETRY_MS = 300L
        private const val FALLBACK_CHANNEL = "sentinel_foreground"
        private const val DEFAULT_SOUND = "system://default-alarm"
        private const val SILENT_SOUND = "silent://"
        private const val QUIET_CHANNEL_SUFFIX = "_quiet"
        /**
         * Ticks the app's screen may be away before the notification is loud again, with its
         * full-screen intent: longer than Home takes to be undone, and than a dialog in front
         * of it stays. Shorter than it takes to fall asleep with the screen turned off.
         */
        private const val UI_AWAY_TICKS = 2
        /**
         * How long the unlock screen may be out of sight on a phone that stays locked before it
         * comes back, for a plan that names no quiet time of its own.
         */
        private const val UNLOCK_AWAY_MS = 60_000L
        /** A screen the unlock screen started is on its way for this long. */
        private const val HANDED_OVER_MS = 5_000L
        private val DEFAULT_VIBRATION = longArrayOf(0, 400, 200, 400)
    }

    /** What a ring shows: the app's own screen, or one of this module's in its place. */
    private enum class Screen { APP, UNLOCK, BACKUP }

    private val handler = Handler(Looper.getMainLooper())
    private val ringing = LinkedHashMap<String, SentinelRing.Ringing>()

    /** The sound of a ring that vibrates first, until its time comes. */
    private var soundLater: Runnable? = null

    /** The ring whose sound and vibration are on. */
    private var owner: String? = null
    private var paused = false
    private var uiVisible = false
    private var uiAwayTicks = 0
    private var postedFullScreen = false
    private var postedScreen: Screen? = null
    private var postedQuiet = false
    private var postedOwner: String? = null
    private var notificationId = NOTIFICATION_ID

    /** The screen the ring showed at the last tick, null before the first. */
    private var shown: Screen? = null

    /**
     * Until when the sound and vibration are off because the user asked for the unlock, on the
     * clock that counts from the boot. 0 when they are not. Only in memory: a service that comes
     * back after a kill rings.
     */
    private var quietUntil = 0L

    /** Since when the unlock screen is out of sight on a locked phone, 0 when it is in front. */
    private var unlockAwaySince = 0L
    private var commandSeen = false
    private var ticking = false
    private var ticks = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        SentinelPrimitives.init(applicationContext)
        Log.i(TAG, "onCreate")
        // When Android restarts this sticky service after a kill, some OEMs (seen
        // on ColorOS) call onCreate but never deliver the null-intent
        // onStartCommand, so the ring comes back from here as well.
        handler.postDelayed({ if (!commandSeen) resumeSaved() }, RESTART_GRACE_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        commandSeen = true
        when (intent?.action) {
            SentinelRing.ACTION_RING -> ring(
                intent.getStringExtra(SentinelRing.EXTRA_ID).orEmpty(),
                intent.getBooleanExtra(SentinelRing.EXTRA_UI_VISIBLE, false),
            )
            SentinelRing.ACTION_STOP -> stop(intent.getStringExtra(SentinelRing.EXTRA_ID).orEmpty())
            SentinelRing.ACTION_PAUSE -> pause()
            SentinelRing.ACTION_QUIET -> quietForUnlock()
            SentinelRing.ACTION_LOUD -> loudAgain()
            // RESUME, or null: Android restarted this sticky service after a kill.
            else -> resumeSaved()
        }
        return if (ringing.isEmpty()) START_NOT_STICKY else START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopOutputs()
        Log.i(TAG, "onDestroy")
        super.onDestroy()
    }

    // ---- Commands -----------------------------------------------------------

    private fun ring(id: String, visible: Boolean) {
        reload()
        uiVisible = visible || SentinelRing.appOnScreen(this)
        val first = owner == null && id in ringing
        if (first) {
            owner = id
            SentinelRing.logTiming(this, "service", id)
        }
        // First, whatever fails later: Android kills a service started in the
        // foreground that does not get there in time.
        showForeground()
        if (id !in ringing) {
            Log.w(TAG, "RING for '$id', which has no active job")
            settle()
            return
        }
        val wasPaused = paused
        notPaused()
        if (first) {
            startOutputs(ringing.getValue(id), fade = true)
        } else if (wasPaused) {
            ringing[owner]?.let { startOutputs(it, fade = false) }
        }
        settle()
    }

    private fun stop(id: String) {
        SentinelRing.forget(this, id)
        drop(id)
        // A service started just for this command has to find the others first.
        reload()
        settle()
    }

    private fun pause() {
        reload()
        showForeground()
        paused = true
        owner?.let { SentinelRing.notePaused(this, it) }
        stopOutputs()
        settle()
    }

    private fun notPaused() {
        paused = false
        SentinelRing.clearPaused(this)
    }

    /**
     * The user asked for the unlock on the unlock screen: quiet for as long as the plan allows,
     * so that can be done in peace. The tick ends it, at the unlock or when the time is up.
     */
    private fun quietForUnlock() {
        reload()
        val ring = ringing[owner] ?: ringing.values.firstOrNull()
        val ms = ring?.plan?.optLong("unlock_quiet_ms", 0) ?: 0
        if (ring != null && ms > 0 && screenFor(ring.plan) == Screen.UNLOCK) {
            Log.i(TAG, "quiet for the unlock, for ${ms}ms at most")
            stopOutputs()
            quietUntil = SystemClock.elapsedRealtime() + ms
        }
        settle()
    }

    /** The unlock was not gone through with. */
    private fun loudAgain() {
        reload()
        endQuiet()
        settle()
    }

    private fun endQuiet() {
        if (quietUntil == 0L) return
        Log.i(TAG, "the quiet for the unlock is over")
        quietUntil = 0L
        if (!paused) ringing[owner]?.let { startOutputs(it, fade = false) }
    }

    /** Whether the sound and vibration are off on purpose right now. */
    private fun silenced() = paused || quietUntil != 0L

    private fun resumeSaved() {
        commandSeen = true
        reload()
        uiVisible = SentinelRing.appOnScreen(this)
        if (owner == null) {
            // Killed during a pause: what asked for it is still there, and still brings the sound
            // back. Should it die as well, the tick does.
            val quiet = SentinelRing.pausedFor(this)
            if (quiet in ringing) {
                Log.i(TAG, "back after a kill, $quiet stays paused")
                owner = quiet
                paused = true
            }
        }
        showForeground()
        if (owner == null) {
            ringing.values.firstOrNull()?.let { startOutputs(it, fade = false) }
        }
        settle()
    }

    private fun reload() {
        val saved = SentinelRing.list(this)
        ringing.keys.retainAll(saved.map { it.id }.toSet())
        for (ring in saved) ringing[ring.id] = ring
        if (owner !in ringing) owner = null
    }

    private fun drop(id: String) {
        ringing.remove(id)
        if (owner == id) {
            stopOutputs()
            owner = null
            notPaused()
        }
    }

    /** After any change: hand the sound over, or finish when nothing is left. */
    private fun settle() {
        if (ringing.isEmpty()) {
            shutDown()
            return
        }
        if (owner == null && !silenced()) {
            ringing.values.firstOrNull()?.let { startOutputs(it, fade = true) }
        }
        showForeground()
        if (!ticking) {
            ticking = true
            // Not left to the second tick: a kill in the first second has to be answered too.
            SentinelRing.armWatchdog(this)
            SentinelRing.holdCpu(this, CPU_HOLD_MS)
            handler.post(tick)
        }
    }

    private fun shutDown() {
        Log.i(TAG, "nothing is ringing any more, stopping")
        handler.removeCallbacks(tick)
        ticking = false
        stopOutputs()
        quietUntil = 0L
        unlockAwaySince = 0L
        shown = null
        SentinelRing.clearPaused(this)
        SentinelRing.restoreVolume(this)
        SentinelRing.clearUiFailed(this)
        SentinelRing.cancelWatchdog(this)
        SentinelRing.releaseCpu()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- Once a second while ringing ----------------------------------------

    private val tick = object : Runnable {
        override fun run() {
            ticks++
            // The marker is gone when Rust ended the alarm: never ring on without
            // it, even if the stop command got lost.
            for (id in ringing.keys.toList()) {
                if (!SentinelActiveJobs.isActive(this@SentinelForegroundService, id)) {
                    Log.i(TAG, "$id is no longer active, ending its ring")
                    SentinelRing.forget(this@SentinelForegroundService, id)
                    drop(id)
                }
            }
            endRingsPastTheirLimit()
            followTheOtherScreen()
            if (ringing.isEmpty()) {
                shutDown()
                return
            }
            // Nobody left to bring a paused sound back.
            if (paused && SentinelRing.mainPid(this@SentinelForegroundService) == 0) {
                Log.i(TAG, "MAIN died during a pause, sound back on")
                notPaused()
                if (quietUntil == 0L) ringing[owner]?.let { startOutputs(it, fade = false) }
            }
            if (!silenced()) {
                if (owner == null) {
                    ringing.values.firstOrNull()?.let { startOutputs(it, fade = false) }
                }
                ringing[owner]?.let {
                    SentinelRing.holdVolume(this@SentinelForegroundService, it.plan.optInt("min_volume_percent", 0))
                }
                SentinelFiringAudioPrimitives.checkPlayback()
            }
            followTheScreen()
            SentinelFiringAudioPrimitives.retryFocus()
            if (ticks % WATCHDOG_EVERY_TICKS == 0) SentinelRing.armWatchdog(this@SentinelForegroundService)
            if (ticks % CPU_RENEW_EVERY_TICKS == 0) SentinelRing.holdCpu(this@SentinelForegroundService, CPU_HOLD_MS)
            handler.postDelayed(this, TICK_MS)
        }
    }

    /**
     * The notification is quiet while a screen of the app is up, its own or a scanner's, and
     * loud with its full-screen intent when that has been away for a while: the screen turned
     * off by hand, the app killed where nothing else may start it, a stop that nothing undid.
     * The full-screen intent then turns the screen on and brings the app's screen back: there is
     * no way out of a ring, and no way to sleep through one with a dark screen either.
     */
    private fun followTheScreen() {
        if (SentinelRing.appOnScreen(this)) {
            uiAwayTicks = 0
            if (!uiVisible) {
                uiVisible = true
                showForeground()
            }
        } else if (uiVisible && ++uiAwayTicks >= UI_AWAY_TICKS) {
            Log.i(TAG, "the app's screen has been away for ${uiAwayTicks}s")
            uiVisible = false
            showForeground()
        }
    }

    /**
     * The app's own screen, unless it cannot be. Until the first unlock after a boot Android
     * starts no screen that needs storage that is still closed: the unlock is what to ask for
     * then. A UI that keeps failing gets the backup screen, for a plan that asks for one.
     */
    private fun screenFor(plan: JSONObject): Screen {
        val activity = SentinelCompat.optString(plan, "activity_fqcn")
        return when {
            activity.isNotEmpty() && !SentinelBoot.screenCanStart(this, activity) -> Screen.UNLOCK
            plan.optInt("backup_holds", 0) > 0 && SentinelRing.uiFailed(this) -> Screen.BACKUP
            else -> Screen.APP
        }
    }

    /**
     * Once a second: bring up the screen that stands in for the app's own, keep the unlock
     * screen coming back on a phone that stays locked, and notice the unlock.
     */
    private fun followTheOtherScreen() {
        val plan = (ringing[owner] ?: ringing.values.firstOrNull())?.plan ?: return
        val screen = screenFor(plan)
        val before = shown
        shown = screen
        // The quiet is for the unlock only: over when its time is up, and with any other screen.
        if (quietUntil != 0L &&
            (screen != Screen.UNLOCK || SystemClock.elapsedRealtime() >= quietUntil)
        ) {
            endQuiet()
        }
        when (screen) {
            Screen.APP -> if (before == Screen.UNLOCK) unlockedNow(plan)
            Screen.UNLOCK -> followUnlockScreen(plan, first = before != Screen.UNLOCK)
            Screen.BACKUP -> if (before != Screen.BACKUP) {
                showForeground()
                launch(SentinelBackupActivity::class.java.name)
            }
        }
    }

    private fun followUnlockScreen(plan: JSONObject, first: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (first) {
            unlockAwaySince = 0L
            showForeground()
            launch(SentinelUnlockActivity::class.java.name)
            return
        }
        if (SentinelUnlockActivity.inFront) {
            unlockAwaySince = 0L
            return
        }
        if (unlockAwaySince == 0L) {
            unlockAwaySince = now
            return
        }
        val limit = plan.optLong("unlock_quiet_ms", 0).takeIf { it > 0 } ?: UNLOCK_AWAY_MS
        if (now - unlockAwaySince < limit) return
        Log.i(TAG, "still locked, the unlock screen comes back")
        unlockAwaySince = now
        endQuiet()
        // A notification the system has seen takes no screen again: see NOTIFICATION_ID.
        postedFullScreen = false
        showForeground()
        launch(SentinelUnlockActivity::class.java.name)
    }

    /** The phone was unlocked in the middle of a ring that started while it was locked. */
    private fun unlockedNow(plan: JSONObject) {
        Log.i(TAG, "unlocked, the app's screen takes over")
        unlockAwaySince = 0L
        endQuiet()
        // The unlock screen starts the app's own when it is in front: a visible screen may.
        val handedOverAt = SentinelUnlockActivity.handedOverAt
        val handedOver = SentinelUnlockActivity.inFront ||
            (handedOverAt != 0L && SystemClock.elapsedRealtime() - handedOverAt < HANDED_OVER_MS)
        if (!handedOver) {
            // Unlocked on the lock screen itself, with the unlock screen out of sight. A new
            // notification, for its full-screen intent or its banner, and the way below.
            postedFullScreen = false
        }
        showForeground()
        if (!handedOver) launch(SentinelCompat.optString(plan, "activity_fqcn"))
    }

    /**
     * Start a screen of this app. Allowed from here with the overlay permission; the
     * full-screen notification is the way in otherwise.
     */
    private fun launch(activity: String) {
        if (activity.isEmpty()) return
        try {
            startActivity(
                Intent().apply {
                    component = ComponentName(packageName, activity)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                },
            )
        } catch (e: Throwable) {
            Log.w(TAG, "starting $activity failed: ${e.message}")
        }
    }

    /** Rust ends the alarm itself: this cannot, and the app may be dead. */
    private fun endRingsPastTheirLimit() {
        val now = System.currentTimeMillis()
        val lastActivity = SentinelRing.lastActivityMs(this)
        for (ring in ringing.values.toList()) {
            val limitSecs = ring.plan.optLong("ring_limit_secs", 0)
            if (limitSecs > 0 && now - maxOf(ring.sinceMs, lastActivity) >= limitSecs * 1000) {
                Log.i(TAG, "${ring.id} rang for its limit of ${limitSecs}s")
                SentinelRing.forget(this, ring.id)
                drop(ring.id)
                SentinelActiveJobs.markLimitReached(this, ring.id)
            }
        }
    }

    // ---- Sound and vibration ------------------------------------------------

    private fun startOutputs(ring: SentinelRing.Ringing, fade: Boolean) {
        cancelSoundLater()
        // Whatever starts the sound ends a quiet that was asked for.
        quietUntil = 0L
        owner = ring.id
        val plan = ring.plan
        SentinelRing.holdVolume(this, plan.optInt("min_volume_percent", 0))
        val fadeInMs = if (fade) plan.optLong("fade_in_ms", 0) else 0L
        val sounds = soundChain(plan)
        Log.i(TAG, "ringing ${ring.id}: ${sounds.size} sound(s), fade ${fadeInMs}ms")
        val pattern = vibrationPattern(plan)
        val vibrating = plan.optBoolean("vibrate", !plan.has("sound_uri"))
        if (sounds.isNotEmpty()) {
            val playSound = Runnable {
                soundLater = null
                SentinelFiringAudioPrimitives.play(
                    sounds,
                    plan.optString("audio_usage", "alarm"),
                    plan.optString("audio_content_type", "sonification"),
                    plan.optBoolean("looping", true),
                    fadeInMs,
                ) {
                    // No sound at all could be played: never ring silently.
                    SentinelRing.logTiming(this, "no_sound", ring.id)
                    if (!vibrating) SentinelFiringVibrationPrimitives.startVibration(pattern)
                }
                SentinelRing.logTiming(this, "sound", ring.id)
            }
            // Only at the very start: a ring that comes back after anything else
            // has waited long enough.
            val delayMs = if (fade && vibrating) plan.optLong("sound_delay_ms", 0) else 0L
            if (delayMs > 0) {
                soundLater = playSound
                handler.postDelayed(playSound, delayMs)
            } else {
                playSound.run()
            }
        }
        if (vibrating) SentinelFiringVibrationPrimitives.startVibration(pattern)
    }

    private fun cancelSoundLater() {
        soundLater?.let { handler.removeCallbacks(it) }
        soundLater = null
    }

    private fun stopOutputs() {
        cancelSoundLater()
        SentinelFiringAudioPrimitives.stop()
        SentinelFiringVibrationPrimitives.stopVibration()
    }

    /** The sounds to try, best first. Empty for an alarm that is silent on purpose. */
    private fun soundChain(plan: JSONObject): List<String> {
        if (!plan.has("sound_uri")) return listOf(DEFAULT_SOUND)
        val chosen = plan.optString("sound_uri", "")
        if (chosen.isEmpty() || chosen == SILENT_SOUND) return emptyList()
        val chain = arrayListOf(chosen)
        val fallbacks = plan.optJSONArray("fallback_sound_uris") ?: JSONArray()
        for (i in 0 until fallbacks.length()) chain.add(fallbacks.optString(i))
        return chain.filter { it.isNotEmpty() && it != SILENT_SOUND }.distinct()
    }

    private fun vibrationPattern(plan: JSONObject): LongArray {
        val raw = plan.optJSONArray("vibration_pattern")
        if (raw == null || raw.length() == 0) return DEFAULT_VIBRATION
        return LongArray(raw.length()) { raw.optLong(it) }
    }

    // ---- Notification -------------------------------------------------------

    /** Show the foreground notification, posting again only if it changed. */
    private fun showForeground() {
        val plan = (ringing[owner] ?: ringing.values.firstOrNull())?.plan ?: JSONObject()
        val screen = screenFor(plan)
        val ownScreen = screen == Screen.APP
        val fullScreen = plan.optBoolean("firing_full_screen", true) && (!uiVisible || !ownScreen)
        val quiet = uiVisible && ownScreen
        if (postedOwner == owner && postedOwner != null &&
            postedFullScreen == fullScreen && postedScreen == screen && postedQuiet == quiet
        ) {
            return
        }
        try {
            val louder = fullScreen && !postedFullScreen
            // Going quiet under the same id leaves the loud one's banner up on some phones.
            val bannerGoes = quiet && !postedQuiet && !plan.optBoolean("firing_banner_over_ui", true)
            if (postedOwner != null && (louder || bannerGoes)) {
                notificationId = if (notificationId == NOTIFICATION_ID) OTHER_NOTIFICATION_ID else NOTIFICATION_ID
            }
            val notification = buildNotification(plan, fullScreen, screen, quiet)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            } else {
                startForeground(notificationId, notification)
            }
            postedOwner = owner
            postedFullScreen = fullScreen
            postedScreen = screen
            postedQuiet = quiet
            Log.i(TAG, "foreground, owner=$owner fullScreen=$fullScreen screen=$screen")
            // Going to the foreground again with the app's screen up is what makes Android 15 take this service
            // for one that has while-in-use, which is what its audio focus needs.
            if (SentinelFiringAudioPrimitives.needsFocus()) {
                handler.postDelayed({ SentinelFiringAudioPrimitives.retryFocus() }, FOCUS_RETRY_MS)
            }
        } catch (e: Throwable) {
            // Not allowed from here. The sound plays on for now and the watchdog,
            // which is allowed to, retries.
            Log.e(TAG, "startForeground failed: ${e.message}", e)
        }
    }

    /** What the app is called, for where its plan gives no text of its own. */
    private fun appName(): String = applicationInfo.loadLabel(packageManager).toString()

    private fun ensureChannel(plan: JSONObject, channelId: String, quiet: Boolean) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val name = plan.optString("channel_name", "").ifEmpty { appName() }
        val importance = if (quiet) {
            NotificationManager.IMPORTANCE_LOW
        } else {
            plan.optInt("importance", NotificationManager.IMPORTANCE_MAX)
        }
        // Creating an existing channel only updates its name, for a language change.
        val channel = NotificationChannel(channelId, name, importance).apply {
            setBypassDnd(plan.optBoolean("bypass_dnd", true))
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(plan: JSONObject, fullScreen: Boolean, screen: Screen, quiet: Boolean): Notification {
        // A banner would only cover the alarm's own screen, for some seconds. The loud channel is
        // for when that screen is not there. The sound is not the notification's: it stays. A
        // channel, as not every phone goes along with a notification that says it should not alert.
        val loudChannel = plan.optString("channel_id", "").ifEmpty { FALLBACK_CHANNEL }
        val channelId = if (quiet) loudChannel + QUIET_CHANNEL_SUFFIX else loudChannel
        ensureChannel(plan, channelId, quiet)
        val builder = Notification.Builder(this, channelId)
        builder.setContentTitle(plan.optString("title", "").ifEmpty { appName() })
            .setContentText(plan.optString("body", ""))
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setOngoing(true)
            .setOnlyAlertOnce(!fullScreen)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        // Android 12 and up hold a foreground service's notification back for about 10 seconds, except for a few types
        // (media playback among them, which this service used to be) and notifications that ask for it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        val activity = when (screen) {
            Screen.UNLOCK -> SentinelUnlockActivity::class.java.name
            Screen.BACKUP -> SentinelBackupActivity::class.java.name
            Screen.APP -> SentinelCompat.optString(plan, "activity_fqcn")
        }
        if (activity.isNotEmpty()) {
            val tap = Intent().apply {
                component = ComponentName(packageName, activity)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                this,
                0,
                tap,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setContentIntent(pi)
            if (fullScreen) builder.setFullScreenIntent(pi, true)
        }
        return builder.build()
    }
}
