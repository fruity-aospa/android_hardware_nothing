/*
 * SPDX-FileCopyrightText: Paranoid Android
 * SPDX-License-Identifier: Apache-2.0
 */

package co.aospa.glyph.Services

import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import co.aospa.glyph.data.model.APPS_TO_IGNORE
import co.aospa.glyph.data.model.NOTIFICATIONS_TO_IGNORE
import co.aospa.glyph.data.source.GlyphPreferences
import co.aospa.glyph.util.GlyphLog
import co.aospa.glyph.util.acquireForAnimation
import co.aospa.glyph.util.glyph
import co.aospa.glyph.util.newWakeLock
import co.aospa.glyph.util.requireSystemService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * Plays an animation for each notification the user asked for, and keeps a glyph lit while an
 * essential one stands. Runs for as long as the user grants it notification access.
 */
class NotificationService : NotificationListenerService() {
    companion object {
        private const val TAG = "GlyphNotificationService"

        /** The settings that change which notifications count. */
        private val KEYS_WATCHED =
            setOf(
                GlyphPreferences.KEY_ESSENTIAL_APPS,
                GlyphPreferences.KEY_NOTIFICATIONS,
                GlyphPreferences.KEY_NOTIFICATIONS_SILENT,
                GlyphPreferences.KEY_PROGRESS,
                GlyphPreferences.KEY_ENABLED,
            )
    }

    private val notificationManager by lazy { requireSystemService<NotificationManager>() }
    private val wakeLock by lazy { newWakeLock(TAG) }

    /** The system owns this service's lifecycle, so it cannot be a lifecycle service itself. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val preferences by lazy { glyph.preferences }
    private val animator by lazy { glyph.animator }

    /** Whether the system has connected the listener, before which notifications cannot be read. */
    private var isConnected = false

    /** Keys of currently posted notifications, so silent updates do not re-trigger animations. */
    private val activeKeys = hashSetOf<String>()

    /** Determinate notification progress, newest update last. */
    private val progressNotifications = linkedMapOf<String, Int>()

    /** Timestamp of last notification animation playback to avoid burst strobing. */
    private var lastPlayedAtMs = 0L

    override fun onCreate() {
        GlyphLog.d(TAG) { "Notifications watched" }
        super.onCreate()

        preferences.changes
            .filter { key -> key in KEYS_WATCHED }
            .onEach { key ->
                GlyphLog.d(TAG) { "$key changed" }
                holdEssential()
                syncProgress()
            }
            .launchIn(scope)

        // Quiet hours darken the essential glyph, so it is lit again once they end.
        glyph.schedule.isQuiet.onEach { holdEssential() }.launchIn(scope)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        activeKeys.clear()
        activeNotifications.orEmpty().forEach { activeKeys.add(it.key) }
        holdEssential()
        syncProgress()
    }

