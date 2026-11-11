package fr.pmietlicki.nonetchat

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

internal fun playAttention(context: Context, activity: Activity?, kind: String, channelId: String,
                           requested: LongArray): Boolean {
    val pattern = AttentionPolicy.pattern(kind, channelId) ?: return false
    if (!pattern.contentEquals(requested)) return false
    val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val lock = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    val channel = if (Build.VERSION.SDK_INT >= 26) notifications.getNotificationChannel(channelId) else null
    if (!AttentionPolicy.allowed(
            focused = activity?.hasWindowFocus() == true && activity?.isFinishing == false && activity?.isDestroyed == false,
            eligible = DiscoverySettings(context).eligible,
            unlocked = !lock.isKeyguardLocked,
            permission = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context,
                Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
            notifications = NotificationManagerCompat.from(context).areNotificationsEnabled(),
            audibleMode = audio.ringerMode != AudioManager.RINGER_MODE_SILENT,
            noDnd = notifications.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL,
            channelAudible = Build.VERSION.SDK_INT < 26 || (channel != null && channel.importance >= NotificationManager.IMPORTANCE_DEFAULT),
            channelVibrates = Build.VERSION.SDK_INT < 26 || channel?.shouldVibrate() == true,
        )) return false
    @Suppress("DEPRECATION")
    val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    if (!vibrator.hasVibrator()) return false
    // Preserve an existing user/channel pattern; never recreate or reset channels.
    val selected = if (Build.VERSION.SDK_INT >= 26) channel?.vibrationPattern ?: pattern else pattern
    val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(selected, -1), attributes)
    else {
        @Suppress("DEPRECATION")
        vibrator.vibrate(selected, -1, attributes)
    }
    return true
}