    override fun onListenerDisconnected() {
        isConnected = false
        activeKeys.clear()
        animator.stopEssential()
        progressNotifications.clear()
        animator.endProgress()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        GlyphLog.d(TAG) { "Notifications no longer watched" }
        scope.cancel()
        activeKeys.clear()
        animator.stopEssential()
        progressNotifications.clear()
        animator.endProgress()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap) {
        updateProgress(sbn)

        val isUpdate = !activeKeys.add(sbn.key)
        if (!preferences.areNotificationsEnabled || !sbn.isWanted(rankingMap)) {
            return
        }

        if (
            preferences.isAppEssential(sbn.packageName) &&
                notificationManager.isNotificationPolicyAccessGranted
        ) {
            animator.playEssential()
        }

        if (!preferences.isAppEnabled(sbn.packageName)) {
            return
        }

        // Progress notifications drive the progress bar strip rather than flashing the glyphs.
        if (sbn.hasProgress()) {
            return
        }

        if (isUpdate && (sbn.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0) {
            return
        }

        if (sbn.notification.suppressAlertingDueToGrouping()) {
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastPlayedAtMs < 500L) {
            return
        }
        lastPlayedAtMs = now

        wakeLock.acquireForAnimation()
        val hasOverride = preferences.hasNotificationAnimationOverride(sbn.packageName)
        animator.playNotification(
            preferences.notificationAnimation(sbn.packageName),
            preferences.isNotificationAnimationReversed(sbn.packageName),
            preferences.areNotificationTonesSynced && !hasOverride,
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        activeKeys.remove(sbn.key)
        progressNotifications.remove(sbn.key)
        showProgress()
        holdEssential()
    }

    override fun onNotificationRankingUpdate(rankingMap: RankingMap) = holdEssential(rankingMap)

    /** Rebuilds progress after connecting or changing its setting. */
    private fun syncProgress() {
        progressNotifications.clear()
        if (isConnected && preferences.isProgressEnabled) {
            activeNotifications.orEmpty().forEach { sbn ->
                sbn.progressPercent()?.let { progressNotifications[sbn.key] = it }
            }
        }
        showProgress()
    }

    /** Adds, updates, or removes one determinate progress notification. */
    private fun updateProgress(sbn: StatusBarNotification) {
        progressNotifications.remove(sbn.key)
        if (preferences.isProgressEnabled) {
            sbn.progressPercent()?.let { progressNotifications[sbn.key] = it }
        }
        showProgress()
    }

    private fun showProgress() {
        val percent = progressNotifications.values.lastOrNull()
        if (percent == null) animator.endProgress() else animator.setProgress(percent)
    }

    private fun StatusBarNotification.progressPercent(): Int? {
        val extras = notification.extras ?: return null
        if (extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)) return null

        val progress = extras.getInt(Notification.EXTRA_PROGRESS, -1)
        val maximum = extras.getInt(Notification.EXTRA_PROGRESS_MAX, -1)
        if (progress < 0 || maximum <= 0) return null
        return ((progress.coerceAtMost(maximum).toLong() * 100L) / maximum).toInt()
    }

    /** Holds a glyph lit for as long as an essential notification stands. */
    private fun holdEssential(rankingMap: RankingMap? = null) {
        if (!isConnected) return

        val rankings = rankingMap ?: currentRanking
        val isEssential =
            preferences.areNotificationsEnabled &&
                notificationManager.isNotificationPolicyAccessGranted &&
                activeNotifications.orEmpty().any {
                    preferences.isAppEssential(it.packageName) && it.isWanted(rankings)
                }

        if (isEssential) animator.playEssential() else animator.stopEssential()
    }

    private fun StatusBarNotification.hasProgress(): Boolean {
        val extras = notification.extras ?: return false
        if (extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)) return true
        val progress = extras.getInt(Notification.EXTRA_PROGRESS, -1)
        val maximum = extras.getInt(Notification.EXTRA_PROGRESS_MAX, -1)
        return progress >= 0 && maximum > 0
    }

    /**
     * Whether the strips should answer this notification at all: ongoing ones are already on
     * screen, silent/muted/suppressed ones stay quiet, and do not disturb outranks the rest.
     */
    private fun StatusBarNotification.isWanted(rankingMap: RankingMap?): Boolean {
        if (
            isOngoing ||
                !isClearable ||
                (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
                packageName in APPS_TO_IGNORE
        ) {
            return false
        }

        if (
            notification.category == Notification.CATEGORY_TRANSPORT ||
                notification.extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true
        ) {
            return false
        }

        val channelId = notification.channelId
        if ("$packageName:$channelId" in NOTIFICATIONS_TO_IGNORE) {
            return false
        }

        // Ranking carries the posted notification's user and conversation channel.
        val ranking = Ranking()
        val hasRanking = rankingMap?.getRanking(key, ranking) == true
        if (!hasRanking || ranking.isSuspended) {
            return false
        }

        val channel = ranking.channel
        val importance = ranking.importance
        val isSilentNotification =
            importance < NotificationManager.IMPORTANCE_DEFAULT ||
                ranking.isAmbient ||
                notification.isSilent ||
                (channel != null && channel.sound == null && !channel.shouldVibrate())

        GlyphLog.d(TAG) {
            "$packageName:$channelId importance $importance, silent $isSilentNotification, dnd ${ranking.matchesInterruptionFilter()}"
        }

        val isVisible =
            !isSilentNotification ||
                (preferences.areSilentNotificationsEnabled &&
                    importance > NotificationManager.IMPORTANCE_NONE)
        val isAllowed =
            ranking.matchesInterruptionFilter() &&
                (ranking.suppressedVisualEffects and
                    NotificationManager.Policy.SUPPRESSED_EFFECT_LIGHTS) == 0

        return isVisible && isAllowed
    }
}
