/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2 and 3 sensors.                         */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com>         */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify             */
/*      it under the terms of the GNU General Public License as published            */
/*      by the Free Software Foundation, either version 3 of the License, or         */
/*      (at your option) any later version.                                          */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but              */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of                   */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.                         */
/*      See the GNU General Public License for more details.                         */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License            */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>.            */
/*                                                                                   */
/*      Fri Jan 27 15:31:05 CET 2023                                                 */

package tk.glucodata;

import static android.app.Notification.FLAG_ONGOING_EVENT;
import static android.app.Notification.VISIBILITY_PUBLIC;
import static android.content.Context.NOTIFICATION_SERVICE;
import static android.content.Context.VIBRATOR_SERVICE;
import android.media.MediaPlayer;
import static android.graphics.Color.BLACK;
import static android.graphics.Color.WHITE;
import static android.media.AudioAttributes.USAGE_NOTIFICATION;
import static android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION;
import static java.lang.String.format;
import static tk.glucodata.Applic.DontTalk;
import static tk.glucodata.Applic.TargetSDK;
import static tk.glucodata.Applic.app;
import static tk.glucodata.Applic.isWearable;
import static tk.glucodata.Applic.usedlocale;
import static tk.glucodata.Log.doLog;
import static tk.glucodata.Natives.getUSEALARM;
import static tk.glucodata.Natives.getalarmdisturb;
import static tk.glucodata.Natives.getisalarm;
import static tk.glucodata.Natives.setisalarm;
import static tk.glucodata.R.id.arrowandvalue;
import static tk.glucodata.ScanNfcV.vibrates;
import static tk.glucodata.Talker.notifyfocus;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.KeyguardManager;
import android.app.AlarmManager;
import android.view.View;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Bitmap; // Added Import
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.DisplayMetrics;
import android.widget.RemoteViews;

import androidx.annotation.ColorInt;

import java.text.DateFormat;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import tk.glucodata.alerts.AlertDisplayText;
import tk.glucodata.alerts.AlertTestSample;
import tk.glucodata.alerts.AlertType;
import tk.glucodata.alerts.SnoozeManager;
import tk.glucodata.alerts.AlertConfig;
import tk.glucodata.alerts.AlertNotificationDismissAction;
import tk.glucodata.alerts.AlertRepository;
import tk.glucodata.alerts.AlertStateTracker;
import tk.glucodata.alerts.QuietWindow;
import tk.glucodata.drivers.ManagedSensorRuntime;
import tk.glucodata.drivers.ManagedSensorStatusPolicy;
import java.util.Collections;
import java.util.List;

public class Notify {
    // ... class start ...
    static {
        makenotification_audio();
    };
    static public final int glucosetimeoutSEC = 30 * 11;
    static public final long glucosetimeout = 1000L * glucosetimeoutSEC;
    static private final int FOREGROUND_GLUCOSE_NOTIFICATION_KIND = -1;
    static private final long INTERACTIVE_NOTIFICATION_REFRESH_DELAY_MS = 750L;
    static private final long DATA_CHANGED_NOTIFICATION_REFRESH_DELAY_MS = 1000L;
    static private final long FAILED_NOTIFICATION_RETRY_DELAY_MS = 5000L;
    static private final long LOCKED_ALARM_ACTIVITY_DELAY_MS = 0L;
    static private final Handler glucoseRefreshHandler = makeGlucoseRefreshHandler();

    static final private String LOG_ID = "Notify";
    static Notify onenot = null;
    /** Latched primary outage. Local peer readings may still be shown. */
    private static volatile boolean signalLossActive = false;
    /** Last reading timestamp shown in the active loss status, for re-posting. */
    private static volatile long signalLossLastReadingMillis = 0L;
    private static final Object signalLossLock = new Object();
    private static long signalLossGeneration = 0L;
    /** User disabled the glucose status notification. */
    private static volatile boolean glucoseStatusDisabled = false;

    private static Handler makeGlucoseRefreshHandler() {
        HandlerThread thread = new HandlerThread("JugglucoNotifyRefresh", Process.THREAD_PRIORITY_BACKGROUND);
        thread.start();
        return new Handler(thread.getLooper());
    }

    static void init(Context cont) {
        if (onenot == null) {
            onenot = new Notify(cont);

        }
    }

    public static String glucoseformat = null;
    public static String pureglucoseformat = null;
    static public String unitlabel = "mg/dL";

    // public static int unit=0;
    static void mkunitstr(Context cont, int unit) {
        Applic.unit = unit;
        pureglucoseformat = unit == 1 ? "%.1f" : "%.0f";
        if (isWearable) {
            glucoseformat = pureglucoseformat;
        } else {
            unitlabel = unit == 1 ? cont.getString(R.string.mmolL) : cont.getString(R.string.mgdL);
            glucoseformat = unit == 1 ? "%.1f " + unitlabel : "%.0f " + unitlabel;
        }

    }

    @SuppressLint("NewApi")
    Ringtone setring(String uristr, String fallbackUri) {
        if (uristr == null || uristr.length() == 0) {
            uristr = fallbackUri;
        }
        Uri uri = Uri.parse(uristr);
        Ringtone ring = RingtoneManager.getRingtone(Applic.app, uri);
        if (ring == null) {
            {
                if (doLog) {
                    Log.i(LOG_ID, "ring==null default");
                }
                ;
            }
            ;
            uristr = fallbackUri;
            uri = Uri.parse(uristr);
            ring = RingtoneManager.getRingtone(Applic.app, uri);
        }
        // NOTE: Do NOT set looping here - the scheduled stop via runstopalarm handles
        // duration.
        // setLooping(true) causes the ringtone to loop forever and prevents proper
        // stopping.
        return ring;
    }

    private static final class AlertSoundHandle {
        private static final int SOUND_FADE_STEPS = 8;

        private final Ringtone ringtone;
        private final MediaPlayer mediaPlayer;
        private final String title;
        private boolean released = false;
        private int playGeneration = 0;
        private int volumePercent = tk.glucodata.alerts.AlertSoundVolume.DEFAULT_PERCENT;
        private String intensityProfile = "STRONG";
        private tk.glucodata.alerts.AlertSoundBoost soundBoost;
        private boolean boostAttempted;

        AlertSoundHandle(Ringtone ringtone, MediaPlayer mediaPlayer, String title) {
            this.ringtone = ringtone;
            this.mediaPlayer = mediaPlayer;
            this.title = title;
            if (mediaPlayer != null) {
                mediaPlayer.setOnErrorListener((failed, what, extra) -> {
                    stop();
                    Log.w(LOG_ID, "Alert sound failed: " + what + "/" + extra);
                    return true;
                });
            }
        }

        boolean isPresent() {
            return ringtone != null || mediaPlayer != null;
        }

        String getTitle() {
            return (title != null && !title.isEmpty()) ? title : "alert sound";
        }

        synchronized void configureVolume(int percent, String profile) {
            volumePercent = tk.glucodata.alerts.AlertSoundVolume.sanitize(percent);
            intensityProfile = profile;
        }

        private synchronized void setVolume(float volume) {
            if (released) {
                return;
            }
            final float safeVolume = Math.max(0.0f, Math.min(1.0f, volume));
            try {
                if (ringtone != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ringtone.setVolume(safeVolume);
                }
                if (mediaPlayer != null) {
                    mediaPlayer.setVolume(safeVolume, safeVolume);
                }
            } catch (Throwable th) {
                Log.stack(LOG_ID, "AlertSoundHandle.setVolume()", th);
            }
        }

        private void scheduleFadeIn(int generation) {
            for (int step = 1; step <= SOUND_FADE_STEPS; step++) {
                final int finalStep = step;
                final long delayMs = (tk.glucodata.alerts.AlertSoundVolume.fadeMillis() * step) / SOUND_FADE_STEPS;
                Applic.scheduler.schedule(() -> {
                    synchronized (AlertSoundHandle.this) {
                        if (released || generation != playGeneration) {
                            return;
                        }
                        final float progress = (float) finalStep / (float) SOUND_FADE_STEPS;
                        setVolume(tk.glucodata.alerts.AlertSoundVolume.fadeGain(volumePercent, intensityProfile, progress));
                    }
                }, delayMs, TimeUnit.MILLISECONDS);
            }
        }

        synchronized void play() {
            if (released) {
                return;
            }
            try {
                final int generation = ++playGeneration;
                setVolume(tk.glucodata.alerts.AlertSoundVolume.fadeGain(volumePercent, intensityProfile, 0.0f));
                if (ringtone != null) {
                    ringtone.play();
                    scheduleFadeIn(generation);
                    return;
                }
                if (mediaPlayer != null) {
                    if (!boostAttempted) {
                        boostAttempted = true;
                        soundBoost = tk.glucodata.alerts.AlertSoundBoost.attach(mediaPlayer.getAudioSessionId(), volumePercent);
                    }
                    try {
                        mediaPlayer.seekTo(0);
                    } catch (Throwable ignored) {
                    }
                    mediaPlayer.start();
                    scheduleFadeIn(generation);
                }
            } catch (Throwable th) {
                releaseBoost();
                Log.stack(LOG_ID, "AlertSoundHandle.play()", th);
            }
        }

        private void releaseBoost() {
            if (soundBoost != null) {
                soundBoost.close();
                soundBoost = null;
            }
        }

        synchronized void stop() {
            if (released) {
                return;
            }
            released = true;
            playGeneration++;
            releaseBoost();
            if (ringtone != null) {
                try {
                    ringtone.stop();
                } catch (Throwable th) {
                    Log.stack(LOG_ID, "AlertSoundHandle.ringtone.stop()", th);
                }
            }
            if (mediaPlayer != null) {
                try {
                    if (mediaPlayer.isPlaying()) {
                        mediaPlayer.stop();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    mediaPlayer.reset();
                } catch (Throwable ignored) {
                }
                try {
                    mediaPlayer.release();
                } catch (Throwable th) {
                    Log.stack(LOG_ID, "AlertSoundHandle.mediaPlayer.release()", th);
                }
            }
        }
    }

    private static String resolveSoundTitle(Uri uri, Ringtone ringtone) {
        if (ringtone != null) {
            try {
                final String title = ringtone.getTitle(Applic.app);
                if (title != null && !title.isEmpty()) {
                    return title;
                }
            } catch (Throwable ignored) {
            }
        }
        if (uri != null) {
            final String lastSegment = uri.getLastPathSegment();
            if (lastSegment != null && !lastSegment.isEmpty()) {
                return lastSegment;
            }
        }
        return "alert sound";
    }

    private AlertSoundHandle buildMediaPlayerHandle(Uri uri, boolean useAlarmStream) {
        MediaPlayer player = null;
        android.content.res.AssetFileDescriptor afd = null;
        try {
            player = new MediaPlayer();
            if (Build.VERSION.SDK_INT >= 21) {
                player.setAudioAttributes(useAlarmStream ? ScanNfcV.audioattributes : notification_audio);
            }
            try {
                afd = Applic.app.getContentResolver().openAssetFileDescriptor(uri, "r");
                if (afd != null) {
                    if (afd.getLength() >= 0L) {
                        player.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                    } else {
                        player.setDataSource(afd.getFileDescriptor());
                    }
                } else {
                    player.setDataSource(Applic.app, uri);
                }
            } catch (Throwable dataSourceError) {
                if (afd != null) {
                    try {
                        afd.close();
                    } catch (Throwable ignored) {
                    }
                    afd = null;
                }
                player.setDataSource(Applic.app, uri);
            }
            if (afd != null) {
                try {
                    afd.close();
                } catch (Throwable ignored) {
                }
                afd = null;
            }
            player.setLooping(true);
            player.prepare();
            return new AlertSoundHandle(null, player, resolveSoundTitle(uri, null));
        } catch (Throwable th) {
            if (afd != null) {
                try {
                    afd.close();
                } catch (Throwable ignored) {
                }
            }
            if (player != null) {
                try {
                    player.release();
                } catch (Throwable ignored) {
                }
            }
            Log.stack(LOG_ID, "buildMediaPlayerHandle(" + uri + ")", th);
            return null;
        }
    }

    private static String normalizeAlertSoundUri(String uristr, int kind) {
        if (uristr == null || uristr.length() == 0) {
            return tk.glucodata.alerts.AlertSoundDefaults.resolve(uristr, Applic.app.getPackageName(), kind);
        }
        if ("SYSTEM_DEFAULT".equals(uristr)) {
            final Uri systemDefault = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            if (systemDefault != null) {
                return systemDefault.toString();
            }
        }
        return uristr;
    }

    private boolean shouldUseAlarmAudioStream(int kind, boolean disturb) {
        if (AlertType.Companion.isLegacyOnlyId(kind)) {
            return false;
        }
        return AlertDeliveryPolicy.shouldUseAlarmAudioStream(normalizeDeliveryMode(getDeliveryMode(kind)), disturb);
    }

    private AlertSoundHandle buildAlertSoundHandle(String uristr, int kind, boolean useAlarmStream) {
        final String fallbackUri = tk.glucodata.alerts.AlertSoundDefaults.uri(Applic.app.getPackageName(), kind);
        final String requestedUriString = normalizeAlertSoundUri(uristr, kind);
        final Uri requestedUri = Uri.parse(requestedUriString);

        final AlertSoundHandle mediaHandle = buildMediaPlayerHandle(requestedUri, useAlarmStream);
        if (mediaHandle != null) {
            return mediaHandle;
        }

        Ringtone ringtone = RingtoneManager.getRingtone(Applic.app, requestedUri);
        if (ringtone != null) {
            if (Build.VERSION.SDK_INT >= 21) {
                try {
                    ringtone.setAudioAttributes(useAlarmStream ? ScanNfcV.audioattributes : notification_audio);
                } catch (Throwable e) {
                    Log.stack(LOG_ID, "buildAlertSoundHandle.ringtone", e);
                }
            }
            return new AlertSoundHandle(ringtone, null, resolveSoundTitle(requestedUri, ringtone));
        }

        final Uri fallbackParsedUri = Uri.parse(fallbackUri);
        ringtone = RingtoneManager.getRingtone(Applic.app, fallbackParsedUri);
        if (ringtone != null) {
            if (Build.VERSION.SDK_INT >= 21) {
                try {
                    ringtone.setAudioAttributes(useAlarmStream ? ScanNfcV.audioattributes : notification_audio);
                } catch (Throwable e) {
                    Log.stack(LOG_ID, "buildAlertSoundHandle.fallback", e);
                }
            }
            return new AlertSoundHandle(ringtone, null, resolveSoundTitle(fallbackParsedUri, ringtone));
        }
        return new AlertSoundHandle(null, null, "alert sound");
    }

    static public String alarmtext(int kind) {
        return Applic.getContext().getString(switch (kind) {
            case 0 -> R.string.lowglucoseshort;
            case 1 -> R.string.highglucoseshort;
            case 5 -> R.string.verylowglucose;
            case 6 -> R.string.veryhighglucose;
            case 7 -> R.string.prelowglucose;
            case 8 -> R.string.prehighglucose;
            default -> R.string.nothing;
        });
    }

    // static AudioAttributes notification_audio=(android.os.Build.VERSION.SDK_INT
    // >= 21)?new
    // AudioAttributes.Builder().setUsage(isWearable?USAGE_UNKNOWN:USAGE_NOTIFICATION)
    // .build():null;
    // static AudioAttributes notification_audio=(android.os.Build.VERSION.SDK_INT
    // >= 21)?new AudioAttributes.Builder().setUsage( USAGE_ASSISTANCE_SONIFICATION)
    // .build():null;
    // static AudioAttributes notification_audio=(android.os.Build.VERSION.SDK_INT
    // >= 21)?new AudioAttributes.Builder().setUsage(USAGE_NOTIFICATION)
    // .build():null;

    static AudioAttributes notification_audio;
    // static AudioAttributes notification_audio=(android.os.Build.VERSION.SDK_INT
    // >= 21)?new AudioAttributes.Builder().setUsage(isWearable?
    // USAGE_ASSISTANCE_SONIFICATION: AudioAttributes.USAGE_NOTIFICATION)
    // .build():null;
    static AudioFocusRequest audiofocusrequest;

    /** Preview the same configured phone stream as actual alert playback. */
    public static int getAlertSoundAudioUsage(boolean useAlarmStream) {
        return (useAlarmStream ? ScanNfcV.audioattributes : notification_audio).getUsage();
    }

    static public void makenotification_audio() {
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            int type = Natives.getSoundType();
            Log.i(LOG_ID, "getSoundType()=" + type);
            if (type == 0) {
                type = isWearable ? USAGE_ASSISTANCE_SONIFICATION : AudioAttributes.USAGE_NOTIFICATION;
            }
            notification_audio = new AudioAttributes.Builder().setUsage(type).build();
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                audiofocusrequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(notification_audio).build();
                Log.i(LOG_ID, "audiofocusrequest  has value");
            } else {
                audiofocusrequest = null;
                Log.i(LOG_ID, "audiofocusrequest=null");
            }
        } else {
            notification_audio = null;
        }
    }

    static private AudioManager audioManager = (android.os.Build.VERSION.SDK_INT < 26) ? null
            : (AudioManager) Applic.getContext().getSystemService(Context.AUDIO_SERVICE);
    static private boolean turnfocusoff = false;

    static void doTurnFocusoff() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            final var wasturnoff = turnfocusoff;
            turnfocusoff = false;
            if (wasturnoff) {
                audioManager.abandonAudioFocusRequest(audiofocusrequest);
            }
        }
    }

    static void doTurnFocuson() {
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            if (!turnfocusoff) {
                switch (audioManager.requestAudioFocus(audiofocusrequest)) {
                    case AudioManager.AUDIOFOCUS_REQUEST_FAILED:
                        Log.i(LOG_ID, "REQUEST_FAILED");
                        break;

                    case AudioManager.AUDIOFOCUS_REQUEST_GRANTED:
                        turnfocusoff = true;
                        Log.i(LOG_ID, "REQUEST_GRANTED");
                        break;
                    case AudioManager.AUDIOFOCUS_REQUEST_DELAYED:
                        Log.i(LOG_ID, "REQUEST_DELAYED");
                        break;
                }
                ;
            }
        }
    }

    private static String readSavedNativeSound(int kind) {
        return tk.glucodata.alerts.AlertSoundDefaults.hasNativeSlot(kind) ? Natives.readring(kind) : null;
    }

    public static Ringtone getring(int kind) {
        return mkrings(readSavedNativeSound(kind), kind);
    }

    Ringtone mkring(String uristr, int kind) {
        // For global alerts, use getalarmdisturb to determine audio stream
        return mkring(uristr, kind,
                tk.glucodata.alerts.AlertSoundDefaults.hasNativeSlot(kind) && getalarmdisturb(kind));
    }

    Ringtone mkring(String uristr, int kind, boolean disturb) {
        {
            if (doLog) {
                Log.i(LOG_ID, "ringtone " + kind + " " + uristr + " disturb=" + disturb);
            }
            ;
        }
        ;
        final String fallbackUri = tk.glucodata.alerts.AlertSoundDefaults.uri(Applic.app.getPackageName(), kind);
        var ring = setring(normalizeAlertSoundUri(uristr, kind), fallbackUri);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            try {
                boolean useAlarmStream = (!AlertType.Companion.isLegacyOnlyId(kind) && disturb);
                ring.setAudioAttributes(useAlarmStream ? ScanNfcV.audioattributes : notification_audio);
            } catch (Throwable e) {
                Log.stack(LOG_ID, "mkring", e);
            }

        }
        return ring;
    }

    static public Ringtone mkrings(String uristr, int kind) {
        if (onenot != null)
            return onenot.mkring(uristr, kind);
        return null;
    }

    final static boolean whiteonblack = false;
    @ColorInt
    public static int foregroundcolor = BLACK;
    static public float glucosesize;
    static RemoteGlucose arrowNotify;

    static void mkpaint() {
        if (!isWearable) {
            DisplayMetrics metrics = Applic.app.getResources().getDisplayMetrics();
            {
                if (doLog) {
                    Log.i(LOG_ID, "metrics.density=" + metrics.density + " width=" + metrics.widthPixels + " height="
                            + metrics.heightPixels);
                }
                ;
            }
            ;
            var notwidth = Math.min(metrics.widthPixels, metrics.heightPixels);
            arrowNotify = new RemoteGlucose(glucosesize, notwidth, 0.12f, whiteonblack ? 1 : 0, false);
        }
    }

    Notify(Context cont) {
        showalways = Natives.getshowalways();
        glucoseStatusDisabled = !showalways;
        {
            if (doLog) {
                Log.i(LOG_ID, "showalways=" + showalways);
            }
            ;
        }
        ;
        alertseparate = true; // Natives.getSeparate(); // Force true for modern notification channels
        mkunitstr(cont, Natives.getunit());
        notificationManager = (NotificationManager) Applic.app.getSystemService(NOTIFICATION_SERVICE);
        createNotificationChannel(Applic.app);
        mkpaint();
        if (!isWearable) {
            NotificationForwardingSettings.pinStandardTextDefault(Applic.app);
            PeriodicGlucoseUpdates.onProcessStart();
            // Notify is a process singleton; use the application context for its receiver.
            // Screen-on reconciles freshness (and deferred charts); clock changes can flip
            // freshness without any incoming reading, so they reconcile too. Handler delays
            // stay best-effort in Doze: no exact alarms or wake locks are introduced here.
            final IntentFilter ongoingFilter = new IntentFilter(Intent.ACTION_SCREEN_ON);
            ongoingFilter.addAction(Intent.ACTION_TIME_CHANGED);
            ongoingFilter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            ongoingFilter.addAction(Intent.ACTION_DATE_CHANGED);
            androidx.core.content.ContextCompat.registerReceiver(Applic.app, screenOnReceiver,
                    ongoingFilter, null, glucoseRefreshHandler,
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
        }
    }

    private static final String NUMALARM = "MedicationReminder";
    private static final String GLUCOSEALARM = "glucoseAlarm";
    public static final String CHANNEL_LOW = "LOW";
    public static final String CHANNEL_HIGH = "HIGH";
    public static final String CHANNEL_LOSS = "LOSS";
    public static final String CHANNEL_SIGNAL_RESTORED = "SIGNAL_RESTORED";
    public static final String CHANNEL_MISSED_READING = "MISSED_READING";
    public static final String CHANNEL_SENSOR_EXPIRY = "SENSOR_EXPIRY";
    // private static final String LOSSALARM = "LossofSensorAlarm";
    private static String GLUCOSENOTIFICATION = "glucoseNotification";

    private static String alertChannelForKind(int kind) {
        switch (kind) {
            case 0:
                return CHANNEL_LOW;
            case 1:
                return CHANNEL_HIGH;
            case 4:
                return CHANNEL_LOSS;
            case 9:
                return CHANNEL_MISSED_READING;
            case 10:
                return CHANNEL_HIGH;
            case 11:
                return CHANNEL_SENSOR_EXPIRY;
            case 14:
                return CHANNEL_SIGNAL_RESTORED;
            default:
                return GLUCOSEALARM;
        }
    }

    private void createNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            // Determine Channel ID (Standard)
            String targetChannelId = "glucoseNotification";
            GLUCOSENOTIFICATION = targetChannelId;

            try {
                // Cleanup experiment channels
                String[] obsolete = { "glucoseNotification_nodot", "glucoseNotification_nobadge" };
                for (String s : obsolete) {
                    if (notificationManager.getNotificationChannel(s) != null) {
                        notificationManager.deleteNotificationChannel(s);
                    }
                }
            } catch (Exception e) {
            }

            String description = context.getString(R.string.numalarm_description);
            int importance = NotificationManager.IMPORTANCE_HIGH;
            NotificationChannel channel = new NotificationChannel(NUMALARM, NUMALARM, importance);
            channel.setSound(null, null);
            channel.setDescription(description);
            channel.setShowBadge(true); // Default behavior
            channel.setLockscreenVisibility(VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channel);

            description = context.getString(R.string.alarm_description);
            importance = NotificationManager.IMPORTANCE_HIGH;
            channel = new NotificationChannel(GLUCOSEALARM, GLUCOSEALARM, importance);
            channel.setSound(null, null);
            channel.setDescription(description);
            channel.setShowBadge(true);
            channel.setLockscreenVisibility(VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channel);

            description = context.getString(R.string.notification_description);
            importance = NotificationManager.IMPORTANCE_HIGH; // Default High

            // Standard Channel
            channel = new NotificationChannel(GLUCOSENOTIFICATION, GLUCOSENOTIFICATION, importance);
            channel.setSound(null, null);
            channel.setDescription(description);
            channel.setShowBadge(true);
            channel.setLockscreenVisibility(VISIBILITY_PUBLIC);

            notificationManager.createNotificationChannel(channel);

            // === NEW CHANNELS (Phase 4) ===
            NotificationChannel channelLow = new NotificationChannel(CHANNEL_LOW, "Low Glucose",
                    NotificationManager.IMPORTANCE_HIGH);
            channelLow.setDescription("Alerts when glucose is below target");
            channelLow.setSound(null, null); // App plays sound manually
            channelLow.setShowBadge(false);
            channelLow.setLockscreenVisibility(VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channelLow);

            NotificationChannel channelHigh = new NotificationChannel(CHANNEL_HIGH, "High Glucose",
                    NotificationManager.IMPORTANCE_HIGH);
            channelHigh.setDescription("Alerts when glucose is above target");
            channelHigh.setSound(null, null);
            channelHigh.setShowBadge(false);
            channelHigh.setLockscreenVisibility(VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channelHigh);

            NotificationChannel channelLoss = new NotificationChannel(CHANNEL_LOSS, "Signal Loss",
                    NotificationManager.IMPORTANCE_HIGH);
            channelLoss.setDescription("Alerts when sensor signal is lost");
            channelLoss.setSound(null, null);
            channelLoss.setShowBadge(false);
            channelLoss.setLockscreenVisibility(VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channelLoss);

            NotificationChannel channelRestored = new NotificationChannel(CHANNEL_SIGNAL_RESTORED,
                    context.getString(R.string.alert_signal_restored), NotificationManager.IMPORTANCE_HIGH);
            channelRestored.setDescription(context.getString(R.string.signal_restored_channel_description));
            channelRestored.setSound(null, null);
            channelRestored.setShowBadge(false);
            channelRestored.setLockscreenVisibility(VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channelRestored);

            NotificationChannel channelMissedReading = new NotificationChannel(
                    CHANNEL_MISSED_READING,
                    context.getString(R.string.alert_missed_reading),
                    NotificationManager.IMPORTANCE_HIGH);
            channelMissedReading.setDescription(context.getString(R.string.missed_reading_channel_description));
            channelMissedReading.setSound(null, null);
            channelMissedReading.setShowBadge(false);
            channelMissedReading.setLockscreenVisibility(VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channelMissedReading);

            NotificationChannel channelSensorExpiry = new NotificationChannel(
                    CHANNEL_SENSOR_EXPIRY,
                    context.getString(R.string.alert_sensor_expiry),
                    NotificationManager.IMPORTANCE_HIGH);
            channelSensorExpiry.setDescription(context.getString(R.string.sensor_expiry_channel_description));
            channelSensorExpiry.setSound(null, null);
            channelSensorExpiry.setShowBadge(false);
            channelSensorExpiry.setLockscreenVisibility(VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channelSensorExpiry);
        }

    }

    // channel.setShowBadge(false);
    // channel.setShowBadge(false);
    boolean lowglucose(notGlucose strgl, float gl, float rate, boolean alarm) {
        String msg = Applic.getContext().getString(R.string.alert_low) + " " + format(usedlocale, glucoseformat, gl);
        return arrowglucosealarm(0, gl, msg, strgl, alertChannelForKind(0), alarm);
    }

    boolean highglucose(notGlucose strgl, float gl, float rate, boolean alarm) {
        String msg = Applic.getContext().getString(R.string.alert_high) + " " + format(usedlocale, glucoseformat, gl);
        return arrowglucosealarm(1, gl, msg, strgl, alertChannelForKind(1), alarm);
    }

    boolean veryhighglucose(notGlucose strgl, float gl, float rate, boolean alarm) {
        String msg = Applic.getContext().getString(R.string.alert_very_high) + " "
                + format(usedlocale, glucoseformat, gl);
        return arrowglucosealarm(6, gl, msg, strgl, alertChannelForKind(6), alarm);
    }

    boolean verylowglucose(notGlucose strgl, float gl, float rate, boolean alarm) {
        String msg = Applic.getContext().getString(R.string.alert_very_low) + " "
                + format(usedlocale, glucoseformat, gl);
        return arrowglucosealarm(5, gl, msg, strgl, alertChannelForKind(5), alarm);
    }

    boolean prehighglucose(notGlucose strgl, float gl, float rate, boolean alarm) {
        String msg = Applic.getContext().getString(R.string.alert_forecast_high) + " "
                + format(usedlocale, glucoseformat, gl);
        return arrowglucosealarm(8, gl, msg, strgl, alertChannelForKind(8), alarm);
    }

    boolean prelowglucose(notGlucose strgl, float gl, float rate, boolean alarm) {
        String msg = Applic.getContext().getString(R.string.alert_forecast_low) + " "
                + format(usedlocale, glucoseformat, gl);
        return arrowglucosealarm(7, gl, msg, strgl, alertChannelForKind(7), alarm);
    }

    public static boolean triggerSupplementalGlucoseAlert(int kind, float glucoseValue, float rate, String message) {
        final Notify notify = onenot;
        if (notify == null || !Float.isFinite(glucoseValue)) {
            return false;
        }

        final notGlucose base = toLegacyGlucose(resolveNotificationCurrentSnapshot());
        final notGlucose snapshot = copyGlucoseSnapshot(base, glucoseValue);
        snapshot.time = System.currentTimeMillis();
        snapshot.value = format(usedlocale, pureglucoseformat, glucoseValue);
        snapshot.rate = rate;
        return notify.arrowglucosealarm(kind, glucoseValue, message, snapshot, alertChannelForKind(kind), true);
    }

    /**
     * Message-only variant for alerts about non-glucose conditions (sensor
     * expiry) when no current reading exists. The alarm carries no glucose
     * figure at all - showing a stale or fabricated value on an alarm screen
     * would be worse than showing none. Runs through arrowglucosealarm like the
     * value-carrying variant, so the first-fire gate and retry sessions apply
     * unchanged; the NaN value keeps the banner display blank and the
     * foreground glucose notification untouched.
     */
    public static boolean triggerSupplementalMessageAlert(int kind, String message) {
        final Notify notify = onenot;
        if (notify == null) {
            return false;
        }
        final notGlucose snapshot = new notGlucose(System.currentTimeMillis(), "", Float.NaN, 0);
        return notify.arrowglucosealarm(kind, Float.NaN, message, snapshot, alertChannelForKind(kind), true);
    }

    private static void sendLegacyWatchAlert(int kind, float glvalue, String message, notGlucose strglucose) {
        if (isWearable) {
            return;
        }
        try {
            if (kind == AlertType.MISSED_READING.getId()) {
                WearInt.missingalarm(System.currentTimeMillis());
                return;
            }
            final String watchMessage = legacyWatchAlertMessage(kind, glvalue, message, strglucose);
            if (watchMessage != null && !watchMessage.isBlank()) {
                WearInt.alarm(watchMessage);
            }
        } catch (Throwable th) {
            Log.stack(LOG_ID, "sendLegacyWatchAlert", th);
        }
    }

    private static String legacyWatchAlertMessage(int kind, float glvalue, String message, notGlucose strglucose) {
        final String value = strglucose != null && strglucose.value != null && !strglucose.value.isBlank()
                ? strglucose.value
                : (Float.isFinite(glvalue) ? format(usedlocale, pureglucoseformat, glvalue) : "");
        switch (kind) {
            case 0:
            case 5:
            case 7:
                return value.isBlank() ? message : "LOW " + value;
            case 1:
            case 6:
            case 8:
            case 10:
                return value.isBlank() ? message : "HIGH " + value;
            default:
                return message != null && !message.isBlank() ? message : value;
        }
    }

    static private final int glucosenotificationid = 81431;
    static private final int glucosealarmid = 81432;
    static private final int wearGlucoseAlertId = 81434;
    /** Wear-only fallback slot when the ongoing activity cannot be recovered. */
    static private final int signalLossNotificationId = 81433;
    static boolean alertwatch = false;
    static private boolean showalways = Natives.getshowalways();

    static public String glucosestr(float gl) {
        return format(usedlocale, glucoseformat, gl);
    }

    static public void glucosestatus(boolean val) {
        showalways = val;
        glucoseStatusDisabled = !val;
        Natives.setshowalways(val);
        if (!val) {
            if (onenot != null) {
                onenot.hasvalue = false;
                cancelOngoingNotificationRefreshes();
                if (alertwatch || (keeprunning.started && keeprunning.theservice != null)) {
                    onenot.scheduleVisualNotificationRefresh();
                } else if (isWearable) {
                    onenot.novalue();
                } else {
                    onenot.notificationManager.cancel(glucosenotificationid);
                    forgetPublishedOngoingContent();
                }
            }
        } else {
            showoldglucose();
        }
    }

    boolean hasvalue = false;
    private long lastForegroundGlucoseTimeMs = 0L;
    private float lastForegroundGlucoseValue = Float.NaN;
    private float lastForegroundGlucoseRate = Float.NaN;
    private long pendingDataRefreshAtUptimeMs = 0L;
    private long pendingStatusRefreshAtUptimeMs = 0L;
    private CurrentDisplaySource.Snapshot lastDisplayedGlucoseSnapshot;
    private long lastDisplayedCalibrationRevision;
    /** Coalesced visual render state, guarded by {@link #foregroundPublicationLock}. */
    private boolean visualRefreshPending = false;
    /** Every request behind the pending render accepts what is shown if nothing changed. */
    private boolean pendingVisualReusable = false;
    private long pendingVisualGeneration = 0L;
    private Service pendingVisualService;
    private long publicationRetryGeneration = 0L;
    private Service publicationRetryService;
    private long freshnessDeadlineGeneration;
    private Service freshnessDeadlineService;
    private boolean interactiveRefreshPending;

    void showglucose(notGlucose strgl, float gl) {
        var message = format(usedlocale, glucoseformat, gl);
        arrowglucosenotification(FOREGROUND_GLUCOSE_NOTIFICATION_KIND, gl, message, strgl, GLUCOSENOTIFICATION,
                true);
    }
    /*
     * void overwriteglucose() {
     * 
     * var strgl=SuperGattCallback.previousglucose;
     * if(strgl==null)
     * return;
     * showglucose(strgl,strgl.gl);
     * }
     */

    private static final Runnable storedGlucoseRefresh = () -> {
        try {
            showoldglucose();
        } catch (Throwable th) {
            Log.stack(LOG_ID, "storedGlucoseRefresh", th);
        }
    };

    /** Resume must not render notification charts or wait for Room on the UI thread. */
    public static void scheduleStoredGlucoseRefresh() {
        if (isWearable) {
            glucoseRefreshHandler.removeCallbacks(storedGlucoseRefresh);
            glucoseRefreshHandler.post(storedGlucoseRefresh);
            return;
        }
        scheduleStatusChangedRefresh();
    }

    public static void showoldglucose() {
        synchronized (signalLossLock) {
            if (signalLossActive) {
                // Re-enabling the glucose status during an outage must restore the loss
                // notice, not leave the surface empty until the next reading.
                repostSignalLoss(signalLossLastReadingMillis, signalLossGeneration);
                return;
            }
        }
        var noti = onenot;
        if (noti == null)
            return;
        if (!isWearable) {
            noti.scheduleVisualNotificationRefresh();
            return;
        }
        final CurrentDisplaySource.Snapshot current = resolveNotificationCurrentSnapshot();
        if (current == null || !NotificationRefreshPolicy.isFresh(
                current.getTimeMillis(), System.currentTimeMillis(), glucosetimeout))
            return;
        // Keep a fallback loss notification until there is actually a reading to
        // replace it with; a restart must not silently erase a still-active outage.
        noti.notificationManager.cancel(signalLossNotificationId);
        noti.postForegroundGlucoseNotification(
                FOREGROUND_GLUCOSE_NOTIFICATION_KIND,
                current.getPrimaryValue(),
                format(usedlocale, glucoseformat, current.getPrimaryValue()),
                toLegacyGlucose(current), true);
    }

    void normalglucose(notGlucose strgl, float gl, float rate, boolean waiting) {
        MainActivity.showmessage = null;
        var act = MainActivity.thisone;
        if (act != null)
            act.cancelglucosedialog();
        final String message = format(usedlocale, glucoseformat, gl);
        {
            if (doLog) {
                Log.i(LOG_ID, "normalglucose waiting=" + waiting);
            }
            ;
        }
        ;
        if (waiting) {
            updateForegroundGlucoseNotification(FOREGROUND_GLUCOSE_NOTIFICATION_KIND, gl, strgl);
        }

        else if (!isWearable) {
            {
                if (doLog) {
                    Log.i(LOG_ID, "arrowglucosenotification  alertwatch=" + alertwatch + " showalways=" + showalways);
                }
                ;
            }
            ;
            if (showalways || alertwatch) {
                arrowglucosenotification(FOREGROUND_GLUCOSE_NOTIFICATION_KIND, gl, message, strgl,
                        GLUCOSENOTIFICATION,
                        !alertwatch);
            } else {
                if (hasvalue) {
                    if (keeprunning.started)
                        novalue();
                    else {
                        notificationManager.cancel(glucosenotificationid);
                        forgetPublishedOngoingContent();
                        notificationChartsDeferred = false;
                    }
                }
            }
        } else {
            final var ongoing = OngoingNotificationAccess.get();
            if (ongoing != null) ongoing.updateStatus(Applic.app, glucosenotificationid);
            notificationManager.cancel(signalLossNotificationId);
            notificationManager.cancel(glucosealarmid);
        }
    }

    NotificationManager notificationManager;

    // private static boolean isalarm=false;
    private static Runnable runstopalarm = null;
    private static ScheduledFuture<?> stopschedule = null;
    private static final long RETRY_RESHOW_GAP_MS = 10_000L;
    private static final long ALERT_EFFECT_START_GAP_MS = 750L;
    private static final Object retrySessionLock = new Object();
    private static final Object alertEffectLock = new Object();
    private static ScheduledFuture<?> retrySessionSchedule = null;
    private static AlertRetrySession activeRetrySession = null;
    private static long retryGeneration = 0;
    private static final java.util.Map<Integer, Long> initialDeliveryGenerations = new java.util.HashMap<>();
    private static long initialDeliveryEpoch = 0;
    private static volatile int presentedStandardAlertKind = -1;
    private static volatile boolean presentedCustomAlert = false;
    private static volatile String presentedCustomAlertId;
    private static volatile boolean alarmUiVisible = false;
    private static final long ALARM_WINDOW_CONFIRM_MS = 2000L;
    private static final Handler alarmWindowCheckHandler = new Handler(Looper.getMainLooper());
    private static volatile int alarmWindowCheckGeneration = 0;
    private static ScheduledFuture<?> delayedAlertEffectSchedule = null;
    private static long delayedAlertEffectGeneration = 0L;
    private static int delayedAlertEffectPriority = Integer.MIN_VALUE;
    private static AlertSoundHandle delayedAlertSoundHandle = null;
    private static long nextAlertEffectStartAllowedMs = 0L;
    private static long manualEffectBypassUntilMs = 0L;
    // "Vibrate first, audio after N seconds": the scheduled audible-alarm start.
    // Distinct from the anti-overlap debounce above; cancelled on any stop.
    private static ScheduledFuture<?> delayedSoundSchedule = null;
    private static long delayedSoundGeneration = 0L;

    private static final class AlertRetrySession {
        int kind;
        float glucoseValue;
        notGlucose glucoseSnapshot;
        String message;
        String notificationType;
        long lastFireStartedAtMs;
        int retriesUsed;

        AlertRetrySession(int kind, float glucoseValue, notGlucose glucoseSnapshot, String message,
                String notificationType, long lastFireStartedAtMs) {
            this.kind = kind;
            this.glucoseValue = glucoseValue;
            this.glucoseSnapshot = glucoseSnapshot;
            this.message = message;
            this.notificationType = notificationType;
            this.lastFireStartedAtMs = lastFireStartedAtMs;
            this.retriesUsed = 0;
        }

        void updateFrom(int kind, float glucoseValue, notGlucose glucoseSnapshot, String message,
                String notificationType) {
            this.kind = kind;
            this.glucoseValue = glucoseValue;
            this.glucoseSnapshot = glucoseSnapshot;
            this.message = message;
            this.notificationType = notificationType;
        }
    }

    private static final class AlarmLaunchResult {
        final boolean directStarted;
        final boolean queued;

        AlarmLaunchResult(boolean directStarted, boolean queued) {
            this.directStarted = directStarted;
            this.queued = queued;
        }

        boolean startedOrQueued() {
            return directStarted || queued;
        }
    }

    private static notGlucose copyGlucoseSnapshot(notGlucose glucose, float fallbackValue) {
        if (glucose == null) {
            return new notGlucose(System.currentTimeMillis(), String.valueOf(fallbackValue), Float.NaN, 0);
        }
        return new notGlucose(glucose.time, glucose.value, glucose.rate, glucose.sensorgen2);
    }

    private static String alarmDisplayGlucoseValue(float glvalue, notGlucose glucose) {
        final String glucoseFormat = pureglucoseformat != null ? pureglucoseformat : "%.1f";
        return AlertDisplayText.alarmDisplayValue(
                glvalue,
                glucose != null ? glucose.value : null,
                v -> format(usedlocale, glucoseFormat, v));
    }

    private static String resolveNotificationSensorSerial() {
        return NotificationHistorySource.resolveSensorSerial(resolvePrimarySensorName());
    }

    private static String resolveNotificationStatusText(String activeSensorSerial, String fallbackStatus) {
        try {
            if (CloneSensorRegistry.isCloneSensor(activeSensorSerial)) {
                final CloneTransport transport = CloneTransportPresentation.sensorTransport(
                        CloneSensorRegistry.liveTransportForSensor(activeSensorSerial));
                return app.getString(CloneTransportPresentation.statusTextRes(transport));
            }
            final var managedSnapshot = ManagedSensorRuntime.resolveUiSnapshot(activeSensorSerial, activeSensorSerial);
            if (managedSnapshot != null) {
                final String detailed = ManagedSensorStatusPolicy.collapseSummaryStatus(managedSnapshot.getDetailedStatus());
                if (!detailed.isEmpty()) {
                    return detailed;
                }
                final String subtitle = ManagedSensorStatusPolicy.collapseSummaryStatus(managedSnapshot.getSubtitleStatus());
                if (!subtitle.isEmpty()) {
                    return subtitle;
                }
                return "";
            }
        } catch (Throwable th) {
            Log.stack(LOG_ID, "resolveNotificationStatusText", th);
        }
        // Raw GATT codes ("Status=147") are diagnostics for the bluediag
        // screen, not something to surface in the notification.
        if (fallbackStatus == null || fallbackStatus.startsWith("Status="))
            return "";
        return fallbackStatus;
    }

    private static CurrentDisplaySource.Snapshot resolveNotificationCurrentSnapshot() {
        return resolveNotificationCurrentSnapshot(resolveNotificationSensorSerial());
    }

    private static CurrentDisplaySource.Snapshot resolveNotificationCurrentSnapshot(String activeSensorSerial) {
        try {
            return CurrentDisplaySource.resolveCurrent(glucosetimeout, activeSensorSerial);
        } catch (Throwable th) {
            Log.stack(LOG_ID, "resolveNotificationCurrentSnapshot", th);
            return null;
        }
    }

    /**
     * The main line of the last {@code spanMs}, for the alarm window's trace. Resolved by the
     * same builder as the notification chart, from the same inputs (primary and selected
     * peers), so the alarm cannot draw a curve the chart never showed. Only points the model
     * draws as the main line are taken, from whichever series owned the minute: after a
     * sensor switch the trace follows the former main sensor where the record says it was
     * main, and never passes the current sensor's secondary history off as the main line.
     * Empty when nothing is recorded.
     */
    public static List<tk.glucodata.chart.ChartPointModel> alarmTracePoints(long spanMs) {
        try {
            final long startT = System.currentTimeMillis() - spanMs;
            final boolean isMmol = Applic.unit == 1;
            final String serial = resolveNotificationSensorSerial();
            if (serial == null || serial.isEmpty()) {
                return java.util.Collections.emptyList();
            }
            final CurrentDisplaySource.Snapshot current = resolveNotificationCurrentSnapshot(serial);
            List<GlucosePoint> points = NotificationHistorySource.getDisplayHistory(startT, isMmol, serial);
            points = DisplayTrendSource.augmentHistory(points, current, serial, startT);
            final int viewMode = current != null ? current.getViewMode() : resolveSensorViewMode(serial);
            final java.util.List<NotificationChartDrawer.PeerSeries> peers = NotificationMultiSensorSource.peerSeries(
                    NotificationMultiSensorSource.peerCurrents(glucosetimeout, serial), startT, isMmol);
            final tk.glucodata.chart.HistoryChartModel model = NotificationChartModelSource.build(
                    Applic.app, points, serial, viewMode,
                    NightscoutCalibration.hasCalibrationForViewMode(serial, viewMode), peers, startT);
            if (model == null) {
                return java.util.Collections.emptyList();
            }
            // Primary first, so where two series both claim a minute the selected sensor wins;
            // shared run-boundary points collapse onto one timestamp.
            final java.util.TreeMap<Long, tk.glucodata.chart.ChartPointModel> main = new java.util.TreeMap<>();
            final java.util.ArrayList<tk.glucodata.chart.ChartSeriesModel> series = new java.util.ArrayList<>();
            if (model.getPrimary() != null) series.add(model.getPrimary());
            series.addAll(model.getPeers());
            for (tk.glucodata.chart.ChartSeriesModel s : series) {
                for (tk.glucodata.chart.ChartRun run : s.getRuns()) {
                    for (tk.glucodata.chart.ChartPointModel point : run.getPoints()) {
                        if (point.getLook() != tk.glucodata.chart.ChartLook.MAIN) continue;
                        if (point.getTimestamp() < startT) continue;
                        if (!Float.isFinite(point.getValue()) || point.getValue() <= 0.1f) continue;
                        main.putIfAbsent(point.getTimestamp(), point);
                    }
                }
            }
            return new java.util.ArrayList<>(main.values());
        } catch (Throwable th) {
            Log.stack(LOG_ID, "alarmTracePoints", th);
            return java.util.Collections.emptyList();
        }
    }

    /**
     * The rate a test alarm carries: the one the current reading shows, so a test draws the
     * arrow a real alarm would draw now. NaN when nothing is current; the window then reads
     * the rate itself, as it does for a real alarm.
     */
    private static float currentAlarmRate() {
        final CurrentDisplaySource.Snapshot current = resolveNotificationCurrentSnapshot();
        if (current != null && Float.isFinite(current.getRate())) {
            return current.getRate();
        }
        try {
            final strGlucose latest = Natives.lastglucose();
            if (latest != null && Float.isFinite(latest.rate)) {
                return latest.rate;
            }
        } catch (Throwable th) {
            if (doLog) {
                Log.i(LOG_ID, "currentAlarmRate latest lookup failed: " + th);
            }
        }
        return Float.NaN;
    }

    private static long latestNotificationTimestamp(List<GlucosePoint> historyPoints) {
        if (historyPoints == null || historyPoints.isEmpty()) {
            return 0L;
        }
        final GlucosePoint latest = historyPoints.get(historyPoints.size() - 1);
        return latest != null ? latest.timestamp : 0L;
    }

    private static DisplayDataState.Status resolveNotificationDataState(
            CurrentDisplaySource.Snapshot current,
            List<GlucosePoint> historyPoints,
            String activeSensorSerial) {
        return DisplayDataState.resolve(
                activeSensorSerial != null && !activeSensorSerial.isEmpty(),
                current != null ? current.getTimeMillis() : 0L,
                latestNotificationTimestamp(historyPoints));
    }

    private static notGlucose toLegacyGlucose(CurrentDisplaySource.Snapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        return new notGlucose(
                snapshot.getTimeMillis(),
                snapshot.getPrimaryStr(),
                snapshot.getRate(),
                snapshot.getSensorGen());
    }

    private static boolean isScreenInteractive() {
        try {
            final PowerManager powerManager = (PowerManager) Applic.app.getSystemService(Context.POWER_SERVICE);
            return powerManager != null && powerManager.isInteractive();
        } catch (Throwable th) {
            Log.stack(LOG_ID, "isScreenInteractive", th);
            return true;
        }
    }

    private boolean isScreenOffChartPauseEnabled() {
        return Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
                .getBoolean("notification_chart_pause_screen_off", false);
    }

    private volatile boolean notificationChartsDeferred;

    private boolean canRenderNotificationCharts(boolean chartsEnabled) {
        if (isWearable || !isScreenOffChartPauseEnabled()) {
            notificationChartsDeferred = false;
            return chartsEnabled;
        }
        final boolean interactive = isScreenInteractive();
        notificationChartsDeferred = chartsEnabled && !interactive;
        return chartsEnabled && interactive;
    }

    private final BroadcastReceiver screenOnReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent != null ? intent.getAction() : null;
            try {
                if (Intent.ACTION_TIME_CHANGED.equals(action)
                        || Intent.ACTION_TIMEZONE_CHANGED.equals(action)
                        || Intent.ACTION_DATE_CHANGED.equals(action)) {
                    // A clock jump can flip freshness with no incoming reading.
                    if (isWearable || !shouldKeepForegroundGlucoseNotification()) {
                        return;
                    }
                    scheduleVisualNotificationRefresh();
                    return;
                }
                if (!Intent.ACTION_SCREEN_ON.equals(action) || !isScreenInteractive()
                        || !shouldKeepForegroundGlucoseNotification()) {
                    return;
                }
                if (notificationChartsDeferred) {
                    notificationChartsDeferred = false;
                    // Visual-only reconciliation; alertwatch delivery remains on the genuine
                    // reading path.
                    scheduleVisualNotificationRefresh();
                    return;
                }
                // Charts were not deferred, but the content still ages while the screen is
                // off: reconcile freshness. When the displayed reading is unchanged and
                // still fresh this only re-arms the deadline instead of reposting.
                reconcileFreshnessAfterScreenOn();
            } catch (Throwable th) {
                Log.stack(LOG_ID, "screenOnReceiver", th);
            }
        }
    };

    /** Screen-on freshness check when no chart work was deferred. Never reposts for an
     * unchanged fresh reading; a stale or changed reading gets a full visual refresh. */
    private void reconcileFreshnessAfterScreenOn() {
        if (isWearable || !shouldKeepForegroundGlucoseNotification() || !shouldPresentForegroundGlucose()) {
            return;
        }
        final String activeSensorSerial;
        final CurrentDisplaySource.Snapshot resolved;
        try {
            activeSensorSerial = resolveNotificationSensorSerial();
            resolved = resolveNotificationCurrentSnapshot(activeSensorSerial);
        } catch (Throwable th) {
            Log.stack(LOG_ID, "screenOnFreshnessResolve", th);
            return;
        }
        final long now = System.currentTimeMillis();
        final CurrentDisplaySource.Snapshot effective = effectiveDisplaySnapshot(
                resolved, activeSensorSerial);
        if (effective != null && !signalLossActive
                && NotificationMultiSensorSource.selectedSensorIds(activeSensorSerial).size() <= 1
                && NotificationRefreshPolicy.isFresh(effective.getTimeMillis(), now, glucosetimeout)
                && isSameForegroundGlucose(effective)) {
            synchronized (foregroundPublicationLock) {
                armFreshnessDeadlineLocked(foregroundVisualGeneration, effective.getTimeMillis());
            }
            return;
        }
        scheduleVisualNotificationRefresh();
    }

    private final Runnable glucoseRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                if (!isScreenInteractive()) {
                    return;
                }
                synchronized (foregroundPublicationLock) {
                    if (!interactiveRefreshPending) return;
                    interactiveRefreshPending = false;
                    if (!NotificationRefreshPolicy.shouldRunInteractiveFollowUp(pendingDataRefreshAtUptimeMs)) {
                        return;
                    }
                    BatteryTrace.bump("notify.glucose.followup", 20L, "interactive=true");
                    scheduleVisualNotificationRefresh();
                }
            } catch (Throwable th) {
                Log.stack(LOG_ID, "glucoseRefreshRunnable", th);
            }
        }
    };

    /** Renders again once a due periodic update has settled; the render announces it. */
    private final Runnable periodicAnnouncementRunnable = () -> {
        try {
            scheduleVisualNotificationRefresh();
        } catch (Throwable th) {
            Log.stack(LOG_ID, "periodicAnnouncementRunnable", th);
        }
    };

    private void schedulePeriodicAnnouncement() {
        glucoseRefreshHandler.removeCallbacks(periodicAnnouncementRunnable);
        glucoseRefreshHandler.postDelayed(periodicAnnouncementRunnable,
                PeriodicGlucoseUpdates.settleRemainingMillis() + 50L);
    }

    private final Runnable dataChangedGlucoseRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                synchronized (foregroundPublicationLock) {
                    if (pendingDataRefreshAtUptimeMs == 0L) return;
                    pendingDataRefreshAtUptimeMs = 0L;
                    scheduleVisualNotificationRefresh(true);
                }
            } catch (Throwable th) {
                Log.stack(LOG_ID, "dataChangedGlucoseRefreshRunnable", th);
            }
        }
    };

    private boolean shouldKeepForegroundGlucoseNotification() {
        return !isWearable && (showalways || alertwatch
                || (keeprunning.started && keeprunning.theservice != null));
    }

    private boolean shouldPresentForegroundGlucose() {
        return showalways || alertwatch;
    }

    private boolean isSameForegroundGlucose(CurrentDisplaySource.Snapshot current) {
        if (current == null || current.getTimeMillis() <= 0L) {
            return false;
        }
        return lastForegroundGlucoseTimeMs == current.getTimeMillis()
                && Float.compare(lastForegroundGlucoseValue, current.getPrimaryValue()) == 0
                && Float.compare(lastForegroundGlucoseRate, current.getRate()) == 0;
    }

    public static void scheduleDataChangedRefresh() {
        final Notify noti = onenot;
        if (noti == null) {
            return;
        }
        noti.scheduleDataChangedNotificationRefresh();
    }

    private void scheduleDataChangedNotificationRefresh() {
        if (!shouldKeepForegroundGlucoseNotification()) {
            return;
        }
        final long now = android.os.SystemClock.uptimeMillis();
        synchronized (foregroundPublicationLock) {
            final long due = NotificationRefreshPolicy.boundedDebounceAt(
                    pendingDataRefreshAtUptimeMs, now, DATA_CHANGED_NOTIFICATION_REFRESH_DELAY_MS);
            if (pendingDataRefreshAtUptimeMs != 0L) {
                return;
            }
            pendingDataRefreshAtUptimeMs = due;
            glucoseRefreshHandler.postDelayed(dataChangedGlucoseRefreshRunnable, Math.max(0L, due - now));
        }
    }

    private final Runnable statusChangedRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                synchronized (foregroundPublicationLock) {
                    if (pendingStatusRefreshAtUptimeMs == 0L) return;
                    pendingStatusRefreshAtUptimeMs = 0L;
                    scheduleVisualNotificationRefresh(true);
                }
            } catch (Throwable th) {
                Log.stack(LOG_ID, "statusChangedRefreshRunnable", th);
            }
        }
    };

    public static void refreshAfterDisplaySourcesChanged() {
        final Notify notify = onenot;
        if (notify != null && !isWearable) notify.scheduleVisualNotificationRefresh();
    }

    public static void scheduleStatusChangedRefresh() {
        final Notify noti = onenot;
        if (noti == null || isWearable) {
            return;
        }
        noti.scheduleStatusChangedNotificationRefresh();
    }

    /** Status events coalesce like data events: the first deadline wins so a busy
     * sensor cannot postpone the refresh forever. */
    private void scheduleStatusChangedNotificationRefresh() {
        if (!shouldKeepForegroundGlucoseNotification()) {
            return;
        }
        final long now = android.os.SystemClock.uptimeMillis();
        synchronized (foregroundPublicationLock) {
            final long due = NotificationRefreshPolicy.boundedDebounceAt(
                    pendingStatusRefreshAtUptimeMs, now, DATA_CHANGED_NOTIFICATION_REFRESH_DELAY_MS);
            if (pendingStatusRefreshAtUptimeMs != 0L) {
                return;
            }
            pendingStatusRefreshAtUptimeMs = due;
            glucoseRefreshHandler.postDelayed(statusChangedRefreshRunnable, Math.max(0L, due - now));
        }
    }

    private final Runnable visualRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            final long generation;
            final Service capturedService;
            final boolean reusable;
            synchronized (foregroundPublicationLock) {
                if (!visualRefreshPending) return;
                visualRefreshPending = false;
                generation = pendingVisualGeneration;
                capturedService = pendingVisualService;
                reusable = pendingVisualReusable;
            }
            try {
                reconcileOngoingPhoneNotification(generation, capturedService, reusable);
            } catch (Throwable th) {
                Log.stack(LOG_ID, "visualRefreshRunnable", th);
            }
        }
    };

    private void scheduleVisualNotificationRefresh() {
        scheduleVisualNotificationRefresh(false);
    }

    /**
     * @param reusable a data or status event asked, so what is shown may stay when nothing
     *                 drawn changed. Everything else (settings, journal, freshness, screen on)
     *                 always draws: not all of its inputs are part of the comparison.
     */
    private void scheduleVisualNotificationRefresh(boolean reusable) {
        if (!shouldKeepForegroundGlucoseNotification()) {
            cancelOngoingNotificationRefreshes();
            return;
        }
        synchronized (foregroundPublicationLock) {
            ++foregroundVisualGeneration;
            publicationRetryGeneration = 0L;
            publicationRetryService = null;
            glucoseRefreshHandler.removeCallbacks(failedPublicationRetryRunnable);
            // Coalesce: at most one visual task is queued. The pending task always
            // renders the latest generation, so continuous events cannot starve the
            // refresh and a superseded task never performs duplicate heavy chart work.
            pendingVisualGeneration = foregroundVisualGeneration;
            pendingVisualService = keeprunning.theservice;
            if (visualRefreshPending) {
                pendingVisualReusable &= reusable;
                return;
            }
            visualRefreshPending = true;
            pendingVisualReusable = reusable;
            glucoseRefreshHandler.post(visualRefreshRunnable);
        }
    }

    private void reconcileOngoingPhoneNotification(long generation, Service capturedService, boolean reusable) {
        if (isWearable) {
            return;
        }
        if (glucoseStatusDisabled && signalLossActive) {
            synchronized (foregroundPublicationLock) {
                notificationManager.cancel(glucosenotificationid);
                forgetPublishedContentLocked();
            }
        }
        if (!shouldKeepForegroundGlucoseNotification()) {
            return;
        }
        synchronized (foregroundPublicationLock) {
            if (generation != foregroundVisualGeneration) {
                // Superseded before any heavy work: a newer schedule (or a genuine
                // publication) owns the next render.
                return;
            }
        }
        final long calibrationRevision = CalibrationAccess.getRevision();
        final String activeSensorSerial;
        final CurrentDisplaySource.Snapshot resolved;
        try {
            activeSensorSerial = resolveNotificationSensorSerial();
            resolved = resolveNotificationCurrentSnapshot(activeSensorSerial);
        } catch (Throwable th) {
            Log.stack(LOG_ID, "reconcileResolve", th);
            return;
        }
        if ((activeSensorSerial == null || activeSensorSerial.isEmpty()) && capturedService == null) {
            synchronized (foregroundPublicationLock) {
                if (generation != foregroundVisualGeneration || keeprunning.theservice != null) return;
                notificationManager.cancel(glucosenotificationid);
                forgetPublishedContentLocked();
                lastDisplayedGlucoseSnapshot = null;
                cancelOngoingNotificationRefreshes();
            }
            return;
        }
        final long now = System.currentTimeMillis();
        // The resolver may return null while the last displayed reading is still valid
        // (e.g. a transient miss); retain it when the same sensor and view mode still
        // permit display. Never present no-sensor data as a current reading.
        final CurrentDisplaySource.Snapshot effective = effectiveDisplaySnapshot(resolved, activeSensorSerial);
        final boolean primaryLost = signalLossActive;
        final boolean presentGlucose = shouldPresentForegroundGlucose();
        final var peers = presentGlucose
                ? NotificationMultiSensorSource.peerCurrents(glucosetimeout, activeSensorSerial)
                : java.util.Collections.<NotificationMultiSensorSource.PeerCurrent>emptyList();
        if (presentGlucose) {
            final boolean primaryFresh = !primaryLost && effective != null
                    && NotificationRefreshPolicy.isFresh(effective.getTimeMillis(), now, glucosetimeout);
            final var peer = primaryFresh ? null : firstLivePeer(peers);
            final var shown = primaryFresh ? effective : peer != null ? peer.snapshot : null;
            if (shown != null) {
                final GlucoseNotificationContent content;
                try {
                    content = renderOngoingReading(shown, peers, peer, activeSensorSerial, reusable);
                } catch (Throwable th) {
                    Log.stack(LOG_ID, "reconcileRender", th);
                    return;
                }
                if (publishVisualNotification(generation, capturedService, content.notification,
                        primaryFresh ? shown : null, calibrationRevision, content.freshnessReadingMillis,
                        content.fingerprint, content.inputsFingerprint)) {
                    PeriodicGlucoseUpdates.commitAnnouncement(content.announcedReadingMillis);
                } else {
                    PeriodicGlucoseUpdates.releaseAnnouncement(content.announcedReadingMillis);
                }
                return;
            }
        }
        final var unavailableSlots = unavailableNotificationSlots(activeSensorSerial, effective, peers);
        final boolean showStale = unavailableSlots == null && !primaryLost && presentGlucose && effective != null
                && !NotificationRefreshPolicy.isFresh(effective.getTimeMillis(), now, glucosetimeout);
        final CharSequence status = unavailableSlots != null ? app.getString(R.string.no_data_available)
                : showStale ? foregroundStaleReadingStatus(effective.getTimeMillis())
                : notificationUnavailableStatus(activeSensorSerial, effective, primaryLost);
        final Notification statusNotification = showStale ? makeStaleReadingNotification(effective)
                : makeRestoreStatusNotification(status, unavailableSlots);
        publishVisualNotification(generation, capturedService, statusNotification, null, calibrationRevision, 0L,
                new NotificationFingerprint().add("status").add(status)
                        .add(showStale ? effective.getTimeMillis() : 0L)
                        .add(showStale ? staleReadingBody(effective) : unavailableSlots).value(), 0L);
    }

    private static NotificationMultiSensorSource.PeerCurrent firstLivePeer(
            List<NotificationMultiSensorSource.PeerCurrent> peers) {
        for (var peer : peers) {
            if (peer.snapshot != null) return peer;
        }
        return null;
    }

    private GlucoseNotificationContent renderOngoingReading(CurrentDisplaySource.Snapshot shown,
            List<NotificationMultiSensorSource.PeerCurrent> peers,
            NotificationMultiSensorSource.PeerCurrent displayedPeer, String primarySerial, boolean reusable) {
        return renderGlucoseNotification(FOREGROUND_GLUCOSE_NOTIFICATION_KIND,
                shown.getPrimaryValue(), shown.getPrimaryStr(), toLegacyGlucose(shown),
                GLUCOSENOTIFICATION, true, shown, true, reusable, peers, displayedPeer, primarySerial);
    }

    private String notificationUnavailableStatus(String serial, CurrentDisplaySource.Snapshot snapshot,
            boolean primaryLost) {
        if (serial == null || serial.isEmpty()) return app.getString(R.string.no_sensors_connected);
        if (primaryLost && !glucoseStatusDisabled) return signalLossStatus(signalLossLastReadingMillis);

        final long latest = latestNotificationReadingMillis(serial, snapshot);
        if (latest > 0L && !NotificationRefreshPolicy.isFresh(latest, System.currentTimeMillis(), glucosetimeout)) {
            return foregroundStaleReadingStatus(latest);
        }

        String legacyStatus = "";
        for (var callback : SensorBluetooth.mygatts()) {
            if (SensorIdentity.matches(callback.SerialNumber, serial)) {
                legacyStatus = callback.getinfo();
                break;
            }
        }
        final String status = resolveNotificationStatusText(serial, legacyStatus);
        return status.isEmpty() ? app.getString(R.string.sensor_waiting_for_reading) : status;
    }

    private long latestNotificationReadingMillis(String serial, CurrentDisplaySource.Snapshot snapshot) {
        if (serial == null || serial.isEmpty()) return 0L;
        long latest = snapshot != null ? snapshot.getTimeMillis() : 0L;
        final var retained = lastDisplayedGlucoseSnapshot;
        if (retained != null && SensorIdentity.matches(serial, retained.getSensorId())) {
            latest = Math.max(latest, retained.getTimeMillis());
        }
        return NotificationMultiSensorSource.latestReadingMillis(serial, latest);
    }

    private static String foregroundStaleReadingStatus(long readingMillis) {
        return SensorReadingAge.timestampStatus(Applic.getContext(), readingMillis);
    }

    private String unavailableNotificationValue(long readingMillis) {
        return NotificationMultiSensorSource.unavailableTimestampValue(app, readingMillis);
    }

    private CharSequence unavailableNotificationSlots(String serial, CurrentDisplaySource.Snapshot primary,
            List<NotificationMultiSensorSource.PeerCurrent> peers) {
        if (peers.isEmpty() || serial == null || serial.isEmpty()) return null;
        final long primaryTime = latestNotificationReadingMillis(serial, primary);
        boolean hasReading = primaryTime > 0L;
        final var slots = new java.util.ArrayList<NotificationChartDrawer.ValueItem>();
        slots.add(new NotificationChartDrawer.ValueItem(
                unavailableNotificationValue(primaryTime), 0, Float.NaN));
        for (var peer : peers) {
            final long peerTime = peer.latestTimestampMillis;
            hasReading |= peerTime > 0L;
            slots.add(new NotificationChartDrawer.ValueItem(
                    unavailableNotificationValue(peerTime), peer.colorArgb, Float.NaN));
        }
        return hasReading ? coloredUnavailableNotificationSlots(slots) : null;
    }

    /** Retained last real snapshot when the resolver transiently returns null. Returns
     * null when there is no sensor (never present no-sensor data as a reading) or when
     * the retained sensor/mode no longer matches. */
    private CurrentDisplaySource.Snapshot effectiveDisplaySnapshot(
            CurrentDisplaySource.Snapshot resolved, String activeSensorSerial) {
        if (activeSensorSerial == null || activeSensorSerial.isEmpty()) {
            return null;
        }
        if (resolved != null && resolved.getTimeMillis() > 0L) {
            final String resolvedSerial = resolved.getSensorId();
            if (SensorIdentity.matches(resolvedSerial, activeSensorSerial)
                    && resolved.isMmol() == (Applic.unit == 1)) {
                return resolved;
            }
            return null;
        }
        final CurrentDisplaySource.Snapshot retained = lastDisplayedGlucoseSnapshot;
        if (retained == null || retained.getTimeMillis() <= 0L
                || lastDisplayedCalibrationRevision != CalibrationAccess.getRevision()) {
            return null;
        }
        try {
            final int currentMode = CurrentDisplaySource.resolveViewModeForSensor(activeSensorSerial);
            if (!NotificationRefreshPolicy.matchesRetainedDisplay(
                    activeSensorSerial, retained.getSensorId(), Applic.unit == 1,
                    retained.isMmol(), currentMode, retained.getViewMode())) {
                return null;
            }
        } catch (Throwable th) {
            Log.stack(LOG_ID, "retainedViewMode", th);
            return null;
        }
        // A fresh retained reading is presented as fresh (not relabelled stale merely
        // because the resolver missed once); a genuinely aged one falls through to the
        // quiet stale status via the caller.
        return retained;
    }

    /**
     * @param fingerprint content hash of {@code notification}, 0 when unknown. A deferred
     *                    refresh whose content equals what this owner already shows is
     *                    not reposted: listener apps would see every repost as an update
     *                    (#645). Everything else about a successful publication still
     *                    happens, including the freshness deadline.
     * @param notification null when the render stopped early because its inputs are the
     *                     ones already shown
     * @param inputsFingerprint hash of what {@code notification} is drawn from, 0 when unknown
     * @return whether {@code notification} is what the phone shows now
     */
    private boolean publishVisualNotification(long generation, Service capturedService,
            Notification notification, CurrentDisplaySource.Snapshot freshSnapshot, long calibrationRevision,
            long freshnessReadingMillis,
            long fingerprint,
            long inputsFingerprint) {
        synchronized (foregroundPublicationLock) {
            if (generation != foregroundVisualGeneration || !shouldKeepForegroundGlucoseNotification()) {
                return false;
            }
            if (capturedService != keeprunning.theservice) {
                // A newer service epoch owns the surface; never overwrite it.
                return false;
            }
            final boolean unchanged = notification == null
                    ? NotificationRefreshPolicy.isUnchangedPublication(
                            inputsFingerprint, publishedInputsFingerprint, capturedService, publishedContentOwner)
                    : NotificationRefreshPolicy.isUnchangedPublication(
                            fingerprint, publishedContentFingerprint, capturedService, publishedContentOwner);
            if (notification == null && !unchanged) {
                // What the render compared itself with was replaced meanwhile: draw for real.
                scheduleVisualNotificationRefresh();
                return false;
            }
            try {
                if (unchanged) {
                    if (doLog) {
                        Log.i(LOG_ID, "publishVisual: content unchanged, not reposted");
                    }
                } else {
                    publishedContentFingerprint = 0L;
                    publishedInputsFingerprint = 0L;
                    if (keeprunning.theservice != null) {
                        keeprunning.theservice.startForeground(glucosenotificationid, notification);
                    } else {
                        notificationManager.notify(glucosenotificationid, notification);
                    }
                    publishedContentFingerprint = fingerprint;
                    publishedContentOwner = capturedService;
                    recordPublishedInputsLocked(inputsFingerprint);
                }
            } catch (Throwable th) {
                // Publication failure marks nothing as rendered: the last displayed
                // snapshot and deadline are untouched. One delayed retry is allowed
                // for this generation; it cannot spin if publication keeps failing.
                Log.stack(LOG_ID, "publishVisual", th);
                scheduleFailedPublicationRetryLocked(generation, capturedService);
                return false;
            }
            publicationRetryGeneration = 0L;
            publicationRetryService = null;
            glucoseRefreshHandler.removeCallbacks(failedPublicationRetryRunnable);
            if (startupPendingService == capturedService) {
                startupPendingTicket = 0L;
                startupPendingService = null;
            }
            if (freshSnapshot != null) {
                lastDisplayedGlucoseSnapshot = freshSnapshot;
                lastDisplayedCalibrationRevision = calibrationRevision;
            }
            if (freshnessReadingMillis > 0L) {
                armFreshnessDeadlineLocked(generation, freshnessReadingMillis);
            } else {
                glucoseRefreshHandler.removeCallbacks(freshnessDeadlineRefreshRunnable);
            }
            return true;
        }
    }

    private void scheduleFailedPublicationRetryLocked(long generation, Service service) {
        if (generation != foregroundVisualGeneration || service != keeprunning.theservice) return;
        if (generation == 0L) generation = ++foregroundVisualGeneration;
        if (NotificationRefreshPolicy.shouldSchedulePublicationRetry(publicationRetryGeneration, generation)) {
            publicationRetryGeneration = generation;
            publicationRetryService = service;
            glucoseRefreshHandler.removeCallbacks(failedPublicationRetryRunnable);
            glucoseRefreshHandler.postDelayed(failedPublicationRetryRunnable, FAILED_NOTIFICATION_RETRY_DELAY_MS);
        }
    }

    private final Runnable failedPublicationRetryRunnable = new Runnable() {
        @Override
        public void run() {
            final long generation;
            final Service service;
            synchronized (foregroundPublicationLock) {
                generation = publicationRetryGeneration;
                service = publicationRetryService;
                publicationRetryService = null;
                if (generation == 0L || generation != foregroundVisualGeneration
                        || service != keeprunning.theservice) {
                    publicationRetryGeneration = 0L;
                    return;
                }
            }
            reconcileOngoingPhoneNotification(generation, service, false);
        }
    };

    private final Runnable freshnessDeadlineRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (foregroundPublicationLock) {
                if (freshnessDeadlineGeneration == 0L
                        || freshnessDeadlineGeneration != foregroundVisualGeneration
                        || freshnessDeadlineService != keeprunning.theservice) return;
                freshnessDeadlineGeneration = 0L;
                freshnessDeadlineService = null;
                scheduleVisualNotificationRefresh();
            }
        }
    };

    private void armFreshnessDeadlineLocked(long generation, long displayedReadingMillis) {
        if (generation != foregroundVisualGeneration || !shouldPresentForegroundGlucose()) {
            return;
        }
        glucoseRefreshHandler.removeCallbacks(freshnessDeadlineRefreshRunnable);
        final long delay = NotificationRefreshPolicy.deadlineDelayMs(
                displayedReadingMillis, System.currentTimeMillis(), glucosetimeout);
        freshnessDeadlineGeneration = generation;
        freshnessDeadlineService = keeprunning.theservice;
        glucoseRefreshHandler.postDelayed(freshnessDeadlineRefreshRunnable, Math.max(1L, delay));
    }

    static void cancelOngoingNotificationRefreshes() {
        cancelOngoingNotificationRefreshes(null);
    }

    /** Cancels phone notification work only when {@code owningService} still owns
     * the foreground surface. A null owner is the explicit global/UI cancellation. */
    static void cancelOngoingNotificationRefreshes(Service owningService) {
        final Notify noti = onenot;
        if (noti == null || isWearable) {
            return;
        }
        synchronized (foregroundPublicationLock) {
            if (!NotificationRefreshPolicy.mayCancelForOwner(
                    owningService, keeprunning.theservice)) {
                return;
            }
            ++foregroundVisualGeneration;
            noti.pendingDataRefreshAtUptimeMs = 0L;
            noti.pendingStatusRefreshAtUptimeMs = 0L;
            noti.visualRefreshPending = false;
            noti.interactiveRefreshPending = false;
            noti.freshnessDeadlineGeneration = 0L;
            noti.freshnessDeadlineService = null;
            glucoseRefreshHandler.removeCallbacks(noti.dataChangedGlucoseRefreshRunnable);
            glucoseRefreshHandler.removeCallbacks(noti.statusChangedRefreshRunnable);
            glucoseRefreshHandler.removeCallbacks(noti.visualRefreshRunnable);
            glucoseRefreshHandler.removeCallbacks(noti.freshnessDeadlineRefreshRunnable);
            glucoseRefreshHandler.removeCallbacks(noti.failedPublicationRetryRunnable);
            glucoseRefreshHandler.removeCallbacks(noti.glucoseRefreshRunnable);
            glucoseRefreshHandler.removeCallbacks(storedGlucoseRefresh);
            noti.publicationRetryGeneration = 0L;
            noti.publicationRetryService = null;
        }
    }

    private void scheduleInteractiveNotificationRefresh() {
        if (!isScreenInteractive()) {
            return;
        }
        synchronized (foregroundPublicationLock) {
            interactiveRefreshPending = true;
            glucoseRefreshHandler.removeCallbacks(glucoseRefreshRunnable);
            glucoseRefreshHandler.postDelayed(glucoseRefreshRunnable, INTERACTIVE_NOTIFICATION_REFRESH_DELAY_MS);
        }
    }

    private void postForegroundGlucoseNotification(int kind, float glvalue, String message,
            notGlucose glucose, boolean once) {
        if (isWearable) {
            fornotify(makearrownotification(kind, glvalue, message, glucose, GLUCOSENOTIFICATION, once));
            hasvalue = true;
            return;
        }
        glucoseRefreshHandler.removeCallbacks(glucoseRefreshRunnable);
        final long calibrationRevision = CalibrationAccess.getRevision();
        final CurrentDisplaySource.Snapshot pinned = resolveNotificationCurrentSnapshot();
        final GlucoseNotificationContent content = renderGlucoseNotification(
                kind, glvalue, message, glucose, GLUCOSENOTIFICATION, once, pinned, true);
        final CurrentDisplaySource.Snapshot displayed = content.snapshot;
        final long displayedMillis = displayed != null ? displayed.getTimeMillis() : 0L;
        synchronized (foregroundPublicationLock) {
            try {
                publishPhoneForegroundLocked(content.notification, content.fingerprint, content.inputsFingerprint);
            } catch (RuntimeException failure) {
                PeriodicGlucoseUpdates.releaseAnnouncement(content.announcedReadingMillis);
                scheduleFailedPublicationRetryLocked(foregroundVisualGeneration, keeprunning.theservice);
                throw failure;
            }
            PeriodicGlucoseUpdates.commitAnnouncement(content.announcedReadingMillis);
            hasvalue = true;
            lastForegroundGlucoseTimeMs = displayedMillis;
            lastForegroundGlucoseValue = displayed != null ? displayed.getPrimaryValue() : glvalue;
            lastForegroundGlucoseRate = displayed != null ? displayed.getRate()
                    : glucose != null ? glucose.rate : Float.NaN;
            if (displayed != null) {
                lastDisplayedGlucoseSnapshot = displayed;
                lastDisplayedCalibrationRevision = calibrationRevision;
            }
            armFreshnessDeadlineLocked(foregroundVisualGeneration, content.freshnessReadingMillis);
        }
        GlucoseUpdateBroadcaster.send(Applic.app);
    }

    private static final int MIN_ALERT_DURATION_SECONDS = 1;
    private static final int MAX_ALERT_DURATION_SECONDS = 60;
    private static final int DEFAULT_ALERT_DURATION_SECONDS = 5;

    private static int sanitizeAlarmDurationSeconds(int durationSeconds) {
        if (durationSeconds < MIN_ALERT_DURATION_SECONDS || durationSeconds > MAX_ALERT_DURATION_SECONDS) {
            return DEFAULT_ALERT_DURATION_SECONDS;
        }
        return durationSeconds;
    }

    public static long estimateAlertEffectDurationMs(String soundUri, int kind, boolean sound, boolean flash,
            boolean vibrate, String hapticProfileName, int configuredDurationSeconds) {
        final int sanitizedDurationSeconds = sanitizeAlarmDurationSeconds(configuredDurationSeconds);
        return TimeUnit.SECONDS.toMillis(sanitizedDurationSeconds);
    }

    private static float resolveAlarmRate(float requestedRate) {
        if (Float.isFinite(requestedRate)) {
            return requestedRate;
        }
        // A test used to invent ±1.2 here when nothing was current; it now shows what a real
        // alarm would: the current rate, or no arrow at all.
        return currentAlarmRate();
    }

    private static void cancelRetryScheduleLocked() {
        retryGeneration++;
        if (retrySessionSchedule != null) {
            retrySessionSchedule.cancel(false);
            retrySessionSchedule = null;
        }
    }

    private static void cancelRetrySessionLocked(String reason) {
        if (activeRetrySession != null && doLog) {
            Log.i(LOG_ID, "Cancel retry session kind=" + activeRetrySession.kind + " reason=" + reason);
        }
        if (activeRetrySession != null) {
            cancelQueuedAlarmActivityLaunch(activeRetrySession.kind, null, reason);
        }
        cancelRetryScheduleLocked();
        activeRetrySession = null;
    }

    private static boolean isSameRetryFamily(int firstKind, int secondKind) {
        return firstKind == secondKind
                || (isLowFamilyAlert(firstKind) && isLowFamilyAlert(secondKind))
                || (isHighFamilyAlert(firstKind) && isHighFamilyAlert(secondKind));
    }

    private static long computeRetryDelayMs(AlertRetrySession session, AlertConfig config, long nowMs) {
        final long intervalMs = config.getRetryIntervalMinutes() <= 0
                ? 0L
                : TimeUnit.MINUTES.toMillis(config.getRetryIntervalMinutes());
        if (intervalMs <= 0L) {
            return RETRY_RESHOW_GAP_MS;
        }
        final long dueAtMs = session.lastFireStartedAtMs + intervalMs;
        return Math.max(RETRY_RESHOW_GAP_MS, dueAtMs - nowMs);
    }

    public static int resolveAlertKind(int fallbackKind) {
        synchronized (retrySessionLock) {
            if (activeRetrySession != null) {
                return activeRetrySession.kind;
            }
        }
        return lastalarm >= 0 ? lastalarm
                : presentedStandardAlertKind >= 0 ? presentedStandardAlertKind : fallbackKind;
    }

    public static void refreshRetryReading(int kind, float glucoseValue, float rate, String message, long readingTimeMs) {
        synchronized (retrySessionLock) {
            if (activeRetrySession == null || activeRetrySession.kind != kind) return;
            final notGlucose snapshot = copyGlucoseSnapshot(activeRetrySession.glucoseSnapshot, glucoseValue);
            snapshot.time = readingTimeMs;
            snapshot.value = format(usedlocale, pureglucoseformat, glucoseValue);
            snapshot.rate = rate;
            activeRetrySession.updateFrom(kind, glucoseValue, snapshot, message, activeRetrySession.notificationType);
        }
    }

    public static void cancelRetrySession(int kind, String reason) {
        synchronized (retrySessionLock) {
            // A first delivery may be queued before its retry session exists.
            initialDeliveryGenerations.merge(kind, 1L, Long::sum);
            if (activeRetrySession != null && activeRetrySession.kind == kind) {
                cancelRetrySessionLocked(reason);
            }
        }
    }

    public static void resolveStandardAlert(int kind, String reason) {
        cancelRetrySession(kind, reason);
        runOnAlertThread(() -> {
            if (!isCurrentStandardAlert(kind)) return;
            cancelQueuedAlarmActivityLaunch(kind, null, reason);
            stopalarmnotsend(false);
            cancelAlertNotification();
            tk.glucodata.ui.AlarmActivityAccess.INSTANCE.acknowledge(kind);
        });
    }

    public static void cancelCurrentRetrySession(String reason) {
        synchronized (retrySessionLock) {
            initialDeliveryEpoch++;
            cancelRetrySessionLocked(reason);
        }
    }

    public static void cancelAlertNotification() {
        presentedStandardAlertKind = -1;
        presentedCustomAlert = false;
        presentedCustomAlertId = null;
        supersedeAlarmWindowFallback();
        if (onenot != null && onenot.notificationManager != null) {
            onenot.notificationManager.cancel(isWearable ? wearGlucoseAlertId : glucosealarmid);
        }
    }

    public static void acknowledgeCurrentAlert() {
        acknowledgeCurrentAlert(null);
    }

    public static void acknowledgeCurrentAlert(String customAlertId) {
        final String id = customAlertId != null ? customAlertId : presentedCustomAlertId;
        final int kind = presentedStandardAlertKind >= 0 ? presentedStandardAlertKind : resolveAlertKind(-1);
        tk.glucodata.alerts.AlertActions.handle(kind, id);
    }

    public static boolean isPresentedStandardAlert(int kind) {
        return presentedStandardAlertKind == kind;
    }

    public static boolean isCurrentStandardAlert(int kind) {
        final AlertType type = AlertType.Companion.fromId(kind);
        return type != null && !AlertStateTracker.INSTANCE.isManualTestActive(type)
                && presentedStandardAlertKind == kind;
    }

    private static void runOnAlertThread(Runnable task) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            task.run();
        } else {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(task);
        }
    }

    private static void fireRetrySession(int expectedKind, long expectedGeneration) {
        runOnAlertThread(() -> deliverRetrySession(expectedKind, expectedGeneration));
    }

    private static boolean isRecoveryBlocker(int kind) {
        // A recovery may replace its own alert or the outage it resolves.
        return kind >= 0 && kind != 4 && kind != 14;
    }

    private static boolean isActivePresentedRecoveryBlocker(int kind) {
        if (!isRecoveryBlocker(kind)) return false;
        final AlertType type = AlertType.Companion.fromId(kind);
        // A notification can outlive its condition. Keep an unacknowledged live
        // episode protected, but do not let stale presentation metadata veto every
        // later recovery after the runtime has resolved or the user dismissed it.
        return type == null || AlertStateTracker.INSTANCE.isManualTestActive(type)
                || (AlertStateTracker.INSTANCE.isEpisodeActive(type)
                    && !AlertStateTracker.INSTANCE.isDismissed(type));
    }

    /** Called on the delivery looper, before claiming the shared surface or retry owner. */
    private static boolean suppressRecoveryDelivery(int kind) {
        if (kind != 14) return false;
        synchronized (retrySessionLock) {
            return presentedCustomAlert || alarmUiVisible
                    || isActivePresentedRecoveryBlocker(presentedStandardAlertKind)
                    || isRecoveryBlocker(lastalarm)
                    || (activeRetrySession != null && isRecoveryBlocker(activeRetrySession.kind));
        }
    }

    private static void deliverRetrySession(int expectedKind, long expectedGeneration) {
        final AlertRetrySession sessionSnapshot;
        synchronized (retrySessionLock) {
            if (retryGeneration != expectedGeneration) return;
            retrySessionSchedule = null;
            if (activeRetrySession == null || activeRetrySession.kind != expectedKind) {
                return;
            }
            if (suppressRecoveryDelivery(expectedKind)) {
                cancelRetrySessionLocked("recovery-yields-to-active-alert");
                return;
            }
            final AlertType alertType = AlertType.Companion.fromId(activeRetrySession.kind);
            if (alertType == null) {
                cancelRetrySessionLocked("unknown-alert-type");
                return;
            }
            final AlertConfig config = AlertRepository.INSTANCE.loadConfig(alertType);
            if (!config.getEnabled() || !config.getRetryEnabled() || !config.isActiveNow()
                    || SnoozeManager.INSTANCE.isSnoozed(alertType)) {
                cancelRetrySessionLocked("retry-disabled-or-snoozed");
                return;
            }
            if (config.getRetryCount() != 0 && activeRetrySession.retriesUsed >= config.getRetryCount()) {
                cancelRetrySessionLocked("retry-limit-reached");
                return;
            }
            activeRetrySession.retriesUsed += 1;
            activeRetrySession.lastFireStartedAtMs = System.currentTimeMillis();
            sessionSnapshot = new AlertRetrySession(
                    activeRetrySession.kind,
                    activeRetrySession.glucoseValue,
                    copyGlucoseSnapshot(activeRetrySession.glucoseSnapshot, activeRetrySession.glucoseValue),
                    activeRetrySession.message,
                    activeRetrySession.notificationType,
                    activeRetrySession.lastFireStartedAtMs);
            sessionSnapshot.retriesUsed = activeRetrySession.retriesUsed;
        }

        if (doLog) {
            Log.i(LOG_ID, "Timed retry firing kind=" + sessionSnapshot.kind + " retry=" + sessionSnapshot.retriesUsed);
        }

        // Session creation/replacement and the entire delivery execute on this same
        // looper. A background runtime evaluation can enqueue a newer alarm, but
        // cannot replace the owner or start its sound halfway through this delivery.
        if (onenot != null) {
            onenot.deliverTriggeredAlert(
                    sessionSnapshot.kind,
                    sessionSnapshot.glucoseValue,
                    sessionSnapshot.message,
                    sessionSnapshot.glucoseSnapshot,
                    sessionSnapshot.notificationType);
        }
    }

    private void deliverInitialAlert(int kind, float value, String message, notGlucose glucose,
            String channel, AlertConfig config, boolean productionTrigger) {
        final long expectedGeneration;
        final long expectedEpoch;
        synchronized (retrySessionLock) {
            expectedGeneration = initialDeliveryGenerations.getOrDefault(kind, 0L);
            expectedEpoch = initialDeliveryEpoch;
        }
        runOnAlertThread(() -> {
            synchronized (retrySessionLock) {
                if (expectedEpoch != initialDeliveryEpoch ||
                        expectedGeneration != initialDeliveryGenerations.getOrDefault(kind, 0L)) return;
            }
            // Runtime evaluation also queues persistent-high, delta and expiry alerts.
            // Check after those deliveries commit, including an already-visible custom
            // alert or a sounding alarm whose fallback notification was removed.
            if (suppressRecoveryDelivery(kind)) return;
            final AlertType type = AlertType.Companion.fromId(kind);
            final boolean manual = type != null && AlertStateTracker.INSTANCE.isManualTestActive(type);
            if (!manual && type != null && (AlertStateTracker.INSTANCE.isDismissed(type)
                    || SnoozeManager.INSTANCE.isSnoozed(type) || WearAlertSync.isSuppressed(kind))) return;
            if (productionTrigger && type != null) {
                // Record a firing only when delivery commits, not while it is queued.
                if (!AlertStateTracker.INSTANCE.shouldTrigger(type, config)) return;
                if (AlertStateTracker.INSTANCE.onAlertTriggered(type, config)) {
                    syncRetrySession(kind, value, message, glucose, channel, config, true);
                }
            }
            deliverTriggeredAlert(kind, value, message, glucose, channel);
        });
    }

    private void syncRetrySession(int kind, float glvalue, String message, notGlucose strglucose, String type,
            AlertConfig config, boolean newFire) {
        if (config == null) {
            cancelRetrySession(kind, "missing-config");
            return;
        }
        synchronized (retrySessionLock) {
            if (!config.getRetryEnabled()) {
                if (activeRetrySession != null && isSameRetryFamily(activeRetrySession.kind, kind)) {
                    cancelRetrySessionLocked("retry-disabled-for-current-kind");
                }
                return;
            }
            final notGlucose snapshot = copyGlucoseSnapshot(strglucose, glvalue);
            if (activeRetrySession == null) {
                if (!newFire) {
                    return;
                }
                activeRetrySession = new AlertRetrySession(kind, glvalue, snapshot, message, type,
                        System.currentTimeMillis());
                if (doLog) {
                    Log.i(LOG_ID, "Created retry session kind=" + kind);
                }
                return;
            }
            if (!isSameRetryFamily(activeRetrySession.kind, kind)) {
                if (!newFire) {
                    return;
                }
                cancelRetrySessionLocked("replace-with-new-alert-family");
                activeRetrySession = new AlertRetrySession(kind, glvalue, snapshot, message, type,
                        System.currentTimeMillis());
                if (doLog) {
                    Log.i(LOG_ID, "Replaced retry session with kind=" + kind);
                }
                return;
            }
            final boolean kindChanged = activeRetrySession.kind != kind;
            activeRetrySession.updateFrom(kind, glvalue, snapshot, message, type);
            if (newFire) {
                if (kindChanged) {
                    activeRetrySession.retriesUsed = 0;
                }
                activeRetrySession.lastFireStartedAtMs = System.currentTimeMillis();
                cancelRetryScheduleLocked();
            }
        }
    }

    private static void scheduleRetryAfterStop(int kind) {
        synchronized (retrySessionLock) {
            if (activeRetrySession == null || activeRetrySession.kind != kind) {
                return;
            }
            final AlertType alertType = AlertType.Companion.fromId(activeRetrySession.kind);
            if (alertType == null) {
                cancelRetrySessionLocked("unknown-alert-type");
                return;
            }
            final AlertConfig config = AlertRepository.INSTANCE.loadConfig(alertType);
            if (!config.getEnabled() || !config.getRetryEnabled() || !config.isActiveNow()
                    || SnoozeManager.INSTANCE.isSnoozed(alertType)) {
                cancelRetrySessionLocked("retry-disabled-or-snoozed");
                return;
            }
            if (config.getRetryCount() != 0 && activeRetrySession.retriesUsed >= config.getRetryCount()) {
                cancelRetrySessionLocked("retry-limit-reached");
                return;
            }
            cancelRetryScheduleLocked();
            final long delayMs = computeRetryDelayMs(activeRetrySession, config, System.currentTimeMillis());
            final long generation = retryGeneration;
            retrySessionSchedule = Applic.scheduler.schedule(() -> fireRetrySession(kind, generation), delayMs,
                    TimeUnit.MILLISECONDS);
            if (doLog) {
                Log.i(LOG_ID, "Scheduled retry kind=" + kind + " delayMs=" + delayMs + " retriesUsed="
                        + activeRetrySession.retriesUsed + " maxRetries=" + config.getRetryCount());
            }
        }
    }

    private static String resolvePrimarySensorName() {
        try {
            final String mainName = SensorIdentity.resolveMainSensor();
            if (mainName != null && !mainName.isEmpty()) {
                return mainName;
            }
            final String[] activeSensors = Natives.activeSensors();
            if (activeSensors != null && activeSensors.length > 0) {
                for (final String sensor : activeSensors) {
                    final String resolved = SensorIdentity.resolveAppSensorId(sensor);
                    if (resolved != null && !resolved.isEmpty()) {
                        return resolved;
                    }
                }
                return activeSensors[0];
            }
        } catch (Throwable th) {
            Log.stack(LOG_ID, "resolvePrimarySensorName", th);
        }
        return null;
    }

    // Package-visible: BroadcastTrendRate resolves the same view mode when
    // computing the outgoing trend.
    static int resolveSensorViewMode(String sensorName) {
        if (sensorName == null || sensorName.isEmpty()) {
            return 0;
        }
        try {
            final var managedSnapshot = ManagedSensorRuntime.resolveUiSnapshot(sensorName, sensorName);
            if (managedSnapshot != null) {
                return managedSnapshot.getViewMode();
            }
        } catch (Throwable ignored) {
        }
        if (!SensorIdentity.hasNativeSensorBacking(sensorName)) {
            return 0;
        }
        try {
            final long[] snapshot = Natives.getSensorUiSnapshot(sensorName);
            if (snapshot != null && snapshot.length >= 2) {
                return (int) snapshot[1];
            }
        } catch (Throwable th) {
            Log.stack(LOG_ID, "resolveSensorViewMode", th);
        }
        return 0;
    }

    private static boolean isAlarmUiForeground() {
        if (alarmUiVisible) {
            return true;
        }
        final MainActivity main = MainActivity.thisone;
        if (main == null || !main.active || main.isFinishing()) {
            return false;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && main.isDestroyed()) {
                return false;
            }
            if (!main.hasWindowFocus()) {
                return false;
            }
            final PowerManager powerManager = (PowerManager) Applic.app.getSystemService(Context.POWER_SERVICE);
            if (powerManager != null && !powerManager.isInteractive()) {
                return false;
            }
            final KeyguardManager keyguardManager = (KeyguardManager) Applic.app.getSystemService(Context.KEYGUARD_SERVICE);
            if (keyguardManager != null && keyguardManager.isDeviceLocked()) {
                return false;
            }
        } catch (Throwable th) {
            Log.stack(LOG_ID, "isAlarmUiForeground", th);
            return false;
        }
        return true;
    }

    private static boolean isDeviceInteractiveAndUnlocked() {
        try {
            final PowerManager powerManager = (PowerManager) Applic.app.getSystemService(Context.POWER_SERVICE);
            if (powerManager != null && !powerManager.isInteractive()) {
                return false;
            }
            final KeyguardManager keyguardManager = (KeyguardManager) Applic.app.getSystemService(Context.KEYGUARD_SERVICE);
            return keyguardManager == null || !keyguardManager.isDeviceLocked();
        } catch (Throwable th) {
            Log.stack(LOG_ID, "isDeviceInteractiveAndUnlocked", th);
            return false;
        }
    }

    private static boolean shouldTryDirectAlarmActivity() {
        return isAlarmUiForeground() || isDeviceInteractiveAndUnlocked();
    }

    static public void stopalarm() {
        stopalarmnotsend(true);
    }

    public static final String EXTRA_CUSTOM_ALERT_ID = "custom_alert_id";
    public static final String EXTRA_ALERT_DELIVERY_MODE = "alert_delivery_mode";
    /** Set on the alarm window's intent when a test opened it: the window draws the test's story, not the live hour. */
    public static final String EXTRA_ALARM_TEST = "alarm_test";

    /**
     * True while a test builds its alarm window, on the thread doing it. Thread-local so a real
     * alarm built at the same moment on the alert thread can never be marked as a test and
     * shown a made-up hour.
     */
    private static final ThreadLocal<Boolean> buildingTestAlarm = ThreadLocal.withInitial(() -> false);

    private static void asTestAlarm(Runnable body) {
        buildingTestAlarm.set(true);
        try {
            body.run();
        } finally {
            buildingTestAlarm.set(false);
        }
    }

    public static void setAlarmUiVisible(boolean visible) {
        alarmUiVisible = visible;
    }

    /**
     * A started AlarmActivity is not a shown one. From the background, Android 10+
     * and OEM pop-up rules block the start without an error, and Alarm mode was left
     * ringing with no Snooze/Stop anywhere. Give the window a moment to come up;
     * if it has not, post the alarm notification it would have cancelled. A newer
     * alert delivery or an acknowledgement voids the pending check. Main thread only.
     */
    /**
     * Every alert delivery and acknowledgement calls this. A newer alert owns the
     * alarm notification, whatever its mode: an older alert's pending fallback must
     * not replace it (or its Snooze/Stop) two seconds later.
     */
    private static void supersedeAlarmWindowFallback() {
        alarmWindowCheckGeneration++;
    }

    private static void postAlarmNotificationUnlessWindowShows(Runnable postNotification) {
        final int generation = ++alarmWindowCheckGeneration;
        // The fallback builds its full-screen intent later, after a test has left
        // asTestAlarm; carry the mark over so it still opens as the test's window.
        final boolean test = buildingTestAlarm.get();
        alarmWindowCheckHandler.postDelayed(() -> {
            if (generation != alarmWindowCheckGeneration || alarmUiVisible) {
                return;
            }
            if (doLog) {
                Log.i(LOG_ID, "Alert Debug: alarm window not shown after " + ALARM_WINDOW_CONFIRM_MS
                        + "ms, posting alarm notification");
            }
            if (test) {
                asTestAlarm(postNotification);
            } else {
                postNotification.run();
            }
        }, ALARM_WINDOW_CONFIRM_MS);
    }

    private static int alertEffectPriority(int kind) {
        switch (kind) {
            case 5: // Very low
                return 100;
            case 0: // Low
                return 90;
            case 6: // Very high
                return 85;
            case 4: // Loss
            case 9: // Missed reading
                return 80;
            case 1: // High
                return 70;
            case 10: // Persistent high
                return 60;
            case 7: // Forecast low
            case 8: // Forecast high
                return 50;
            case 11: // Sensor expiry
                return 30;
            default:
                return 40;
        }
    }

    private static void stopSoundHandleQuietly(AlertSoundHandle soundHandle) {
        if (soundHandle == null || !soundHandle.isPresent()) {
            return;
        }
        try {
            soundHandle.stop();
        } catch (Throwable th) {
            Log.stack(LOG_ID, "stopSoundHandleQuietly", th);
        }
    }

    private static void cancelDelayedAlertEffectsLocked(String reason) {
        final boolean hadDelayed = delayedAlertEffectSchedule != null
                || delayedAlertSoundHandle != null
                || delayedSoundSchedule != null;
        if (delayedAlertEffectSchedule != null) {
            delayedAlertEffectSchedule.cancel(false);
            delayedAlertEffectSchedule = null;
        }
        if (delayedAlertSoundHandle != null) {
            stopSoundHandleQuietly(delayedAlertSoundHandle);
            delayedAlertSoundHandle = null;
        }
        // Cancel a pending "vibrate first, audio later" sound so it never fires
        // after a dismiss / snooze / resolution / retry.
        if (delayedSoundSchedule != null) {
            delayedSoundSchedule.cancel(false);
            delayedSoundSchedule = null;
        }
        delayedSoundGeneration++;
        delayedAlertEffectPriority = Integer.MIN_VALUE;
        delayedAlertEffectGeneration++;
        if (hadDelayed && doLog) {
            Log.i(LOG_ID, "Cancelled delayed alert effects: " + reason);
        }
    }

    private static void allowNextAlertEffectsForTest() {
        synchronized (alertEffectLock) {
            manualEffectBypassUntilMs = System.currentTimeMillis() + 5_000L;
            cancelDelayedAlertEffectsLocked("manual-test");
        }
    }

    static public void stopalarmnotsend(boolean send) {
        synchronized (alertEffectLock) {
            cancelDelayedAlertEffectsLocked("stopalarm");
        }
        final int currentAlertKind = resolveAlertKind(-1);
        if (currentAlertKind >= 0) {
            cancelQueuedAlarmActivityLaunch(currentAlertKind, null, "stopalarm");
        }
        final boolean wasAlarm = getisalarm();
        if (doLog) {
            Log.d(LOG_ID, wasAlarm ? "stopalarm is alarm" : "stopalarm not is alarm");
        }
        final var stopper = stopschedule;
        if (stopper != null) {
            stopper.cancel(false);
            stopschedule = null;
        }
        var runner = runstopalarm;
        runstopalarm = null;
        if (runner != null) {
            if (!isWearable) {
                if (send && wasAlarm)
                    Applic.app.numdata.stopalarm();
            }
            runner.run();
        } else if (!wasAlarm && onenot != null) {
            onenot.stopvibratealarm();
        }
    }
    // static int alarmnr=0;

    /**
     * Quiet window: a silenced alarm has stayed active past the breakthrough time.
     * Deliver its effects again; playringhier finds the silenced episode old
     * enough and lets sound and vibration through.
     */
    public static void breakThroughQuietWindow(int kind) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            if (onenot != null && !suppressRecoveryDelivery(kind)) {
                onenot.mksound(kind);
            }
        });
    }

    public static void playring(Ringtone ring, int duration, boolean sound, boolean flash, boolean vibrate,
            boolean disturb, int kind) {
        if (onenot == null)
            return;
        onenot.playringhier(ring, duration, sound, flash, vibrate, disturb, kind);
    }

    Vibrator vibrator = null;

    private void vibrateWaveform(Vibrator vibrator, long[] timings, int[] amplitudes, int repeatIndex) {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, repeatIndex), ScanNfcV.audioattributes);
        } else {
            vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, repeatIndex), ScanNfcV.vibrationattributes);
        }
    }

    private void vibratealarm(int kind) {
        // Lookup profile from SharedPreferences for global alerts
        vibratealarm(kind, getHapticProfile(kind), DEFAULT_ALERT_DURATION_SECONDS);
    }

    private void vibratealarm(int kind, String hapticProfileName, int durationSeconds) {
        vibratealarm(kind, hapticProfileName, durationSeconds, 0);
    }

    private void vibratealarm(int kind, String hapticProfileName, int durationSeconds, int soundDelayLeadInSeconds) {
        var context = Applic.app;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            vibrator = ((VibratorManager) (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)))
                    .getDefaultVibrator();
        } else
            vibrator = (Vibrator) context.getSystemService(VIBRATOR_SERVICE);

        if (vibrator == null) {
            if (doLog) {
                Log.w(LOG_ID, "vibratealarm: vibrator unavailable");
            }
            return;
        }

        if (hapticProfileName == null)
            hapticProfileName = "STRONG";

        final float scale = AlertVibrationPattern.profileScale(hapticProfileName);
        final boolean ascending = AlertVibrationPattern.profileAscending(hapticProfileName);

        if (scale <= 0.01f)
            return; // Silent

        // Define Patterns based on Kind (AlertType ID)
        long[] timings;
        int[] amplitudes;

        if (kind == 0) { // LOW: SOS-like (short-short-long)
            timings = new long[] { 0, 200, 100, 200, 100, 800, 200 };
            amplitudes = new int[] { 0, 255, 0, 255, 0, 255, 0 };
        } else if (kind == 1) { // HIGH: Rapid pulses
            timings = new long[] { 0, 150, 100, 150, 100, 150, 100, 150, 300 };
            amplitudes = new int[] { 0, 255, 0, 255, 0, 255, 0, 255, 0 };
        } else if (kind == 5) { // VERY_LOW: Intense, longer SOS (Urgent)
            timings = new long[] { 0, 300, 100, 300, 100, 300, 100, 1000, 200 };
            amplitudes = new int[] { 0, 255, 0, 255, 0, 255, 0, 255, 0 };
        } else if (kind == 6) { // VERY_HIGH: Double long buzz
            timings = new long[] { 0, 800, 200, 800, 500 };
            amplitudes = new int[] { 0, 255, 0, 255, 0 };
        } else if (kind == 7 || kind == 8) { // PRE_LOW / PRE_HIGH: Gentle wave
            timings = new long[] { 0, 400, 200, 400, 500 };
            amplitudes = new int[] { 0, 128, 0, 128, 0 }; // Gentler amplitude by default
        } else if (kind == 4) { // LOSS: Intermittent
            timings = new long[] { 0, 500, 1000, 500, 1000 };
            amplitudes = new int[] { 0, 200, 0, 200, 0 };
        } else { // DEFAULT (Missed Reading, etc)
            timings = new long[] { 0, 500, 200, 500, 500 };
            amplitudes = new int[] { 0, 200, 0, 200, 0 };
        }

        // Apply Scaling or Ascending Logic
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            for (int i = 0; i < amplitudes.length; i++) {
                if (amplitudes[i] > 0) {
                    if (ascending) {
                        // Simple ramp: later pulses get stronger, start at 30%
                        // Not implemented perfectly for looped, but fine for one-shot sequence
                        float progress = (float) i / amplitudes.length;
                        amplitudes[i] = (int) (amplitudes[i] * (0.3f + 0.7f * progress));
                    } else {
                        amplitudes[i] = (int) (amplitudes[i] * scale);
                    }
                    if (amplitudes[i] > 255)
                        amplitudes[i] = 255;
                    if (amplitudes[i] < 1)
                        amplitudes[i] = 1; // Ensure non-zero if it was meant to be on
                }
            }
            final AlertVibrationPattern finitePattern = AlertVibrationPattern.buildFinite(timings, amplitudes,
                    durationSeconds, soundDelayLeadInSeconds);
            vibrateWaveform(vibrator, finitePattern.timings, finitePattern.amplitudes, -1);
        } else {
            final AlertVibrationPattern finitePattern = AlertVibrationPattern.buildFinite(timings, amplitudes,
                    durationSeconds, soundDelayLeadInSeconds);
            vibrator.vibrate(finitePattern.timings, -1);
        }

        if (doLog) {
            Log.i(LOG_ID, "vibratealarm " + kind + " hapticProfile=" + hapticProfileName
                    + " duration=" + sanitizeAlarmDurationSeconds(durationSeconds)
                    + (soundDelayLeadInSeconds > 0 ? " soundDelayLeadIn=" + soundDelayLeadInSeconds : ""));
        }
    }

    void stopvibratealarm() {
        if (vibrator == null) {
            return;
        }
        try {
            vibrator.cancel();
        } catch (Throwable th) {
            Log.stack(LOG_ID, "stopvibratealarm", th);
        } finally {
            vibrator = null;
        }
    }

    private static int lastalarm = -1;

    static void stoplossalarm() {
        resolveStandardAlert(AlertType.LOSS.getId(), "signal-restored");
    }

    /** Whether the system is in any Do Not Disturb mode; false where it cannot be read. */
    private boolean isDoNotDisturbActive() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || notificationManager == null) {
            return false;
        }
        final int filter = notificationManager.getCurrentInterruptionFilter();
        if (doLog) {
            Log.i(LOG_ID, "getCurrentInterruptionFilter()=" + filter);
        }
        return AlertDeliveryPolicy.isDoNotDisturbActive(filter);
    }

    private synchronized void playringhier(Ringtone ring, int duration, boolean sound, boolean flash, boolean vibrate,
            boolean disturb, int kind) {
        playringhier(new AlertSoundHandle(ring, null, resolveSoundTitle(null, ring)),
                duration, sound, flash, vibrate, disturb, kind, null, -1L);
    }

    private synchronized void playringhier(AlertSoundHandle soundHandle, int duration, boolean sound, boolean flash,
            boolean vibrate, boolean disturb, int kind) {
        playringhier(soundHandle, duration, sound, flash, vibrate, disturb, kind, null, -1L);
    }

    private synchronized void playringhier(AlertSoundHandle soundHandle, int duration, boolean sound, boolean flash,
            boolean vibrate, boolean disturb, int kind, String hapticProfile, long effectDurationMs) {
        playringhier(soundHandle, duration, sound, flash, vibrate, disturb, kind, hapticProfile, effectDurationMs,
                false);
    }

    /**
     * {@code customAlert}: a custom alert delivers as kind 0/1 (LOW/HIGH) and shares their
     * channels, but it is not their episode — the quiet window keeps its silenced
     * episode apart, under its own key. The breakthrough scope still reads the raw
     * kind, so a custom alert delivered as a low breaks through like a low: the user
     * built it as one. Nothing else here reads the flag.
     */
    private synchronized void playringhier(AlertSoundHandle soundHandle, int duration, boolean sound, boolean flash,
            boolean vibrate, boolean disturb, int kind, String hapticProfile, long effectDurationMs,
            boolean customAlert) {
        final int sanitizedDuration = sanitizeAlarmDurationSeconds(duration);
        if (sanitizedDuration != duration) {
            duration = sanitizedDuration;
            if (doLog)
                Log.i(LOG_ID, "Duration reset to default (outside 1-60s)");
        }
        final long sanitizedDurationMs = TimeUnit.SECONDS.toMillis(duration);
        final long stopDelayMs = effectDurationMs > 0L ? Math.min(sanitizedDurationMs, effectDurationMs) : sanitizedDurationMs;
        final long nowMs = System.currentTimeMillis();
        synchronized (alertEffectLock) {
            final boolean manualBypass = manualEffectBypassUntilMs >= nowMs;
            if (manualBypass) {
                manualEffectBypassUntilMs = 0L;
            } else if (nowMs < nextAlertEffectStartAllowedMs) {
                final long delayMs = nextAlertEffectStartAllowedMs - nowMs;
                final int priority = alertEffectPriority(kind);
                if (delayedAlertEffectSchedule != null && priority < delayedAlertEffectPriority) {
                    stopSoundHandleQuietly(soundHandle);
                    if (doLog) {
                        Log.i(LOG_ID, "Dropping delayed alert effects kind=" + kind
                                + " because a higher-priority effect is already queued");
                    }
                    return;
                }
                if (delayedAlertEffectSchedule != null) {
                    delayedAlertEffectSchedule.cancel(false);
                    stopSoundHandleQuietly(delayedAlertSoundHandle);
                }
                delayedAlertEffectPriority = priority;
                delayedAlertSoundHandle = soundHandle;
                final long generation = ++delayedAlertEffectGeneration;
                final Notify target = this;
                final int finalDuration = duration;
                delayedAlertEffectSchedule = Applic.scheduler.schedule(() -> runOnAlertThread(() -> {
                    synchronized (alertEffectLock) {
                        if (generation != delayedAlertEffectGeneration) {
                            return;
                        }
                        delayedAlertEffectSchedule = null;
                        delayedAlertSoundHandle = null;
                        delayedAlertEffectPriority = Integer.MIN_VALUE;
                    }
                    target.playringhier(soundHandle, finalDuration, sound, flash, vibrate, disturb, kind,
                            hapticProfile, effectDurationMs, customAlert);
                }), delayMs, TimeUnit.MILLISECONDS);
                if (doLog) {
                    Log.i(LOG_ID, "Delaying alert effects kind=" + kind + " by " + delayMs + "ms");
                }
                return;
            }
            nextAlertEffectStartAllowedMs = Math.max(nextAlertEffectStartAllowedMs,
                    nowMs + ALERT_EFFECT_START_GAP_MS);
        }

        // Quiet window: a temporary, self-expiring cut of sound (and, in
        // notification-only mode, vibration) decided by AlertDeliveryPolicy. A
        // silenced alarm that stays active past the breakthrough time sounds as if
        // there were no window. Nothing else here changes.
        final long quietNowMs = System.currentTimeMillis();
        final boolean quietWindow = QuietWindow.untilMs(quietNowMs) > 0L;
        boolean quietBreakThrough = false;
        String quietMode = null;
        if (quietWindow) {
            // A custom alert is not LOW/HIGH's episode; it is tracked under its own key.
            final int episodeKind = customAlert ? QuietWindow.customEpisodeKind(kind) : kind;
            final long silencedSinceMs = QuietWindow.noteSilencedDelivery(episodeKind, quietNowMs);
            quietBreakThrough = AlertDeliveryPolicy.quietWindowBreakthroughAppliesTo(kind,
                    QuietWindow.breakthroughScope())
                    && AlertDeliveryPolicy.quietWindowBreaksThrough(silencedSinceMs, quietNowMs,
                            QuietWindow.breakthroughMillis());
            quietMode = QuietWindow.mode();
            if (doLog) {
                Log.i(LOG_ID, "Quiet window: kind=" + kind + " silencedSince=" + silencedSinceMs
                        + (quietBreakThrough ? " -> breaking through" : " -> sound off"));
            }
        }
        final boolean quietSilencesSound = AlertDeliveryPolicy.shouldSilenceSound(quietWindow, quietBreakThrough);
        final boolean quietSuppressesVibration = AlertDeliveryPolicy.shouldSuppressVibration(quietWindow,
                quietMode, quietBreakThrough);

        // Do Not Disturb: with it on and "Override silent mode" off, the alert makes no
        // sound and does not vibrate. One decision for both, so one cannot slip past
        // the other (#902). The notification itself is not an effect and stays.
        final boolean dndActive = isDoNotDisturbActive();
        final boolean dndBlocksEffects = AlertDeliveryPolicy.dndBlocksEffects(dndActive, disturb);
        if (doLog) {
            Log.i(LOG_ID, "dnd: active=" + dndActive + " override=" + disturb + " blocksEffects="
                    + dndBlocksEffects + " kind=" + kind);
        }

        // Replacing a local sound is not a user's acknowledgement on the paired device.
        stopalarmnotsend(false);
        notifyfocus = true;
        doTurnFocuson();
        // final int[] curfilter={-1};
        final boolean glucosealarm = AlertDeliveryPolicy.shouldSpeakGlucose(kind);
        // Speech is sound: a quiet window and Do Not Disturb silence it too.
        final boolean speechSilenced = quietSilencesSound || dndBlocksEffects;
        if (!DontTalk) {
            if (glucosealarm && VoiceAudioTrigger.isAlarmSpeechEnabled(app) && !speechSilenced) {
                final CurrentDisplaySource.Snapshot current = resolveNotificationCurrentSnapshot();
                // Read the static into a local before dereferencing it: endtalk() nulls
                // SuperGattCallback.talker from another thread, and it is null until the first
                // newtalker(). Every other call site already guards; the alarm path did not.
                final Talker alarmTalker = SuperGattCallback.talker;
                if (current != null && alarmTalker != null) {
                    final AudioAttributes alarmSpeechAudio = disturb
                            ? ScanNfcV.audioattributes
                            : (VoiceAudioTrigger.useMediaStreamNow(app) ? Talker.mediaAudio : notification_audio);
                    alarmTalker.speak(GlucoseSpeech.format(Applic.app,current), alarmSpeechAudio);
                }
            }
        }
        final boolean[] doplaysound = { true };
        final boolean hasSoundHandle = soundHandle != null && soundHandle.isPresent();
        if (sound && quietSilencesSound) {
            // Quiet window: no sound, and no DND override for a sound that will not play.
            doplaysound[0] = false;
        } else if (sound) {
            if (!hasSoundHandle) {
                doplaysound[0] = false;
                if (doLog) {
                    Log.w(LOG_ID, "playringhier: no playable sound handle");
                }
            }
            if (dndActive) {
                // Phone is in some DND mode
                if (disturb) {
                    // Override DND if we have permission
                    if (notificationManager.isNotificationPolicyAccessGranted()) {
                        notificationManager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL);
                    }
                } else {
                    // Don't disturb - skip sound (the vibration is skipped by the same rule below)
                    doplaysound[0] = false;
                    if (doLog) {
                        Log.i(LOG_ID, "Skipping sound due to DND and disturb=false");
                    }
                }
            }
            if (doLog && doplaysound[0] && hasSoundHandle) {
                Log.d(LOG_ID, "play " + soundHandle.getTitle());
            }
        }
        runstopalarm = () -> {
            boolean wasAlarm = getisalarm(); // Check state BEFORE resetting it
            if (wasAlarm) {
                lastalarm = -1; // Now safe to reset

                {
                    if (doLog) {
                        Log.d(LOG_ID, "runstopalarm  isalarm");
                    }
                    ;
                }
                ;
                if (sound) {
                    if (hasSoundHandle) {
                        try {
                            if (doLog) {
                                {
                                    if (doLog) {
                                        Log.d(LOG_ID, "stop sound " + soundHandle.getTitle());
                                    }
                                    ;
                                }
                                ;
                            }
                            soundHandle.stop();
                        } catch (Throwable th) {
                            Log.stack(LOG_ID, "soundHandle.stop()", th);
                        }
                    }
                }

                if (!isWearable) {
                    if (flash)
                        Flash.stop();
                }
                if (vibrate) {
                    stopvibratealarm();
                }
                final CurrentDisplaySource.Snapshot closingSpeech = !DontTalk && glucosealarm
                        && VoiceAudioTrigger.isAlarmSpeechEnabled(app) && !speechSilenced
                        ? resolveNotificationCurrentSnapshot() : null;
                // Own continuing speech and the closing delay before releasing alarm focus.
                // The reservation is distinct from utterance ownership, so late completion of
                // the opening words cannot release the closing announcement's focus.
                final SpeechFocus.Hold closingFocus = Talker.finishAlarmFocus(closingSpeech != null);
                if (closingSpeech != null) {
                    try {
                        Applic.scheduler.schedule(
                                () -> speakClosingAlarmIfEligible(app, closingSpeech, disturb, closingFocus),
                                300,
                                TimeUnit.MILLISECONDS
                        );
                    } catch (RuntimeException e) {
                        closingFocus.close();
                        Log.stack(LOG_ID, "alarm speech: scheduling failed", e);
                    }
                }

                if (glucosealarm)
                    overwriteglucose(kind);
                setisalarm(false);
                scheduleRetryAfterStop(kind);

            } else {
                if (sound && hasSoundHandle) {
                    soundHandle.stop();
                }
                if (!isWearable && flash) {
                    Flash.stop();
                }
                if (vibrate) {
                    stopvibratealarm();
                }
                if (doLog) {
                    {
                        if (doLog) {
                            Log.d(LOG_ID, "runstopalarm not isalarm " + (hasSoundHandle ? soundHandle.getTitle() : "alert sound"));
                        }
                        ;
                    }
                    ;
                }
            }
        };
        lastalarm = kind;
        setisalarm(true);
        {
            if (doLog) {
                Log.d(LOG_ID, "schedule stop afterMs=" + stopDelayMs);
            }
            ;
        }
        ;

        // MOVED EFFECTS START HERE - SAFER
        final String resolvedHapticProfile = (hapticProfile != null) ? hapticProfile : getHapticProfile(kind);

        // Sound delay ("vibrate first, audio after N seconds"): start vibration
        // and flash immediately; add the audible alarm only after the configured
        // delay. Only when both sound and vibration are on for this alert (else
        // there is either nothing to delay, or a silent gap with no signal).
        // A sound the quiet window or Do Not Disturb silences has nothing to delay.
        final int soundDelaySeconds = AlertDeliveryPolicy.shouldDelaySound(sound, vibrate, quietSilencesSound,
                dndBlocksEffects) ? getSoundDelaySeconds(kind) : 0;
        final long soundDelayMs = TimeUnit.SECONDS.toMillis(soundDelaySeconds);
        final boolean canPlaySound = sound && doplaysound[0] && hasSoundHandle && soundHandle != null;

        if (!isWearable) {
            if (flash) {
                Flash.start(app, 200L);
            }
        }
        // Quiet window in notification-only mode, or Do Not Disturb without the override:
        // no vibration either.
        if (AlertDeliveryPolicy.shouldVibrate(vibrate, quietSuppressesVibration, dndBlocksEffects)) {
            // The finite pattern must also span the silent delay phase
            // ("vibrate first"), else it runs out before the sound starts.
            vibratealarm(kind, resolvedHapticProfile, duration, soundDelaySeconds);
        }

        if (canPlaySound) {
            if (!customAlert) {
                soundHandle.configureVolume(getSoundVolumePercent(kind), resolvedHapticProfile);
            }
            if (soundDelayMs > 0L) {
                // Delay only the play() call; the gradual fade-in lives inside
                // play() and carries over unchanged, just starting later.
                final AlertSoundHandle delayedHandle = soundHandle;
                final long soundGeneration;
                synchronized (alertEffectLock) {
                    soundGeneration = ++delayedSoundGeneration;
                    delayedSoundSchedule = Applic.scheduler.schedule(() -> {
                        synchronized (alertEffectLock) {
                            if (soundGeneration != delayedSoundGeneration) {
                                return;
                            }
                            delayedSoundSchedule = null;
                        }
                        // Only sound if still alarming (not dismissed / snoozed /
                        // resolved during the delay); play() is also a no-op once
                        // the handle has been released.
                        if (getisalarm()) {
                            delayedHandle.play();
                        }
                    }, soundDelayMs, TimeUnit.MILLISECONDS);
                }
                if (doLog) {
                    Log.i(LOG_ID, "Sound delayed by " + soundDelaySeconds + "s for kind=" + kind);
                }
            } else {
                soundHandle.play();
            }
        } else if (sound && soundHandle == null && doLog) {
            Log.w(LOG_ID, "playringhier: sound handle is null");
        }

        // Auto-stop counts the sound's play time from when it actually begins, so
        // a delayed sound still plays for its full duration.
        final Runnable expectedStop = runstopalarm;
        stopschedule = Applic.scheduler.schedule(() -> runOnAlertThread(() -> {
            if (runstopalarm == expectedStop) expectedStop.run();
        }), stopDelayMs + soundDelayMs, TimeUnit.MILLISECONDS);

    }

    static void speakClosingAlarmIfEligible(
            Context context,
            CurrentDisplaySource.Snapshot closingSpeech,
            boolean disturb,
            SpeechFocus.Hold closingFocus
    ) {
        try {
            if (!VoiceAudioTrigger.isAlarmSpeechEnabled(context)) {
                Log.i(LOG_ID, "alarm speech: disabled or paused before closing announcement");
                return;
            }
            final Talker delayedTalker = SuperGattCallback.talker;
            if (delayedTalker == null) {
                Log.e(LOG_ID, "alarm speech: no talker, dropping utterance");
                return;
            }
            final AudioAttributes closingAudio = disturb
                    ? ScanNfcV.audioattributes
                    : (VoiceAudioTrigger.useMediaStreamNow(context) ? Talker.mediaAudio : notification_audio);
            if (!delayedTalker.speak(GlucoseSpeech.format(Applic.app, closingSpeech), closingAudio)) {
                Log.e(LOG_ID, "alarm speech: engine refused utterance");
            }
        } finally {
            closingFocus.close();
        }
    }

    private String getDeliveryMode(int kind) {
        if (AlertType.Companion.isLegacyOnlyId(kind)) {
            return AlertDeliveryPolicy.NOTIFICATION_ONLY;
        }
        try {
            android.content.SharedPreferences prefs = Applic.app.getSharedPreferences("tk.glucodata.alerts",
                    android.content.Context.MODE_PRIVATE);
            String key = "alert_" + kind + "_delivery";
            String mode = prefs.getString(key, AlertDeliveryPolicy.SYSTEM_ALARM);
            if (doLog) {
                Log.d(LOG_ID, "getDeliveryMode kind=" + kind + " key=" + key + " val=" + mode);
            }
            return mode;
        } catch (Exception e) {
            return AlertDeliveryPolicy.SYSTEM_ALARM;
        }
    }

    private static String normalizeDeliveryMode(String deliveryMode) {
        return AlertDeliveryPolicy.normalize(deliveryMode);
    }

    private String getHapticProfile(int kind) {
        try {
            android.content.SharedPreferences prefs = Applic.app.getSharedPreferences("tk.glucodata.alerts",
                    android.content.Context.MODE_PRIVATE);
            if (prefs.contains("alert_" + kind + "_haptic")) {
                return prefs.getString("alert_" + kind + "_haptic", "STRONG");
            }
            final String legacyProfile = prefs.getString("alert_" + kind + "_volume", "HIGH");
            if (legacyProfile == null) {
                return "STRONG";
            }
            return AlertVibrationPattern.profileForLegacyVolume(legacyProfile);
        } catch (Exception e) {
            return "STRONG";
        }
    }

    private int getSoundVolumePercent(int kind) {
        try {
            return Applic.app.getSharedPreferences("tk.glucodata.alerts", android.content.Context.MODE_PRIVATE)
                    .getInt(tk.glucodata.alerts.AlertSoundVolume.preferenceKey(kind), tk.glucodata.alerts.AlertSoundVolume.DEFAULT_PERCENT);
        } catch (Exception e) {
            Log.stack(LOG_ID, "getSoundVolumePercent()", e);
            return tk.glucodata.alerts.AlertSoundVolume.DEFAULT_PERCENT;
        }
    }

    // Resolved audible-alarm delay for this alert type, in seconds (0 = none).
    // Re-applies the per-type hypo cap via the single source of truth in
    // AlertConfig, independent of how the value was written.
    private int getSoundDelaySeconds(int kind) {
        final AlertType type = AlertType.Companion.fromId(kind);
        if (type == null) {
            return 0;
        }
        try {
            final android.content.SharedPreferences prefs = Applic.app.getSharedPreferences(
                    "tk.glucodata.alerts", android.content.Context.MODE_PRIVATE);
            if (!prefs.getBoolean("alert_" + kind + "_soundDelayEnabled", false)) {
                return 0;
            }
            final int requested = prefs.getInt("alert_" + kind + "_soundDelay", 0);
            return tk.glucodata.alerts.AlertConfigKt.sanitizeSoundDelaySeconds(type, requested);
        } catch (Exception e) {
            return 0;
        }
    }

    void mksound(int kind) {
        String ringUri = null;
        try {
            android.content.SharedPreferences prefs = Applic.app.getSharedPreferences("tk.glucodata.alerts",
                    android.content.Context.MODE_PRIVATE);
            ringUri = prefs.getString("alert_" + kind + "_soundUri", null);
        } catch (Exception e) {
            if (doLog)
                Log.i(LOG_ID, "Error reading custom sound pref: " + e.toString());
        }

        if (ringUri == null || ringUri.isEmpty()) {
            ringUri = readSavedNativeSound(kind);
        }

        // Read settings from Prefs (AlertRepository) to support new Alert Types that
        // Natives doesn't know about
        android.content.SharedPreferences p = Applic.app.getSharedPreferences("tk.glucodata.alerts",
                android.content.Context.MODE_PRIVATE);

        int defDuration = DEFAULT_ALERT_DURATION_SECONDS;

        boolean defSound = (kind <= 8) ? Natives.alarmhassound(kind) : true;
        boolean defFlash = (kind <= 8) ? Natives.alarmhasflash(kind) : true;
        boolean defVibrate = (kind <= 8) ? Natives.alarmhasvibration(kind) : true;

        final int rawDuration = p.getInt("alert_" + kind + "_alarmDur", defDuration);
        final int duration = sanitizeAlarmDurationSeconds(rawDuration);
        final boolean flash = p.getBoolean("alert_" + kind + "_flash", defFlash);
        final boolean sound = p.getBoolean("alert_" + kind + "_sound", defSound);
        final boolean vibration = p.getBoolean("alert_" + kind + "_vibration", defVibrate);

        // The watch has no override switch of its own. Until the phone has said what its
        // setting is, the watch alert keeps breaking through; after that it follows it.
        final boolean dist = AlertDeliveryPolicy.effectiveOverrideDnd(
                isWearable,
                tk.glucodata.alerts.AlertRepository.INSTANCE.isOverrideDndFromPhone(kind),
                p.getBoolean("alert_" + kind + "_dnd",
                        tk.glucodata.alerts.AlertSoundDefaults.hasNativeSlot(kind) && getalarmdisturb(kind)));
        final boolean useAlarmStream = shouldUseAlarmAudioStream(kind, dist);
        final AlertSoundHandle soundHandle = sound ? buildAlertSoundHandle(ringUri, kind, useAlarmStream) : null;

        // DEBUG LOGGING
        Log.i(LOG_ID, "mksound DEBUG: kind=" + kind + " ring=" + (soundHandle != null ? soundHandle.getTitle() : "NULL")
                + " duration=" + duration + (rawDuration == duration ? "" : " rawDuration=" + rawDuration)
                + " sound=" + sound + " flash=" + flash + " vibration=" + vibration
                + " alarmStream=" + useAlarmStream);

        final String hapticProfileName = getHapticProfile(kind);
        final long effectDurationMs = estimateAlertEffectDurationMs(ringUri, kind, sound, flash, vibration,
                hapticProfileName, duration);
        playringhier(soundHandle, duration, sound, flash, vibration, dist, kind, hapticProfileName, effectDurationMs);
    }

    /**
     * Test an alarm type by triggering the full alarm flow with dummy data.
     */
    private static long lastTestTime = 0;

    public static void testTrigger(int kind) {
        long now = System.currentTimeMillis();
        if (now - lastTestTime < 2000)
            return; // Debounce 2s
        lastTestTime = now;

        // Run on main thread to be safe with UI/Toasts
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            boolean isMmol = tk.glucodata.Applic.unit == 1;
            final AlertType alertType = AlertType.Companion.fromId(kind);
            final AlertConfig config = alertType != null ? AlertRepository.INSTANCE.loadConfig(alertType) : null;
            final CurrentDisplaySource.Snapshot current = resolveNotificationCurrentSnapshot();
            final float currentDisplayValue = current != null ? current.getPrimaryValue() : Float.NaN;
            final float dummyValue = AlertTestValuePolicy.resolve(
                    alertType,
                    config,
                    isMmol,
                    currentDisplayValue);
            final String typeStr = alertChannelForKind(kind);
            final String label = alertType != null
                    ? Applic.app.getString(alertType.getNameResId())
                    : "Test Alert";
            final String message = buildTestAlertMessage(alertType, config, label, dummyValue);

            if (onenot != null) {
                if (alertType != null) {
                    AlertStateTracker.INSTANCE.allowNextTriggerForTest(alertType);
                }
                allowNextAlertEffectsForTest();

                if (kind == 4) {
                    // LOSS bypasses arrowglucosealarm, so consume its pending test here.
                    AlertStateTracker.INSTANCE.shouldTrigger(alertType, config);
                    onenot.lossofsignalalarm(kind, R.drawable.loss, message, typeStr, true, true);
                } else {
                    // Falling into a low, rising into a high: the arrow a real alarm of this
                    // kind arrives with. Alarms not about direction keep the current rate.
                    final Float sampleRate = AlertTestSample.rate(alertType);
                    notGlucose dummyGlucose = new notGlucose(System.currentTimeMillis(), String.valueOf(dummyValue),
                            sampleRate != null ? sampleRate : currentAlarmRate(), 0);
                    asTestAlarm(() -> onenot.arrowglucosealarm(kind, dummyValue, message, dummyGlucose, typeStr, true));
                }
            }
        });
    }

    private static String buildTestAlertMessage(
            AlertType alertType,
            AlertConfig config,
            String label,
            float dummyValue) {
        if (alertType == AlertType.LOSS || alertType == AlertType.SIGNAL_RESTORED) {
            return label;
        }
        if (alertType == AlertType.PRE_LOW || alertType == AlertType.PRE_HIGH) {
            return tk.glucodata.alerts.AlertRuntimeManager.formatForecastAlertMessage(
                    alertType, dummyValue, config);
        }
        return label + " " + glucosestr(dummyValue);
    }

    /**
     * Trigger a Custom Alert. Called from CustomAlertManager when a custom
     * threshold is crossed.
     * Uses the existing alarm flow via playringhier for guaranteed stop.
     */

    public static void triggerCustomAlert(String soundUri, boolean sound, boolean vibrate, boolean flash,
            boolean isHigh, float glucoseValue, String deliveryMode, String hapticProfile,
            int durationSeconds, boolean overrideDnd, String customAlertId, String customAlertName, float rate, int soundVolumePercent) {
        triggerCustomAlertInternal(soundUri, sound, vibrate, flash, isHigh, glucoseValue, false, deliveryMode,
                hapticProfile, durationSeconds, overrideDnd, customAlertId, customAlertName, rate, soundVolumePercent);
    }

    public static void testCustomTrigger(String soundUri, boolean sound, boolean vibrate, boolean flash,
            boolean isHigh, String deliveryMode, String hapticProfile, int durationSeconds,
            boolean overrideDnd, String customAlertId, String customAlertName, int soundVolumePercent) {
        boolean isMmol = tk.glucodata.Applic.unit == 1;
        float dummyValue = isHigh ? (isMmol ? 12.0f : 216f) : (isMmol ? 3.5f : 63f);
        triggerCustomAlertInternal(soundUri, sound, vibrate, flash, isHigh, dummyValue, true, deliveryMode,
                hapticProfile, durationSeconds, overrideDnd, customAlertId, customAlertName, Float.NaN, soundVolumePercent);
    }

    private static long lastCustomTriggerTime = 0;

    private static void triggerCustomAlertInternal(String soundUri, boolean sound, boolean vibrate, boolean flash,
            boolean isHigh, float glucoseValue, boolean isTest, String deliveryMode,
            String hapticProfile, int durationSeconds, boolean overrideDnd, String customAlertId,
            String customAlertName, float rate, int soundVolumePercent) {

        long now = System.currentTimeMillis();
        // Debounce only for test mode to prevent accidental double-clicks
        if (isTest) {
            if (now - lastCustomTriggerTime < 2000)
                return;
            allowNextAlertEffectsForTest();
        }
        lastCustomTriggerTime = now;

        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            final Runnable present = () -> presentCustomAlert(soundUri, sound, vibrate, flash, isHigh, glucoseValue,
                    isTest, deliveryMode, hapticProfile, durationSeconds, overrideDnd, customAlertId,
                    customAlertName, rate, soundVolumePercent);
            if (isTest) {
                asTestAlarm(present);
            } else {
                present.run();
            }
        });
    }

    private static void presentCustomAlert(String soundUri, boolean sound, boolean vibrate, boolean flash,
            boolean isHigh, float glucoseValue, boolean isTest, String deliveryMode,
            String hapticProfile, int durationSeconds, boolean overrideDnd, String customAlertId,
            String customAlertName, float rate, int soundVolumePercent) {
            if (onenot != null) {
                int kind = isHigh ? 1 : 0;
                presentedStandardAlertKind = -1;
                presentedCustomAlert = true;
                presentedCustomAlertId = customAlertId;
                supersedeAlarmWindowFallback();

                final String defaultName = isTest
                        ? ("Test Custom " + (isHigh ? "High" : "Low"))
                        : (isHigh ? "Custom High" : "Custom Low");
                final String message = (customAlertName != null && !customAlertName.isBlank())
                        ? customAlertName
                        : defaultName;

                String typeStr = alertChannelForKind(kind);
                final float resolvedRate = isTest ? AlertTestSample.customRate(isHigh) : resolveAlarmRate(rate);
                notGlucose glucoseStr = new notGlucose(System.currentTimeMillis(), String.valueOf(glucoseValue),
                        resolvedRate, 0);

                // Delivery Mode Logic
                String mode = normalizeDeliveryMode(deliveryMode);
                AlarmLaunchResult alarmLaunchResult = new AlarmLaunchResult(false, false);

                // When the phone is idle/locked, background activity starts are not a
                // reliable contract. Queue the AlarmActivity through AlarmManager so
                // Alarm mode still wakes into the alarm screen instead of degrading to a
                // plain heads-up notification.
                if (AlertDeliveryPolicy.shouldAttemptAlarmWindow(mode)) {
                    final String alarmGlucoseValue = alarmDisplayGlucoseValue(glucoseValue, glucoseStr);
                    alarmLaunchResult = launchOrQueueAlarmActivityResult(alarmGlucoseValue, message, glucoseStr.rate,
                            kind, customAlertId, mode);
                    if (!alarmLaunchResult.startedOrQueued() && doLog) {
                        Log.i(LOG_ID, "Custom Alert: AlarmActivity launch failed, using notification fallback");
                    }
                }

                boolean skipBanner = !AlertDeliveryPolicy.shouldPostAlertNotification(
                        mode,
                        alarmLaunchResult.startedOrQueued());

                // 2. Heads-Up Notification (Separate) - This is what standard alerts do!
                // Only if we shouldn't skip the banner (Notification mode, Both mode, or Alarm
                // mode failure)
                if (!skipBanner) {
                    onenot.makeseparatenotification(glucoseValue, message, glucoseStr, typeStr, kind, mode,
                            customAlertId);
                } else {
                    postAlarmNotificationUnlessWindowShows(() -> onenot.makeseparatenotification(glucoseValue,
                            message, glucoseStr, typeStr, kind, mode, customAlertId));
                }

                // 3. Sound/Flash/Vibrate - Use standard playringhier (handles repeats, stop,
                // etc.)
                if (sound || flash || vibrate) {
                    String actualUri;
                    if (soundUri == null || soundUri.isEmpty()) {
                        actualUri = readSavedNativeSound(kind);
                    } else {
                        actualUri = soundUri;
                    }

                    final int finalDuration = sanitizeAlarmDurationSeconds(
                            durationSeconds > 0 ? durationSeconds : DEFAULT_ALERT_DURATION_SECONDS);
                    boolean disturb = isWearable || overrideDnd;

                    Log.i(LOG_ID, "Custom Alert DND check: overrideDnd=" + overrideDnd + " isWearable=" + isWearable
                            + " disturb=" + disturb + " haptic=" + hapticProfile);

                    final boolean useAlarmStream = AlertDeliveryPolicy.shouldUseAlarmAudioStream(mode, disturb);
                    AlertSoundHandle soundHandle = onenot.buildAlertSoundHandle(actualUri, kind, useAlarmStream);
                    if (soundHandle != null) {
                        soundHandle.configureVolume(soundVolumePercent,
                                hapticProfile != null ? hapticProfile : onenot.getHapticProfile(kind));
                    }
                    final long effectDurationMs = estimateAlertEffectDurationMs(actualUri, kind, sound, flash,
                            vibrate, hapticProfile, finalDuration);

                    onenot.playringhier(soundHandle, finalDuration, sound, flash, vibrate, disturb, kind,
                            hapticProfile, effectDurationMs, true);

                    if (doLog)
                        Log.i(LOG_ID, "Custom Alert: sound=" + sound + " flash=" + flash + " vibrate=" + vibrate
                                + " duration=" + finalDuration + " disturb=" + disturb
                                + " alarmStream=" + useAlarmStream + " haptic=" + hapticProfile);
                }

                sendLegacyWatchAlert(kind, glucoseValue, message, glucoseStr);

                // Keep the regular ongoing glucose notification on its normal surface instead of
                // turning it into a second custom-alert card.
                onenot.updateForegroundGlucoseNotification(kind, glucoseValue, glucoseStr);
            }
    }

    private static void setmessage(String message, Boolean cancel) {
        {
            if (doLog) {
                Log.i(LOG_ID, "setmessage " + message + " " + cancel);
            }
            ;
        }
        ;
        if (cancel) {
            MainActivity.showmessage = message;
        } else {
            MainActivity.shownummessage.push(message);
        }
    }

    private static Intent buildAlarmActivityIntent(String glucoseValue, String alarmMessage, float rate, int alertTypeId,
            String customAlertId, String deliveryMode) throws ClassNotFoundException {
        Intent alarmIntent = tk.glucodata.ui.AlarmActivityAccess.newIntent(Applic.app);
        if (alarmIntent == null) {
            throw new ClassNotFoundException("tk.glucodata.ui.AlarmActivity host not registered");
        }
        alarmIntent.putExtra("EXTRA_GLUCOSE_VAL", glucoseValue);
        alarmIntent.putExtra("EXTRA_ALARM_TYPE", "ALARM");
        alarmIntent.putExtra("EXTRA_ALARM_MESSAGE", alarmMessage);
        alarmIntent.putExtra("EXTRA_ALERT_TYPE_ID", alertTypeId);
        alarmIntent.putExtra(WearAlertSync.EXTRA_PRESENTED_AT_MS, System.currentTimeMillis());
        alarmIntent.putExtra("EXTRA_RATE", rate);
        if (buildingTestAlarm.get()) {
            alarmIntent.putExtra(EXTRA_ALARM_TEST, true);
        }
        if (deliveryMode != null && !deliveryMode.isEmpty()) {
            alarmIntent.putExtra(EXTRA_ALERT_DELIVERY_MODE, deliveryMode);
        }
        if (customAlertId != null && !customAlertId.isEmpty()) {
            alarmIntent.putExtra(EXTRA_CUSTOM_ALERT_ID, customAlertId);
        }
        return alarmIntent;
    }

    private static PendingIntent mkAlarmPendingIntent(String glucoseValue, String alarmMessage, float rate,
            int alertTypeId, String customAlertId, String deliveryMode) throws ClassNotFoundException {
        Intent alarmIntent = buildAlarmActivityIntent(glucoseValue, alarmMessage, rate, alertTypeId, customAlertId,
                deliveryMode);
        alarmIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(Applic.app, alarmPendingRequestCode(100_000, alertTypeId, customAlertId),
                alarmIntent, PendingIntent.FLAG_UPDATE_CURRENT | penmutable);
    }

    private static int alarmPendingRequestCode(int base, int alertTypeId, String customAlertId) {
        final int customHash = customAlertId == null ? 0 : customAlertId.hashCode();
        return base + (alertTypeId * 257) + (customHash & 0x7FFF);
    }

    private static Intent buildAlarmLaunchReceiverIntent(Intent alarmIntent) {
        final Intent launchIntent = new Intent(Applic.app, tk.glucodata.receivers.AlarmLaunchReceiver.class);
        launchIntent.setAction(tk.glucodata.receivers.AlarmLaunchReceiver.ACTION_LAUNCH_ALARM_ACTIVITY);
        if (alarmIntent != null) {
            launchIntent.putExtras(alarmIntent);
        }
        return launchIntent;
    }

    private static boolean queueAlarmActivityLaunch(String glucoseValue, String alarmMessage, float rate,
            int alertTypeId, String customAlertId, String deliveryMode) {
        try {
            final AlarmManager alarmManager = (AlarmManager) Applic.app.getSystemService(Context.ALARM_SERVICE);
            if (alarmManager == null) {
                return false;
            }
            final Intent alarmIntent = buildAlarmActivityIntent(glucoseValue, alarmMessage, rate, alertTypeId,
                    customAlertId, deliveryMode);
            final Intent launchIntent = buildAlarmLaunchReceiverIntent(alarmIntent);
            final PendingIntent pendingIntent = PendingIntent.getBroadcast(Applic.app,
                    alarmPendingRequestCode(200_000, alertTypeId, customAlertId), launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | penmutable);
            final long triggerAtMs = System.currentTimeMillis() + LOCKED_ALARM_ACTIVITY_DELAY_MS;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent);
                } else {
                    alarmManager.setExact(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent);
                }
            } catch (SecurityException denied) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    final PendingIntent showIntent = mkAlarmPendingIntent(glucoseValue, alarmMessage, rate, alertTypeId,
                            customAlertId, deliveryMode);
                    alarmManager.setAlarmClock(new AlarmManager.AlarmClockInfo(triggerAtMs, showIntent),
                            pendingIntent);
                } else {
                    throw denied;
                }
            }
            if (doLog) {
                Log.i(LOG_ID, "Queued AlarmActivity launch kind=" + alertTypeId + " mode=" + deliveryMode);
            }
            return true;
        } catch (Throwable e) {
            if (doLog) {
                Log.e(LOG_ID, "queueAlarmActivityLaunch failed: " + e.toString());
            }
            return false;
        }
    }

    public static void cancelQueuedAlarmActivityLaunch(int alertTypeId, String customAlertId, String reason) {
        if (alertTypeId < 0) {
            return;
        }
        try {
            final AlarmManager alarmManager = (AlarmManager) Applic.app.getSystemService(Context.ALARM_SERVICE);
            final Intent launchIntent = buildAlarmLaunchReceiverIntent(null);
            final PendingIntent pendingIntent = PendingIntent.getBroadcast(Applic.app,
                    alarmPendingRequestCode(200_000, alertTypeId, customAlertId), launchIntent,
                    PendingIntent.FLAG_NO_CREATE | penmutable);
            if (pendingIntent == null) {
                return;
            }
            if (alarmManager != null) {
                alarmManager.cancel(pendingIntent);
            }
            pendingIntent.cancel();
            if (doLog) {
                Log.i(LOG_ID, "Cancelled queued AlarmActivity launch kind=" + alertTypeId
                        + " reason=" + reason);
            }
        } catch (Throwable th) {
            Log.stack(LOG_ID, "cancelQueuedAlarmActivityLaunch", th);
        }
    }

    private static AlarmLaunchResult launchOrQueueAlarmActivityResult(String glucoseValue, String alarmMessage,
            float rate, int alertTypeId, String customAlertId, String deliveryMode) {
        final boolean directStartIsReliable = shouldTryDirectAlarmActivity();
        final boolean directStarted = AlarmLaunchStrategy.shouldAttemptDirectStart()
                && showpopupalarm(glucoseValue, alarmMessage, rate, alertTypeId, customAlertId, deliveryMode);
        if (!AlarmLaunchStrategy.shouldQueueBackup(directStartIsReliable)) {
            return new AlarmLaunchResult(directStarted, false);
        }
        final boolean queued = queueAlarmActivityLaunch(glucoseValue, alarmMessage, rate, alertTypeId,
                customAlertId, deliveryMode);
        return new AlarmLaunchResult(directStarted, queued);
    }

    private static boolean showpopupalarm(String glucoseValue, String alarmMessage, float rate, int alertTypeId) {
        return showpopupalarm(glucoseValue, alarmMessage, rate, alertTypeId, null, null);
    }

    private static boolean showpopupalarm(String glucoseValue, String alarmMessage, float rate, int alertTypeId,
            String customAlertId, String deliveryMode) {
        MainActivity.showmessage = null;
        try {
            Intent alarmIntent = buildAlarmActivityIntent(glucoseValue, alarmMessage, rate, alertTypeId,
                    customAlertId, deliveryMode);
            alarmIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            Applic.app.startActivity(alarmIntent);
            return true;
        } catch (Throwable e) {
            if (doLog)
                Log.e(LOG_ID, "showpopupalarm failed: " + e.toString());
            return false;
        }
    }

    private void soundalarm(int kind, int draw, String message, String type, boolean alarm) {
        if (alarm) {
            {
                if (doLog) {
                    Log.d(LOG_ID, "soundalarm " + kind);
                }
                ;
            }
            ;
            mksound(kind);
        }
        if (isWearable && alarm) postWearAlert(message, type, kind);
        else placelargenotification(draw, message, type, !alarm);
    }

    // private int wasdraw=-1;
    private float wasvalue = 0.0f;
    private String wasmessage = null, wastype;
    void overwriteglucose(int kind) {
        // if(wasdraw==-1) return;
        if (wasvalue < 0.1f)
            return;
        var strgl = toLegacyGlucose(resolveNotificationCurrentSnapshot());
        if (strgl == null)
            return;
        arrowglucosenotification(kind, wasvalue, wasmessage, strgl, wastype, true);
        wasvalue = 0.0f;
    }

    private void updateForegroundGlucoseNotification(int kind, float glvalue, notGlucose glucose) {
        final String currentMessage = format(usedlocale, glucoseformat, glvalue);
        postForegroundGlucoseNotification(kind, glvalue, currentMessage, glucose, true);
        // Live glucose is persisted asynchronously. Repaint once shortly after the
        // direct update so notification formatting/chart/rate can catch the Room write.
        scheduleInteractiveNotificationRefresh();
    }

    private void arrowsoundalarm(int kind, float glvalue, String message, notGlucose sglucose, String type,
            boolean alarm, boolean skipBanner) {
        if (alarm) {
            wasvalue = 0.0f;
            wasmessage = null;
            wastype = null;
            if (!skipBanner) {
                makeseparatenotification(glvalue, message, sglucose, type, kind);
            }
            {
                if (doLog) {
                    Log.d(LOG_ID, "arrowsoundalarm " + kind + " skipBanner=" + skipBanner);
                }
                ;
            }
            ;
            mksound(kind);
        }
        // A message-only alert (no reading available) must not repaint the
        // persistent glucose notification with a non-value.
        if (Float.isFinite(glvalue)) {
            updateForegroundGlucoseNotification(kind, glvalue, sglucose);
        }
    }

    private void deliverTriggeredAlert(int kind, float glvalue, String message, notGlucose strglucose, String type) {
        presentedStandardAlertKind = kind;
        presentedCustomAlert = false;
        presentedCustomAlertId = null;
        supersedeAlarmWindowFallback();
        AlarmLaunchResult alarmLaunchResult = new AlarmLaunchResult(false, false);
        boolean skipBanner = false;

        if (!AlertType.Companion.isLegacyOnlyId(kind)) {
            String deliveryMode = normalizeDeliveryMode(getDeliveryMode(kind));

            boolean forceLaunch = AlertDeliveryPolicy.shouldAttemptAlarmWindow(deliveryMode);

            if (doLog) {
                Log.i(LOG_ID, String.format("Alert Debug: kind=%d deliveryMode=%s forceLaunch=%b", kind,
                        deliveryMode, forceLaunch));
            }

            if (forceLaunch) {
                float rate = (strglucose != null) ? strglucose.rate : Float.NaN;
                final String alarmGlucoseValue = alarmDisplayGlucoseValue(glvalue, strglucose);
                alarmLaunchResult = launchOrQueueAlarmActivityResult(alarmGlucoseValue, message, rate, kind, null,
                        deliveryMode);
                if (doLog)
                    Log.i(LOG_ID, "Alert Debug: alarm window started=" + alarmLaunchResult.startedOrQueued()
                            + " direct=" + alarmLaunchResult.directStarted
                            + " queued=" + alarmLaunchResult.queued);
                if (!alarmLaunchResult.startedOrQueued() && doLog) {
                    Log.i(LOG_ID, "Alert Debug: AlarmActivity launch failed, using notification fallback");
                }
            }

            skipBanner = !AlertDeliveryPolicy.shouldPostAlertNotification(
                    deliveryMode,
                    alarmLaunchResult.startedOrQueued());
            if (doLog)
                Log.i(LOG_ID, "Alert Debug: skipBanner=" + skipBanner);
            if (skipBanner) {
                postAlarmNotificationUnlessWindowShows(
                        () -> makeseparatenotification(glvalue, message, strglucose, type, kind));
            }
        }

        arrowsoundalarm(kind, glvalue, message, strglucose, type, true, skipBanner);
        sendLegacyWatchAlert(kind, glvalue, message, strglucose);
    }

    private boolean lossofsignalalarm(int kind, int draw, String message, String type, boolean alarm, boolean manualTest) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnAlertThread(() -> lossofsignalalarm(kind, draw, message, type, alarm, manualTest));
            return false;
        }
        if (alarm) {
            final AlertType alertType = AlertType.Companion.fromId(kind);
            final boolean manual = manualTest && alertType != null && AlertStateTracker.INSTANCE.isManualTestActive(alertType);
            if (!manual && alertType != null
                    && (WearAlertSync.isSuppressed(kind) || SnoozeManager.INSTANCE.isSnoozed(alertType))) return false;
            if (!manual && alertType != null) AlertStateTracker.INSTANCE.supersedeManualTest(alertType);
            presentedStandardAlertKind = kind;
            presentedCustomAlert = false;
            presentedCustomAlertId = null;
            supersedeAlarmWindowFallback();
        }
        {
            if (doLog) {
                Log.i(LOG_ID, "glucose alarm kind=" + kind + " " + message + " alarm=" + alarm);
            }
            ;
        }
        ;
        if (alarm) {
            if (!AlertType.Companion.isLegacyOnlyId(kind)) {
                String deliveryMode = normalizeDeliveryMode(getDeliveryMode(kind));
                boolean isSystem = AlertDeliveryPolicy.SYSTEM_ALARM.equals(deliveryMode);
                boolean isBoth = AlertDeliveryPolicy.BOTH.equals(deliveryMode);

                if (isSystem || isBoth) {
                    launchOrQueueAlarmActivityResult(message, message, Float.NaN, kind, null, deliveryMode);
                }
            }
        } else {
            final var act = MainActivity.thisone;
            if (act != null) {
                {
                    if (doLog) {
                        Log.i(LOG_ID, "act!=null");
                    }
                    ;
                }
                ;
                act.replaceDialogMessage(message);
            }
            {
                if (doLog) {
                    Log.i(LOG_ID, "act==null");
                }
                ;
            }
            ;
            if (MainActivity.showmessage != null)
                MainActivity.showmessage = message;
        }
        if (!alarm && alertwatch)
            lossofsensornotification(draw, message, GLUCOSENOTIFICATION, false);
        else
            soundalarm(kind, draw, message, type, alarm);
        return true;
    }

    private boolean arrowglucosealarm(int kind, float glvalue, String message, notGlucose strglucose, String type,
            boolean alarm) {
        {
            if (doLog) {
                Log.i(LOG_ID, "arrowglucosealarm kind=" + kind + " " + message + " alarm=" + alarm);
            }
            ;
        }
        ;

        if (AlertType.Companion.isLegacyOnlyId(kind)) {
            final AlertType hiddenType = AlertType.Companion.fromId(kind);
            if (hiddenType != null) {
                SnoozeManager.INSTANCE.clearSnooze(hiddenType);
                AlertStateTracker.INSTANCE.resetState(hiddenType);
            }
            if (strglucose != null && GLUCOSENOTIFICATION.equals(type)) {
                updateForegroundGlucoseNotification(FOREGROUND_GLUCOSE_NOTIFICATION_KIND, glvalue, strglucose);
            }
            return false;
        }

        AlertType alertType = null;
        AlertConfig config = null;
        boolean productionTrigger = false;

        // Resolve AlertType early
        try {
            alertType = AlertType.Companion.fromId(kind);
        } catch (Exception e) {
            Log.e(LOG_ID, "Error resolving AlertType: " + e.toString());
        }

        if (alarm) {

            // First-fire gate. Timed retries are handled by Notify after a successful
            // initial firing, not by subsequent glucose readings.
            try {
                if (alertType != null) {
                    config = AlertRepository.INSTANCE.loadConfig(alertType);

                    if (!AlertStateTracker.INSTANCE.shouldTrigger(alertType, config)) {
                        if (doLog)
                            Log.i(LOG_ID, "Alert suppressed by alert state: kind=" + kind);
                        alarm = false;
                    } else {
                        productionTrigger = !AlertStateTracker.INSTANCE.isManualTestActive(alertType);
                    }
                }
            } catch (Exception e) {
                Log.e(LOG_ID, "Error checking alert state: " + e.toString());
            }

            if (alarm) {
                deliverInitialAlert(kind, glvalue, message, strglucose, type, config, productionTrigger);
            }
        } else {
            // This call only refreshes the displayed reading. A silent delivery is
            // not evidence that the alert condition cleared. AlertRuntimeManager
            // owns condition resolution; acknowledgement and snooze have their
            // own explicit paths. Leave the episode and retry session intact.

            final var act = MainActivity.thisone;
            if (act != null) {
                {
                    if (doLog) {
                        Log.i(LOG_ID, "act!=null");
                    }
                    ;
                }
                ;
                act.replaceDialogMessage(message);
            }
            if (MainActivity.showmessage != null) {
                {
                    if (doLog) {
                        Log.i(LOG_ID, "MainActivity.showmessage=" + message);
                    }
                    ;
                }
                ;
                MainActivity.showmessage = message;
            }
        }
        if (!alarm) {
            if (alertwatch) {
                {
                    if (doLog) {
                        Log.i(LOG_ID, "arrowglucosealarm alertwatch=" + alertwatch);
                    }
                    ;
                }
                ;
                arrowglucosenotification(kind, glvalue, message, strglucose, GLUCOSENOTIFICATION, false);
            } else {
                updateForegroundGlucoseNotification(kind, glvalue, strglucose);
            }
        }
        return alarm;
    }

    private void canceller() {
        cancelOngoingNotificationRefreshes();
        glucoseRefreshHandler.removeCallbacks(glucoseRefreshRunnable);
        notificationManager.cancel(glucosenotificationid);
        forgetPublishedOngoingContent();
        notificationChartsDeferred = false;
        notificationManager.cancel(numalarmid);
    }

    /** The ongoing notification left the shade (cancelled, or swiped on Android 14+):
     * the next refresh must post it again even when its content is unchanged. Also for
     * anything else that posts on the foreground ID (the floating overlay service). */
    public static void forgetPublishedOngoingContent() {
        final Notify noti = onenot;
        if (noti == null || isWearable) {
            return;
        }
        synchronized (foregroundPublicationLock) {
            noti.forgetPublishedContentLocked();
        }
    }

    static public void cancelmessages() {
        if (onenot != null)
            onenot.canceller();

    }

    static final String fromnotification = "FromNotification";
    final static int forcecloserequest = 10;
    final static int stopalarmrequest = 8;
    // static final String closename= "ForceClose";
    final static int penmutable = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M
            ? PendingIntent.FLAG_IMMUTABLE
            : 0;

    private final boolean makeicon = !isWearable && android.os.Build.VERSION.SDK_INT >= 23;
    private final StatusIcon icons = makeicon ? new StatusIcon(Applic.app) : null;

    static int getMaxGlucose(int sensorgen) {
        if (sensorgen == 0x40 || sensorgen == 0x20)
            return 400;
        return 500;
    }

    static private String getglstring(float glvalue, int sensorgen2) {
        var maxglucose = getMaxGlucose(sensorgen2);
        if (Applic.unit == 1) {
            if (glvalue < 2.2f) {
                return "2.2>";
            }
            if (glvalue > (((double) maxglucose) / Applic.mgdLmult)) {
                return "27.8<";
            }
            var glstr = format(util.getlocale(), Notify.pureglucoseformat, glvalue);
            // User requested to KEEP ",0" - Removed trimming logic
            // if (glstr.charAt(glstr.length() - 1) == '0')
            // glstr = glstr.substring(0, glstr.length() - 2);
            return glstr;
        } else {
            int intval = (int) glvalue;
            if (intval < 40)
                return "40>";
            if (intval > maxglucose)
                return "500<";
            return format(util.getlocale(), Notify.pureglucoseformat, glvalue);
        }
    }

    private void setIcon(Notification.Builder GluNotBuilder, float glvalue, int sensorgen2) {
        setIcon(GluNotBuilder, glvalue, sensorgen2, java.util.Collections.emptyList());
    }

    private void setIcon(Notification.Builder GluNotBuilder, float glvalue, int sensorgen2,
            java.util.List<NotificationChartDrawer.ValueItem> peerValues) {
        setIcon(GluNotBuilder, glvalue, sensorgen2, peerValues, false);
    }

    private void setIcon(Notification.Builder GluNotBuilder, float glvalue, int sensorgen2,
            java.util.List<NotificationChartDrawer.ValueItem> peerValues, boolean primaryUnavailable) {
        boolean hideIcon = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
                .getBoolean("notification_hide_status_icon", false);

        if (hideIcon) {
            GluNotBuilder.setSmallIcon(R.drawable.transparent_icon);
            return;
        }

        // A message-only alert has no value; both icon painters would render
        // the literal text "NaN".
        if (!Float.isFinite(glvalue)) {
            GluNotBuilder.setSmallIcon(R.drawable.loss);
            return;
        }

        if (makeicon) {
            final String primaryText = primaryUnavailable
                    ? NotificationMultiSensorSource.UNAVAILABLE_VALUE : getglstring(glvalue, sensorgen2);
            final var icon = icons.getIcon(primaryText, NotificationMultiSensorSource.statusIconPeerTexts(peerValues));
            GluNotBuilder.setSmallIcon(icon);
        } else {
            var draw = GlucoseDraw.getgludraw(glvalue, sensorgen2);
            GluNotBuilder.setSmallIcon(draw);
        }
    }

    private static void setImageViewBitmapIfPresent(RemoteViews remoteViews, int viewId, Bitmap bitmap) {
        // Android 17 beta crashes while reducing notification images if a
        // RemoteViews image action carries a null bitmap/icon.
        if (bitmap != null) {
            remoteViews.setImageViewBitmap(viewId, bitmap);
        }
    }

    private void makeseparatenotification(float glvalue, String message, notGlucose glucose, String type,
            int alertTypeId) {
        makeseparatenotification(glvalue, message, glucose, type, alertTypeId, null, null);
    }

    private void makeseparatenotification(float glvalue, String message, notGlucose glucose, String type,
            int alertTypeId, String deliveryModeOverride, String customAlertId) {
        if (isWearable) {
            postWearAlert(message, type, alertTypeId);
            return;
        }
        if (!isWearable) {
            if (alertseparate) {
                String currentDeliveryMode = deliveryModeOverride != null
                        ? normalizeDeliveryMode(deliveryModeOverride)
                        : normalizeDeliveryMode(getDeliveryMode(alertTypeId));
                final String alarmGlucoseValue = alarmDisplayGlucoseValue(glvalue, glucose);
                // notificationManager.cancel(glucosealarmid); // Performance optimization:
                // Don't cancel, just overwrite
                PendingIntent intent;
                if (AlertDeliveryPolicy.shouldAttemptAlarmWindow(currentDeliveryMode)) {
                    try {
                        intent = mkAlarmPendingIntent(alarmGlucoseValue, message, glucose.rate, alertTypeId,
                                customAlertId, currentDeliveryMode);
                    } catch (Throwable e) {
                        if (doLog) {
                            Log.e(LOG_ID, "alarm content intent setup failed: " + e.toString());
                        }
                        intent = mkpending(customAlertId);
                    }
                } else {
                    intent = mkpending(customAlertId);
                }
                var GluNotBuilder = mkbuilderintent(type, intent, false);
                // Wearables and companion apps often map "dismiss" to the notification's
                // delete intent. The explicit notification buttons keep their fixed
                // behavior; this preference only controls generic swipe/close events.
                Intent swipeDismissIntent = new Intent(Applic.app, tk.glucodata.receivers.AlarmActionReceiver.class);
                AlertNotificationDismissAction deleteAction = AlertRepository.INSTANCE.loadNotificationDismissAction();
                swipeDismissIntent.setAction(deleteAction == AlertNotificationDismissAction.SNOOZE
                        ? tk.glucodata.receivers.AlarmActionReceiver.ACTION_SNOOZE
                        : tk.glucodata.receivers.AlarmActionReceiver.ACTION_DISMISS);
                swipeDismissIntent.putExtra("alert_type_id", alertTypeId);
                if (customAlertId != null && !customAlertId.isEmpty()) {
                    swipeDismissIntent.putExtra(EXTRA_CUSTOM_ALERT_ID, customAlertId);
                }
                PendingIntent swipeDismissPendingIntent = PendingIntent.getBroadcast(Applic.app, 4, swipeDismissIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | penmutable);
                GluNotBuilder.setDeleteIntent(swipeDismissPendingIntent);
                {
                    if (doLog) {
                        Log.i(LOG_ID, "makeseparatenotification " + alarmGlucoseValue);
                    }
                    ;
                }
                ;

                setIcon(GluNotBuilder, glvalue, glucose.sensorgen2);
                // Do not expire an unacknowledged alert. Android also sends the delete
                // intent on timeout, which would falsely dismiss/snooze the episode and
                // cancel its retries. The sound/vibration timer is independent.
                GluNotBuilder.setPriority(Notification.PRIORITY_HIGH);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    GluNotBuilder.setCategory(Notification.CATEGORY_ALARM);
                }

                // Fallback path for devices/OEM states where the queued alarm-window
                // launch is denied. Notification-only mode deliberately never gets this.
                if (AlertDeliveryPolicy.shouldAttachFullScreenIntent(currentDeliveryMode)) {
                    // Use Reflection for Intent creation to safe-guard against Missing Class on
                    // Wear
                    try {
                        PendingIntent fullScreenPendingIntent = mkAlarmPendingIntent(alarmGlucoseValue, message,
                                glucose.rate, alertTypeId, customAlertId, currentDeliveryMode);
                        GluNotBuilder.setFullScreenIntent(fullScreenPendingIntent, true);
                    } catch (Throwable e) {
                        if (doLog)
                            Log.e(LOG_ID, "fullScreenIntent setup failed: " + e.toString());
                    }
                }

                // Add Snooze Action
                Intent snoozeIntent = new Intent(Applic.app, tk.glucodata.receivers.AlarmActionReceiver.class);
                snoozeIntent.setAction(tk.glucodata.receivers.AlarmActionReceiver.ACTION_SNOOZE);
                snoozeIntent.putExtra("alert_type_id", alertTypeId);
                if (customAlertId != null && !customAlertId.isEmpty()) {
                    snoozeIntent.putExtra(EXTRA_CUSTOM_ALERT_ID, customAlertId);
                }
                PendingIntent snoozePendingIntent = PendingIntent.getBroadcast(Applic.app, 1, snoozeIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | penmutable);

                // Add Dismiss Action
                Intent dismissIntent = new Intent(Applic.app, tk.glucodata.receivers.AlarmActionReceiver.class);
                dismissIntent.setAction(tk.glucodata.receivers.AlarmActionReceiver.ACTION_DISMISS);
                dismissIntent.putExtra("alert_type_id", alertTypeId);
                if (customAlertId != null && !customAlertId.isEmpty()) {
                    dismissIntent.putExtra(EXTRA_CUSTOM_ALERT_ID, customAlertId);
                }
                PendingIntent dismissPendingIntent = PendingIntent.getBroadcast(Applic.app, 2, dismissIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | penmutable);

                // --- RICH UI START (Minimal: Value + Arrow + Alert Name) ---
                // Fetch Layout Prefs
                android.content.SharedPreferences prefs = Applic.app.getSharedPreferences("tk.glucodata_preferences",
                        Context.MODE_PRIVATE);
                float fontSize = prefs.getFloat("notification_font_size", 1.0f);
                int fontWeight = prefs.getInt("notification_font_weight", 400);
                boolean showArrow = prefs.getBoolean("notification_show_arrow", true);
                float arrowSize = prefs.getFloat("notification_arrow_size", 1.0f);
                boolean isMmol = Applic.unit == 1;

                // Data Prep
                int glucoseColor = NotificationChartDrawer.getGlucoseColor(Applic.app, glvalue, isMmol);

                long endT = System.currentTimeMillis();
                final String activeSensorSerial = NotificationHistorySource.resolveSensorSerial(resolvePrimarySensorName());

                // Determine ViewMode for formatting
                int viewMode = 0;
                viewMode = resolveSensorViewMode(resolvePrimarySensorName());

                float displayRate = glucose.rate;
                try {
                    // The alarm arrow must not disagree with the main notification and the
                    // dashboard hero: regress over the same canonical trend list they use,
                    // not a bare 10-minute wall-clock slice.
                    final CurrentDisplaySource.Snapshot alarmSnapshot = resolveNotificationCurrentSnapshot(
                            activeSensorSerial);
                    java.util.List<GlucosePoint> trendPoints = NotificationHistorySource.getDisplayHistory(
                            endT - 2 * DisplayTrendSource.TREND_WINDOW_MS, isMmol, activeSensorSerial);
                    trendPoints = DisplayTrendSource.resolveTrendPoints(trendPoints, alarmSnapshot,
                            activeSensorSerial);
                    displayRate = DisplayTrendSource.resolveArrowRate(trendPoints, alarmSnapshot, viewMode, isMmol,
                            glucose.rate);
                } catch (Throwable t) {
                    // keep original rate if fails
                }

                Bitmap arrowBitmap = showArrow
                        ? NotificationChartDrawer.drawArrow(Applic.app, displayRate, isMmol, glucoseColor, arrowSize)
                        : null;

                // Keep the value supplied with this firing, as the full-screen alarm does.
                // Resolving it again from history can replace a low trigger with a higher
                // reading, or give a message-only alert a glucose value it never carried.
                CharSequence valueText = alarmGlucoseValue;

                // Construct RemoteViews using the same rich alert surface for every mode.
                RemoteViews remoteViews = new RemoteViews(Applic.app.getPackageName(),
                        R.layout.notification_material);
                RemoteViews remoteViewsExpanded = new RemoteViews(Applic.app.getPackageName(),
                        R.layout.notification_material_expanded);
                RemoteViews remoteViewsHeadsUp = new RemoteViews(Applic.app.getPackageName(),
                        R.layout.notification_material_heads_up);

                // "Forecast Low 4.0 mmol/L" -> "Forecast Low"; duration-carrying
                // messages (sensor expiry, missed reading) keep their numbers.
                final String badgeText = AlertDisplayText.notificationBadge(
                        AlertType.Companion.fromId(alertTypeId),
                        customAlertId != null && !customAlertId.isEmpty(),
                        message);
                final String alertMeta = timef.format(glucose.time);
                final String plainValueText = valueText.toString();

                GluNotBuilder.setVisibility(VISIBILITY_PUBLIC);
                GluNotBuilder.setContentTitle(badgeText);
                GluNotBuilder.setContentText(plainValueText);
                GluNotBuilder.setSubText(alertMeta);
                GluNotBuilder.setTicker(badgeText + " " + plainValueText);

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    Notification.Builder publicBuilder = mkbuilderintent(type, intent, false);
                    setIcon(publicBuilder, glvalue, glucose.sensorgen2);
                    publicBuilder
                            .setVisibility(VISIBILITY_PUBLIC)
                            .setContentTitle(badgeText)
                            .setContentText(plainValueText)
                            .setSubText(alertMeta);
                    GluNotBuilder.setPublicVersion(publicBuilder.build());
                }

                // Font Styling
                // Initialize ssb first!!
                android.text.SpannableStringBuilder ssb = new android.text.SpannableStringBuilder(valueText);

                String family = (fontWeight >= 500) ? "google-sans-medium" : "google-sans";
                ssb.setSpan(new android.text.style.TypefaceSpan(family), 0, ssb.length(),
                        android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE);
                if (fontSize != 1.0f)
                    ssb.setSpan(new android.text.style.RelativeSizeSpan(fontSize), 0, ssb.length(),
                            android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE);

                // Set Views (Collapsed)
                remoteViews.setTextViewText(R.id.notification_glucose, ssb);
                remoteViews.setTextColor(R.id.notification_glucose, glucoseColor);
                remoteViews.setTextViewTextSize(R.id.notification_glucose, android.util.TypedValue.COMPLEX_UNIT_SP,
                        24 * fontSize);

                remoteViews.setViewVisibility(R.id.notification_status, View.VISIBLE);
                remoteViews.setTextViewText(R.id.notification_status, badgeText);
                remoteViews.setTextColor(R.id.notification_status,
                        ((Applic.app.getResources().getConfiguration().uiMode
                                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                                == android.content.res.Configuration.UI_MODE_NIGHT_YES)
                                        ? 0xB3FFFFFF
                                        : 0x8A000000);
                remoteViews.setViewVisibility(R.id.notification_alert_badge, View.GONE);
                remoteViews.setViewVisibility(R.id.notification_meta, View.GONE);

                if (showArrow && arrowBitmap != null) {
                    remoteViews.setViewVisibility(R.id.notification_arrow, View.VISIBLE);
                    remoteViews.setImageViewBitmap(R.id.notification_arrow, arrowBitmap);
                } else {
                    remoteViews.setViewVisibility(R.id.notification_arrow, View.GONE);
                }

                // Hide Chart & Container
                remoteViews.setViewVisibility(R.id.notification_chart, View.GONE);
                remoteViews.setViewVisibility(R.id.chart_container, View.GONE);

                // Set Views (Expanded)
                remoteViewsExpanded.setTextViewText(R.id.notification_glucose, ssb);
                remoteViewsExpanded.setTextColor(R.id.notification_glucose, glucoseColor);
                remoteViewsExpanded.setTextViewTextSize(R.id.notification_glucose,
                        android.util.TypedValue.COMPLEX_UNIT_SP, 28 * fontSize);

                remoteViewsExpanded.setViewVisibility(R.id.notification_status, View.GONE);
                remoteViewsExpanded.setViewVisibility(R.id.notification_alert_badge, View.VISIBLE);
                remoteViewsExpanded.setTextViewText(R.id.notification_alert_badge, badgeText);
                remoteViewsExpanded.setViewVisibility(R.id.notification_meta, View.VISIBLE);
                remoteViewsExpanded.setTextViewText(R.id.notification_meta, alertMeta);

                if (showArrow && arrowBitmap != null) {
                    remoteViewsExpanded.setViewVisibility(R.id.notification_arrow, View.VISIBLE);
                    remoteViewsExpanded.setImageViewBitmap(R.id.notification_arrow, arrowBitmap);
                } else {
                    remoteViewsExpanded.setViewVisibility(R.id.notification_arrow, View.GONE);
                }

                // Hide Chart in Expanded too
                remoteViewsExpanded.setViewVisibility(R.id.notification_chart, View.GONE);
                remoteViewsExpanded.setViewVisibility(R.id.notification_alert_actions, View.VISIBLE);
                remoteViewsExpanded.setOnClickPendingIntent(R.id.notification_action_snooze, snoozePendingIntent);
                remoteViewsExpanded.setOnClickPendingIntent(R.id.notification_action_dismiss, dismissPendingIntent);
                if (!RestrictedMode.allowsAlarmStop()) {
                    // Restricted mode: snooze only. The receiver would turn Stop into a
                    // snooze anyway; hiding it keeps the button from saying otherwise.
                    remoteViewsExpanded.setViewVisibility(R.id.notification_action_dismiss, View.GONE);
                }

                remoteViewsHeadsUp.setTextViewText(R.id.notification_glucose, ssb);
                remoteViewsHeadsUp.setTextColor(R.id.notification_glucose, glucoseColor);
                remoteViewsHeadsUp.setTextViewTextSize(R.id.notification_glucose,
                        android.util.TypedValue.COMPLEX_UNIT_SP, 24 * fontSize);
                remoteViewsHeadsUp.setViewVisibility(R.id.notification_status, View.GONE);
                remoteViewsHeadsUp.setViewVisibility(R.id.notification_alert_badge, View.VISIBLE);
                remoteViewsHeadsUp.setTextViewText(R.id.notification_alert_badge, badgeText);
                remoteViewsHeadsUp.setViewVisibility(R.id.notification_meta, View.VISIBLE);
                remoteViewsHeadsUp.setTextViewText(R.id.notification_meta, alertMeta);
                remoteViewsHeadsUp.setViewVisibility(R.id.notification_alert_actions, View.VISIBLE);
                remoteViewsHeadsUp.setOnClickPendingIntent(R.id.notification_action_snooze, snoozePendingIntent);
                remoteViewsHeadsUp.setOnClickPendingIntent(R.id.notification_action_dismiss, dismissPendingIntent);
                if (!RestrictedMode.allowsAlarmStop()) {
                    // Restricted mode: snooze only. The receiver would turn Stop into a
                    // snooze anyway; hiding it keeps the button from saying otherwise.
                    remoteViewsHeadsUp.setViewVisibility(R.id.notification_action_dismiss, View.GONE);
                }

                if (showArrow && arrowBitmap != null) {
                    remoteViewsHeadsUp.setViewVisibility(R.id.notification_arrow, View.VISIBLE);
                    remoteViewsHeadsUp.setImageViewBitmap(R.id.notification_arrow, arrowBitmap);
                } else {
                    remoteViewsHeadsUp.setViewVisibility(R.id.notification_arrow, View.GONE);
                }

                final int badgeBackground = getAlertBadgeBackgroundRes(alertTypeId);
                final int primaryActionBackground = getAlertPrimaryActionBackgroundRes(alertTypeId);
                remoteViewsExpanded.setInt(R.id.notification_alert_badge, "setBackgroundResource", badgeBackground);
                remoteViewsHeadsUp.setInt(R.id.notification_alert_badge, "setBackgroundResource", badgeBackground);
                remoteViewsExpanded.setInt(R.id.notification_action_dismiss, "setBackgroundResource",
                        primaryActionBackground);
                remoteViewsHeadsUp.setInt(R.id.notification_action_dismiss, "setBackgroundResource",
                        primaryActionBackground);

                // Bind to Builder
                if (Build.VERSION.SDK_INT >= 24) {
                    GluNotBuilder.setStyle(new Notification.DecoratedCustomViewStyle());
                    GluNotBuilder.setCustomContentView(remoteViews);
                    GluNotBuilder.setCustomBigContentView(remoteViewsExpanded);
                    GluNotBuilder.setCustomHeadsUpContentView(remoteViewsHeadsUp);
                } else {
                    GluNotBuilder.setContent(remoteViews);
                }
                // --- RICH UI END ---

                Notification notif = GluNotBuilder.build();
                notif.when = glucose.time;
                notificationManager.notify(glucosealarmid, notif);
                // Lets a periodic update due for the same reading stand down; the alarm
                // itself is already out.
                PeriodicGlucoseUpdates.noteAlertNotificationPosted(glucose.time);
            }
        }
    }

    private void postWearAlert(String message, String channel, int kind) {
        final var prefs = AlertRepository.INSTANCE;
        final String dismiss = tk.glucodata.receivers.AlarmActionReceiver.ACTION_DISMISS;
        final String snooze = tk.glucodata.receivers.AlarmActionReceiver.ACTION_SNOOZE;
        final PendingIntent dismissIntent = wearAlertAction(kind, dismiss, 0);
        final PendingIntent snoozeIntent = wearAlertAction(kind, snooze, 1);
        final var builder = mkbuilderintent(channel, mkpending(), false)
                .setLocalOnly(true)
                .setSmallIcon(R.drawable.loss)
                .setContentTitle(message)
                .setCategory(Notification.CATEGORY_ALARM)
                .setDeleteIntent(prefs.loadNotificationDismissAction() == AlertNotificationDismissAction.SNOOZE
                        ? snoozeIntent : dismissIntent)
                .addAction(new Notification.Action.Builder(null, Applic.app.getString(R.string.snooze),
                        snoozeIntent).build());
        if (RestrictedMode.allowsAlarmStop()) {
            builder.addAction(new Notification.Action.Builder(null, Applic.app.getString(R.string.stop),
                    dismissIntent).build());
        }
        notificationManager.notify(wearGlucoseAlertId, builder.build());
    }

    private static PendingIntent wearAlertAction(int kind, String action, int offset) {
        final var intent = new Intent(Applic.app, tk.glucodata.receivers.AlarmActionReceiver.class)
                .setAction(action)
                .putExtra(tk.glucodata.receivers.AlarmActionReceiver.EXTRA_ALERT_TYPE_ID, kind);
        return PendingIntent.getBroadcast(Applic.app, 1000 + kind * 2 + offset, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static boolean isLowFamilyAlert(int alertTypeId) {
        return alertTypeId == 0 || alertTypeId == 5 || alertTypeId == 7;
    }

    private static boolean isHighFamilyAlert(int alertTypeId) {
        return alertTypeId == 1 || alertTypeId == 6 || alertTypeId == 8 || alertTypeId == 10;
    }

    private static int getAlertBadgeBackgroundRes(int alertTypeId) {
        if (isLowFamilyAlert(alertTypeId)) {
            return R.drawable.notification_alert_badge_low;
        }
        if (isHighFamilyAlert(alertTypeId)) {
            return R.drawable.notification_alert_badge_high;
        }
        return R.drawable.notification_alert_badge_neutral;
    }

    private static int getAlertPrimaryActionBackgroundRes(int alertTypeId) {
        if (isLowFamilyAlert(alertTypeId)) {
            return R.drawable.notification_alert_action_primary_low;
        }
        if (isHighFamilyAlert(alertTypeId)) {
            return R.drawable.notification_alert_action_primary_high;
        }
        return R.drawable.notification_alert_action_primary_neutral;
    }

    static public boolean alertseparate = false;

    static public PendingIntent mkpending() {
        return mkpending(null);
    }

    static public PendingIntent mkpending(String customAlertId) {
        {
            if (doLog) {
                Log.i(LOG_ID, "mkpending");
            }
            ;
        }
        ;
        Intent notifyIntent = new Intent(Applic.app, MainActivity.class);
        notifyIntent.putExtra(fromnotification, true);
        if (customAlertId != null && !customAlertId.isEmpty()) {
            notifyIntent.putExtra(EXTRA_CUSTOM_ALERT_ID, customAlertId);
        }
        notifyIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        notifyIntent.setAction(Intent.ACTION_MAIN);
        notifyIntent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(Applic.app, 0, notifyIntent, PendingIntent.FLAG_UPDATE_CURRENT | penmutable);
    }

    private Notification.Builder mkbuilderintent(String type, PendingIntent notifyPendingIntent) {
        // The phone never posts a summary for aa2. Android 16 can regroup this
        // orphan child with an alert, then cancel the foreground notification
        // when the automatic summary is removed after snooze/dismiss. Leave
        // phone grouping to Android so updates stay in its ungrouped bookkeeping.
        return mkbuilderintent(type, notifyPendingIntent, isWearable);
    }

    private Notification.Builder mkbuilderintent(String type, PendingIntent notifyPendingIntent,
            boolean groupWithService) {
        Notification.Builder GluNotBuilder;
        if (true) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                GluNotBuilder = new Notification.Builder(Applic.app, type);
            } else {
                GluNotBuilder = new Notification.Builder(Applic.app);
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                GluNotBuilder.setChannelId(type);
        }
        GluNotBuilder.setContentIntent(notifyPendingIntent).setOnlyAlertOnce(true);
        if (Build.VERSION.SDK_INT >= 20) {
            GluNotBuilder.setLocalOnly(false);
        }
        if (groupWithService && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
            GluNotBuilder.setGroup("aa2");
        }
        return GluNotBuilder;
    }

    // Helper to format "Value · Raw" consistently
    // Helper to format "Value · Raw" consistently
    // Helper to format "Value · Raw" consistently
    // Helper to format "Value · Raw" consistently
    // Helper to format "Value · Raw" with HTML styling and comma separator
    // Helper to format "Value · Raw" with HTML styling and comma separator
    private static CharSequence buildFormattedGlucoseText(CurrentDisplaySource.Snapshot resolved, float fallbackValue) {
        if (resolved == null) {
            return format(java.util.Locale.getDefault(), pureglucoseformat, fallbackValue);
        }

        final String valueText = resolved.getPrimaryStr();
        final String secondary = resolved.getSecondaryStr();
        final String tertiary = resolved.getTertiaryStr();
        if (secondary == null) {
            return valueText;
        }

        android.text.SpannableStringBuilder ssb = new android.text.SpannableStringBuilder();
        ssb.append(valueText);

        int secStart = ssb.length();
        ssb.append(" · ");
        ssb.append(secondary);
        ssb.setSpan(new android.text.style.ForegroundColorSpan(0xFF888888), secStart, ssb.length(),
                android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        ssb.setSpan(new android.text.style.RelativeSizeSpan(0.85f), secStart, ssb.length(),
                android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE);

        if (tertiary != null) {
            int terStart = ssb.length();
            ssb.append(" · ");
            ssb.append(tertiary);
            ssb.setSpan(new android.text.style.ForegroundColorSpan(0xFFAAAAAA), terStart, ssb.length(),
                    android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE);
            ssb.setSpan(new android.text.style.RelativeSizeSpan(0.7f), terStart, ssb.length(),
                    android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        }

        return ssb;
    }

    public static CharSequence formatGlucoseText(String value, float glvalue, java.util.List<GlucosePoint> points,
            int viewMode,
            long targetTime,
            String calibrationSensorId) {
        final boolean isMmol = Applic.unit == 1;
        final CurrentDisplaySource.Snapshot resolved = CurrentDisplaySource.resolveFromLive(
                value,
                glvalue,
                Float.NaN,
                CurrentGlucoseSource.normalizeTimeMillis(targetTime),
                calibrationSensorId,
                0,
                0,
                "notification",
                points != null ? points : java.util.Collections.emptyList(),
                viewMode,
                isMmol);
        return buildFormattedGlucoseText(resolved, glvalue);
    }

    // Helper for relative time "1m", "5m", "now"
    private String getRelativeTimeSpanString(Context context, long time) {
        long now = System.currentTimeMillis();
        long diff = now - time;
        if (diff < 60000) {
            return "now";
        } else {
            long mins = diff / 60000;
            return mins + "m";
        }
    }

    // UPDATE METHOD
    /** For callers that post the notification right away, so its announcement counts as made. */
    public Notification makearrownotification(int draw, float glvalue, String message, notGlucose glucose, String type,
            boolean once) {
        final GlucoseNotificationContent content =
                renderGlucoseNotification(draw, glvalue, message, glucose, type, once, null, false);
        PeriodicGlucoseUpdates.commitAnnouncement(content.announcedReadingMillis);
        return content.notification;
    }

    private static final int VOICE_READINGS_REQUEST = 8400;

    /**
     * The voice action the ongoing phone glucose notification offers when the user uses voice
     * readings: 0 none, 1 "Turn off voice", 2 "Turn on voice". Only spoken readings change;
     * alarms are untouched.
     */
    private static int voiceReadingsActionState(String type) {
        if (isWearable || !GLUCOSENOTIFICATION.equals(type)) return 0;
        try {
            if (!VoiceReadings.showInNotification(app) || !VoiceReadings.isInUse(app)) return 0;
            return VoiceReadings.isActive(app) ? 1 : 2;
        } catch (Throwable th) {
            Log.stack(LOG_ID, "voiceReadingsActionState", th);
            return 0;
        }
    }

    private static void addVoiceReadingsAction(Notification.Builder builder, int state) {
        if (state == 0) return;
        try {
            final boolean on = state == 1;
            final Intent intent = new Intent(app, tk.glucodata.receivers.VoiceReadingsReceiver.class)
                    .setAction(tk.glucodata.receivers.VoiceReadingsReceiver.ACTION_SET_VOICE)
                    .putExtra(tk.glucodata.receivers.VoiceReadingsReceiver.EXTRA_ON, !on);
            final PendingIntent pending = PendingIntent.getBroadcast(app, VOICE_READINGS_REQUEST, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | penmutable);
            builder.addAction(new Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(app,
                            on ? R.drawable.ic_voice_off : R.drawable.ic_voice_on),
                    app.getString(on ? R.string.voice_turn_off : R.string.voice_turn_on),
                    pending).build());
        } catch (Throwable th) {
            Log.stack(LOG_ID, "addVoiceReadingsAction", th);
        }
    }

    private boolean mayReusePublication(long inputsFingerprint) {
        if (isScreenInteractive()) return false;
        synchronized (foregroundPublicationLock) {
            return NotificationRefreshPolicy.mayReusePublication(
                    inputsFingerprint, publishedInputsFingerprint, keeprunning.theservice, publishedContentOwner,
                    android.os.SystemClock.elapsedRealtime() - publishedInputsAtElapsed);
        }
    }

    private static final class GlucoseNotificationContent {
        /** Null when a reusable render found its inputs already shown. */
        final Notification notification;
        final CurrentDisplaySource.Snapshot snapshot;
        /** {@link NotificationFingerprint} of the content; 0 when unknown. */
        final long fingerprint;
        /**
         * Hash of what the content is drawn from, without the chart's clock: equal means the
         * same picture with the time axis moved on. 0 when unknown.
         */
        final long inputsFingerprint;
        /**
         * The reading this content announces as a periodic update, 0 for none. Whoever
         * posts it reports the outcome to {@link PeriodicGlucoseUpdates}.
         */
        final long announcedReadingMillis;
        final long freshnessReadingMillis;

        GlucoseNotificationContent(Notification notification, CurrentDisplaySource.Snapshot snapshot,
                long fingerprint, long inputsFingerprint, long announcedReadingMillis, long freshnessReadingMillis) {
            this.notification = notification;
            this.snapshot = snapshot;
            this.fingerprint = fingerprint;
            this.inputsFingerprint = inputsFingerprint;
            this.announcedReadingMillis = announcedReadingMillis;
            this.freshnessReadingMillis = freshnessReadingMillis;
        }
    }

    private GlucoseNotificationContent renderGlucoseNotification(int draw, float glvalue, String message, notGlucose glucose,
            String type, boolean once, CurrentDisplaySource.Snapshot startupSnapshot,
            boolean snapshotAlreadyResolved) {
        return renderGlucoseNotification(draw, glvalue, message, glucose, type, once, startupSnapshot,
                snapshotAlreadyResolved, false, null, null, null);
    }

    /**
     * @param reusable stop before drawing, with a null notification, when the screen is off
     *                 and everything this would draw is already shown
     */
    private GlucoseNotificationContent renderGlucoseNotification(int draw, float glvalue, String message, notGlucose glucose,
            String type, boolean once, CurrentDisplaySource.Snapshot startupSnapshot,
            boolean snapshotAlreadyResolved, boolean reusable,
            List<NotificationMultiSensorSource.PeerCurrent> resolvedPeers,
            NotificationMultiSensorSource.PeerCurrent displayedPeer, String configuredPrimary) {
        final boolean customPhone = !isWearable && GLUCOSENOTIFICATION.equals(type);
        // 1. Determine Arrow
        float rate = glucose.rate;

        // 2. Build Chart
        long endT = System.currentTimeMillis();
        long startT = endT - 3 * 60 * 60 * 1000L;
        boolean isMmol = startupSnapshot != null ? startupSnapshot.isMmol() : Applic.unit == 1;
        final String activeSensorSerial = startupSnapshot != null ? startupSnapshot.getSensorId()
                : NotificationHistorySource.resolveSensorSerial(resolvePrimarySensorName());

        final CurrentDisplaySource.Snapshot resolvedDisplay = snapshotAlreadyResolved ? startupSnapshot
                : GLUCOSENOTIFICATION.equals(type)
                ? resolveNotificationCurrentSnapshot(activeSensorSerial)
                : null;

        java.util.List<GlucosePoint> chartPoints;
        try {
            chartPoints = NotificationHistorySource.getDisplayHistory(startT, isMmol, activeSensorSerial);
        } catch (Exception e) {
            chartPoints = new java.util.ArrayList<>();
        }

        // The canonical trend list: derived from the same rows before the chart's own
        // augmentation, so the arrow regresses over byte-identical points with the
        // dashboard hero and the computed-trend broadcast.
        java.util.List<GlucosePoint> nativePoints = DisplayTrendSource.resolveTrendPoints(
                DisplayTrendSource.endingAtShown(chartPoints, resolvedDisplay), resolvedDisplay,
                activeSensorSerial);

        // Status Logic & ViewMode extraction
        String statusText = "";
        int viewMode = startupSnapshot != null ? startupSnapshot.getViewMode() : 0;

        if (activeSensorSerial != null && SensorBluetooth.blueone != null) {
            for (SuperGattCallback cb : SensorBluetooth.mygatts()) {
                if (cb.SerialNumber != null && cb.SerialNumber.equals(activeSensorSerial)) {
                    statusText = cb.constatstatusstr;
                    break;
                }
            }
        }
        if (startupSnapshot == null && viewMode == 0) {
            viewMode = resolveSensorViewMode(activeSensorSerial);
        }

        // Keep the notification arrow aligned with the same 20-minute trend window the
        // dashboard TrendEngine uses, while still appending the live point before Room
        // persistence catches up.
        rate = DisplayTrendSource.resolveArrowRate(nativePoints, resolvedDisplay, viewMode, isMmol, rate);

        // If ViewMode == 3 (Combined), we force appending Raw if available
        boolean isRawMode = (viewMode == 1 || viewMode == 3);

        final CurrentDisplaySource.Snapshot fallbackDisplay = resolvedDisplay != null
                ? resolvedDisplay
                : CurrentDisplaySource.resolveFromLive(
                        glucose.value,
                        glvalue,
                        Float.NaN,
                        CurrentGlucoseSource.normalizeTimeMillis(glucose.time),
                        activeSensorSerial,
                        0,
                        0,
                        "notification",
                        nativePoints,
                        viewMode,
                        isMmol);

        final boolean primaryUnavailable = displayedPeer != null;
        if (!primaryUnavailable && fallbackDisplay != null) {
            NotificationMultiSensorSource.latestReadingMillis(activeSensorSerial, fallbackDisplay.getTimeMillis());
        }
        final CharSequence valueText = primaryUnavailable
                ? unavailableNotificationValue(latestNotificationReadingMillis(configuredPrimary, null))
                : buildFormattedGlucoseText(fallbackDisplay, glvalue);
        final float displayGlucoseValue = fallbackDisplay != null ? fallbackDisplay.getPrimaryValue() : glvalue;
        // One snapshot resolution per peer per update; reused for the value row
        // and (when enabled) the chart series below.
        final java.util.List<NotificationMultiSensorSource.PeerCurrent> peerCurrents =
                resolvedPeers != null ? resolvedPeers
                        : NotificationMultiSensorSource.peerCurrents(glucosetimeout, activeSensorSerial);
        final List<NotificationMultiSensorSource.PeerCurrent> remainingPeers;
        if (displayedPeer == null) {
            remainingPeers = peerCurrents;
        } else {
            remainingPeers = new java.util.ArrayList<>(peerCurrents);
            remainingPeers.remove(displayedPeer);
            if (configuredPrimary != null && !configuredPrimary.isEmpty()) {
                // Keep the configured main sensor's history on the chart during an outage.
                remainingPeers.add(new NotificationMultiSensorSource.PeerCurrent(
                        configuredPrimary, null, SensorVisuals.colorArgb(configuredPrimary)));
            }
        }
        long freshnessReadingMillis = fallbackDisplay != null ? fallbackDisplay.getTimeMillis() : 0L;
        for (var peer : remainingPeers) {
            if (peer.snapshot != null && (freshnessReadingMillis == 0L
                    || peer.snapshot.getTimeMillis() < freshnessReadingMillis)) {
                freshnessReadingMillis = peer.snapshot.getTimeMillis();
            }
        }
        final List<NotificationChartDrawer.ValueItem> peerValueItems =
                customPhone ? NotificationMultiSensorSource.timestampedValueItems(app, peerCurrents)
                        : NotificationMultiSensorSource.valueItems(peerCurrents);

        final List<String> displaySensorIds = new java.util.ArrayList<>(peerCurrents.size() + 1);
        displaySensorIds.add(activeSensorSerial);
        for (var peer : peerCurrents) displaySensorIds.add(peer.sensorId);
        int primaryDisplayColor = NotificationChartDrawer.notificationChartPrimaryValueColor(
                Applic.app, primaryUnavailable ? null : activeSensorSerial, displaySensorIds);
        int secondaryDisplayColor = NotificationChartDrawer.notificationChartSecondaryValueColor(Applic.app);
        int tertiaryDisplayColor = NotificationChartDrawer.notificationChartTertiaryValueColor(Applic.app);

        // ========== READ NOTIFICATION PREFERENCES ==========
        android.content.SharedPreferences prefs = Applic.app
                .getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE);

        float fontSize = prefs.getFloat("notification_font_size", 1.0f);
        int fontFamily = prefs.getInt("notification_font_family", 0); // 0=App, 1=System
        boolean useSystemFont = (fontFamily == 1);
        int fontWeight = prefs.getInt("notification_font_weight", 400);
        boolean showArrow = prefs.getBoolean("notification_show_arrow", true);
        float arrowSize = prefs.getFloat("notification_arrow_size", 1.0f);
        boolean showStatus = prefs.getBoolean("notification_show_status", true);
        boolean showIob = prefs.getBoolean("notification_show_iob", false);
        boolean showCob = prefs.getBoolean("notification_show_cob", false);
        boolean showDelta = prefs.getBoolean("notification_show_delta", false);
        int deltaIntervalMinutes = prefs.getInt("delta_interval_minutes", GlucoseDelta.DEFAULT_INTERVAL_MINUTES);
        boolean iobCobRiskColored = prefs.getBoolean("notification_iob_cob_risk_colored", false);
        boolean arrowForecastColored = prefs.getBoolean("glucose_arrow_forecast_colors_enabled", false);
        boolean showChart = prefs.getBoolean("notification_chart_enabled", true);
        boolean showChartCollapsed = prefs.getBoolean("notification_chart_collapsed", true);
        final boolean renderCharts = canRenderNotificationCharts(showChart || showChartCollapsed);
        showChart &= renderCharts;
        showChartCollapsed &= renderCharts;
        final boolean shadeNight = (Applic.app.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        boolean showTargetRange = prefs.getBoolean("notification_chart_target_range", true);

        // Optional GDH-style traffic coloring of the value (and arrow): green
        // in target range, yellow up to the alarm bounds, red beyond.
        if (!primaryUnavailable && prefs.getBoolean("glucose_value_range_colors_enabled", false)) {
            primaryDisplayColor = GlucoseRangeColors.trafficColorForValue(
                    displayGlucoseValue,
                    Natives.targetlow(), Natives.targethigh(),
                    Natives.alarmverylow(), Natives.alarmveryhigh(),
                    shadeNight, isMmol, primaryDisplayColor);
        }


        // Multi-sensor: arrows render inline next to each value inside the
        // glucose bitmap; the standalone arrow view would otherwise sit after
        // the peer values and look like it belongs to the last peer.
        boolean inlineMultiArrows = showArrow && !peerValueItems.isEmpty();

        // Arrow color: optionally driven by the 30-minute linear forecast
        // (value color says where you are, arrow color where you're heading).
        // Gated on data age: during a reconnect gap the trend window only
        // holds pre-gap points and must not paint a red forecast.
        int arrowColor = primaryDisplayColor;
        if (arrowForecastColored) {
            long latestDataMillis = CurrentGlucoseSource.normalizeTimeMillis(glucose.time);
            if (!nativePoints.isEmpty())
                latestDataMillis = Math.max(latestDataMillis,
                        nativePoints.get(nativePoints.size() - 1).timestamp);
            final long dataAgeMillis = latestDataMillis > 0
                    ? System.currentTimeMillis() - latestDataMillis
                    : Long.MAX_VALUE;
            final float toMgdl = isMmol ? 18.016f : 1.0f;
            final int trendRisk = TrendProjection.classify(
                    displayGlucoseValue * toMgdl,
                    rate,
                    dataAgeMillis,
                    TrendProjection.DEFAULT_HORIZON_MINUTES,
                    Natives.targetlow() * toMgdl, Natives.targethigh() * toMgdl,
                    Natives.alarmverylow() * toMgdl, Natives.alarmveryhigh() * toMgdl);
            if (trendRisk == TrendProjection.OUT)
                arrowColor = GlucoseRangeColors.valueOut(shadeNight);
            else if (trendRisk == TrendProjection.BORDERLINE)
                arrowColor = GlucoseRangeColors.valueBorderline(shadeNight);
        }

        final String sensorStatusText = showStatus && !primaryUnavailable
                ? resolveNotificationStatusText(activeSensorSerial, statusText) : "";

        // IOB goes before transport status when enabled.
        final var newStatusText = new android.text.SpannableStringBuilder();
        if (showIob || showCob) {
            CharSequence iobLine = JournalIobAccess.notificationLine(prefs, showIob, showCob,
                    iobCobRiskColored, shadeNight, displayGlucoseValue, isMmol);
            if (doLog)
                Log.i(LOG_ID, "notification iobLine=" + iobLine);
            if (iobLine != null) newStatusText.append(iobLine);
        }
        if (!sensorStatusText.isEmpty()) {
            if (newStatusText.length() > 0) newStatusText.append(" · ");
            newStatusText.append(sensorStatusText);
        }
        final String deltaText = DisplayDeltaSource.format(
                showDelta && !primaryUnavailable, chartPoints, activeSensorSerial,
                fallbackDisplay == null ? 0L : fallbackDisplay.getTimeMillis(), viewMode, isMmol,
                deltaIntervalMinutes, endT, glucosetimeout);
        if (!deltaText.isEmpty()) {
            if (newStatusText.length() > 0) newStatusText.insert(0, " · ");
            newStatusText.insert(0, deltaText);
        }

        // Create Safe Context with System Density (Fix for Low DPI/Large Text modes
        // where Applic.app is stale)
        Context safeContext = Applic.app;
        if (showChartCollapsed || showChart) {
            try {
                android.util.DisplayMetrics systemDm = android.content.res.Resources.getSystem().getDisplayMetrics();
                android.content.res.Configuration config = new android.content.res.Configuration(
                        Applic.app.getResources().getConfiguration());
                config.densityDpi = (int) (systemDm.density * 160f);
                safeContext = Applic.app.createConfigurationContext(config);
            } catch (Throwable t) {
                // fallback to app context if creation fails
            }
        }
        final java.util.List<NotificationChartDrawer.PeerSeries> peerChartSeries =
                (showChartCollapsed || showChart)
                        ? NotificationMultiSensorSource.peerSeries(remainingPeers, startT, isMmol)
                        : java.util.Collections.emptyList();
        final NotificationPredictionBatch predictionBatch = (showChartCollapsed || showChart)
                ? new NotificationPredictionBatch() : null;
        final boolean hasCalibration = (showChartCollapsed || showChart)
                && NightscoutCalibration.hasCalibrationForViewMode(activeSensorSerial, viewMode);
        if (showChartCollapsed || showChart) {
            chartPoints = DisplayTrendSource.augmentHistory(chartPoints, resolvedDisplay, activeSensorSerial, startT);
        }
        // The resolved chart: values and main/secondary look decided once, by
        // the same builder the dashboard uses, from the same record. The
        // painter paints what it is handed.
        final tk.glucodata.chart.HistoryChartModel chartModel =
                (showChartCollapsed || showChart)
                        ? NotificationChartModelSource.build(safeContext, chartPoints, activeSensorSerial, viewMode,
                                hasCalibration, peerChartSeries, startT, true, true)
                        : null;

        // Stop here when none of it changed. Only while nobody is looking: with the screen on
        // the chart's time axis should keep up, and a setting may have changed that is not
        // compared. A periodic announcement is decided per render, so it needs every one.
        final int voiceAction = voiceReadingsActionState(type);
        long inputsFingerprint = 0L;
        if (customPhone) {
            try {
                final NotificationFingerprint inputs = new NotificationFingerprint()
                        .add(type).add(once).add(activeSensorSerial).add(displayedPeer != null)
                        .add(valueText).add(primaryDisplayColor)
                        .add(secondaryDisplayColor).add(tertiaryDisplayColor).add(rate).add(arrowColor)
                        .add(isMmol).add(newStatusText).add(shadeNight).add(displayGlucoseValue)
                        .add(glucose.sensorgen2).add((long) voiceAction)
                        .add(fallbackDisplay != null ? fallbackDisplay.getTimeMillis() : 0L)
                        .add((long) Applic.app.getResources().getConfiguration().hashCode())
                        .addPresentationPrefs(prefs)
                        .add(showChartCollapsed).add(showChart).add(hasCalibration).add((long) viewMode);
                for (NotificationChartDrawer.ValueItem peer : peerValueItems) {
                    inputs.add(peer.text).add(peer.color).add(peer.rate);
                }
                if (showChartCollapsed || showChart) {
                    inputs.addPoints(chartPoints, isMmol).addModel(chartModel, isMmol);
                    for (NotificationChartDrawer.PeerSeries peer : peerChartSeries) {
                        inputs.add(peer.sensorId).addPoints(peer.points, isMmol);
                    }
                }
                inputsFingerprint = inputs.value();
            } catch (Throwable th) {
                Log.stack(LOG_ID, "notificationInputs", th);
            }
            if (reusable && !NotificationForwardingSettings.isPeriodicEnabled(prefs)
                    && mayReusePublication(inputsFingerprint)) {
                return new GlucoseNotificationContent(null, fallbackDisplay, 0L, inputsFingerprint, 0L,
                        freshnessReadingMillis);
            }
        }
        BatteryTrace.bump(
                "notify.glucose.render",
                20L,
                "interactive=" + isScreenInteractive());

        // Render Arrow (Color + Size from Preferences) - still bitmap for colored
        // vector
        Bitmap arrowBitmap = (showArrow && !inlineMultiArrows)
                ? NotificationChartDrawer.drawArrow(Applic.app, rate, isMmol, arrowColor, arrowSize)
                : null;

        RemoteViews remoteViews;
        RemoteViews remoteViewsExpanded;
        if (customPhone) {
            final float primaryRate = primaryUnavailable ? Float.NaN : rate;
            remoteViews = CustomGlucoseNotification.values(Applic.app, false, valueText, primaryDisplayColor,
                    secondaryDisplayColor, tertiaryDisplayColor, peerValueItems, primaryRate, arrowColor,
                    isMmol, fontSize, fontWeight, useSystemFont, prefs.getBoolean("notification_large_trend_arrow", false),
                    showArrow, arrowSize, newStatusText, shadeNight);
            remoteViewsExpanded = CustomGlucoseNotification.values(Applic.app, true, valueText, primaryDisplayColor,
                    secondaryDisplayColor, tertiaryDisplayColor, peerValueItems, primaryRate, arrowColor,
                    isMmol, fontSize, fontWeight, useSystemFont, prefs.getBoolean("notification_large_trend_arrow", false),
                    showArrow, arrowSize, newStatusText, shadeNight);
        } else {
            remoteViews = new RemoteViews(Applic.app.getPackageName(), R.layout.notification_material);
            remoteViewsExpanded = new RemoteViews(Applic.app.getPackageName(),
                    R.layout.notification_material_regular_expanded);
            RemoteViews[] layouts = { remoteViews, remoteViewsExpanded };
            for (int index = 0; index < layouts.length; index++) {
                RemoteViews views = layouts[index];
                Bitmap values = NotificationChartDrawer.drawMultiGlucoseText(Applic.app, valueText.toString(),
                        primaryDisplayColor, secondaryDisplayColor, tertiaryDisplayColor, peerValueItems,
                        fontSize * (index == 0 ? 1f : 1.166f), fontWeight, useSystemFont,
                        inlineMultiArrows ? rate : Float.NaN, isMmol, arrowSize);
                views.setViewVisibility(R.id.notification_glucose, View.GONE);
                views.setViewVisibility(R.id.notification_glucose_image, View.VISIBLE);
                views.setImageViewBitmap(R.id.notification_glucose_image, values);
                views.setViewVisibility(R.id.notification_arrow, arrowBitmap == null ? View.GONE : View.VISIBLE);
                if (arrowBitmap != null) views.setImageViewBitmap(R.id.notification_arrow, arrowBitmap);
                boolean hasStatus = newStatusText != null && newStatusText.length() > 0;
                views.setViewVisibility(R.id.notification_status, hasStatus ? View.VISIBLE : View.GONE);
                if (hasStatus) {
                    views.setTextViewText(R.id.notification_status, newStatusText);
                    views.setTextColor(R.id.notification_status, shadeNight ? 0xB3FFFFFF : 0x8A000000);
                }
            }
        }

        // Set Chart
        Bitmap chartBitmapCollapsed = null;
        Bitmap chartBitmapExpanded = null;

        if (showChartCollapsed) {
            // Collapsed chart: Limit height to 48dp based on SYSTEM density
            float density = android.content.res.Resources.getSystem().getDisplayMetrics().density;
            int collapsedHeight = (int) (48 * density);
            if (collapsedHeight < 48)
                collapsedHeight = 48;

            // Use safeContext and explicit height
            chartBitmapCollapsed = NotificationChartDrawer.drawChartWithPrediction(safeContext, chartPoints, 0, collapsedHeight,
                    isMmol,
                    viewMode, showTargetRange, hasCalibration, true, activeSensorSerial, peerChartSeries, chartModel, predictionBatch);
        }

        if (showChart) {
            // Custom image content uses FIT_CENTER, preserving the full chart.
            chartBitmapExpanded = NotificationChartDrawer.drawChartWithPrediction(safeContext, chartPoints, 0, 0, isMmol,
                    viewMode, showTargetRange, hasCalibration, false, activeSensorSerial, peerChartSeries, chartModel, predictionBatch);
        }

        if (customPhone) {
            CustomGlucoseNotification.chart(remoteViews, showChartCollapsed ? chartBitmapCollapsed : null);
            CustomGlucoseNotification.chart(remoteViewsExpanded, showChart ? chartBitmapExpanded : null);
        } else {
            if (showChartCollapsed && chartBitmapCollapsed != null) {
                setImageViewBitmapIfPresent(remoteViews, R.id.notification_chart, chartBitmapCollapsed);
                remoteViews.setViewVisibility(R.id.chart_container, View.VISIBLE);
                remoteViews.setViewVisibility(R.id.notification_chart, View.VISIBLE);
            } else {
                remoteViews.setViewVisibility(R.id.chart_container, View.GONE);
                remoteViews.setViewVisibility(R.id.notification_chart, View.GONE);
            }

            if (showChart && chartBitmapExpanded != null) {
                setImageViewBitmapIfPresent(remoteViewsExpanded, R.id.notification_chart, chartBitmapExpanded);
                remoteViewsExpanded.setViewVisibility(R.id.notification_chart, View.VISIBLE);
            } else {
                remoteViewsExpanded.setViewVisibility(R.id.notification_chart, View.GONE);
            }
        }

        // 4. Bind to Builder
        var GluNotBuilder = mkbuilder(type);
        GluNotBuilder.setOnlyAlertOnce(once);

        // Standard fields carry the value/status/unit fallback for TalkBack and system
        // notification surfaces that ignore the custom content. The ongoing phone
        // notification carries them only with the standard-text setting, or on the post
        // that announces a periodic update: listener apps (watch companions) forward
        // every post of a notification that has them.
        if (!customPhone) {
            GluNotBuilder.setContentTitle(valueText != null && valueText.length() > 0
                    ? valueText.toString() + " " + app.getString(isMmol ? R.string.mmolL : R.string.mgdL)
                    : message);
            if (newStatusText != null && newStatusText.length() > 0) {
                GluNotBuilder.setContentText(newStatusText.toString());
            }
        }
        String standardTitle = null;
        String standardText = null;
        long announcedReadingMillis = 0L;
        // Peer-only content is local presentation. Keep the primary reading's
        // standard/periodic forwarding contract during a primary outage.
        if (customPhone && displayedPeer == null) {
            final boolean always = NotificationForwardingSettings.isStandardTextEnabled(prefs);
            final long readingMillis = fallbackDisplay != null ? fallbackDisplay.getTimeMillis() : 0L;
            // Periodic updates: text on the announcing post only, with the measurement
            // time as its body (some watch apps skip notifications without one). A due
            // reading settles first so its alerts can stand in for the announcement.
            final int periodic = always || readingMillis <= 0L ? PeriodicGlucoseUpdates.NOT_DUE
                    : PeriodicGlucoseUpdates.claim(readingMillis, displayGlucoseValue);
            final boolean announce = periodic == PeriodicGlucoseUpdates.ANNOUNCE;
            if (periodic == PeriodicGlucoseUpdates.LATER) {
                schedulePeriodicAnnouncement();
            }
            if (always || announce) {
                final java.util.ArrayList<CharSequence> peerTexts = new java.util.ArrayList<>();
                for (var peer : NotificationMultiSensorSource.valueItems(peerCurrents)) {
                    peerTexts.add(peer.text);
                }
                standardTitle = GlucoseNotificationText.title(valueText, peerTexts, showArrow ? rate : Float.NaN);
            }
            if (always) {
                standardText = newStatusText != null && newStatusText.length() > 0 ? newStatusText.toString() : null;
            } else if (announce) {
                standardText = android.text.format.DateFormat.getTimeFormat(app)
                        .format(new java.util.Date(readingMillis));
                announcedReadingMillis = readingMillis;
            }
        }

        // The chart may temporarily use a live peer as its leading series, but the
        // status icon must keep the configured primary and the original peer order.
        if (customPhone) {
            setIcon(GluNotBuilder, displayGlucoseValue, glucose.sensorgen2,
                    peerValueItems, primaryUnavailable);
        } else {
            setIcon(GluNotBuilder, displayGlucoseValue, glucose.sensorgen2,
                    NotificationMultiSensorSource.valueItems(remainingPeers));
        }

        GluNotBuilder.setVisibility(VISIBILITY_PUBLIC);

        // Voice readings: one tap from the shade, for those who use them (#840).
        // Part of the fingerprints, so a change made anywhere reposts the button.
        addVoiceReadingsAction(GluNotBuilder, voiceAction);

        if (customPhone) {
            CustomGlucoseNotification.apply(GluNotBuilder, standardTitle, standardText,
                    remoteViews, remoteViewsExpanded);
        } else {
            GluNotBuilder.setStyle(new Notification.DecoratedCustomViewStyle());
            GluNotBuilder.setCustomContentView(remoteViews);
            GluNotBuilder.setCustomBigContentView(remoteViewsExpanded);
        }

        // Standard priority logic
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && (isWearable || !GLUCOSENOTIFICATION.equals(type))) {
            GluNotBuilder.setTimeoutAfter(glucosetimeout);
        }
        if (isWearable) {
            GluNotBuilder.setAutoCancel(true);
        }
        if (once)
            GluNotBuilder.setPriority(Notification.PRIORITY_DEFAULT);
        else {
            GluNotBuilder.setPriority(Notification.PRIORITY_HIGH);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                // Use CATEGORY_STATUS for regular updates, ALARM for actual alarms (kind logic
                // omitted here for simplicity or passed via 'once' equivalent?)
                // Actually 'kind' was passed but unused in my snippet?
                // Let's assume standard behavior.
                GluNotBuilder.setCategory(Notification.CATEGORY_ALARM);
            }
        }

        // Header timestamp is the reading actually displayed (the preferred resolved
        // display, including its fallback), never render time and never the blindly
        // passed incoming argument. Without a valid displayed reading no timestamp
        // is fabricated: the header time is hidden instead.
        applyReadingHeaderTimestamp(GluNotBuilder,
                fallbackDisplay != null ? fallbackDisplay.getTimeMillis() : 0L);

        Notification notif = GluNotBuilder.build();

        long fingerprint = 0L;
        if (customPhone) {
            try {
                final NotificationFingerprint content = new NotificationFingerprint()
                        .add(type).add(once).add(standardTitle).add(standardText)
                        .add(valueText).add(primaryDisplayColor).add(secondaryDisplayColor)
                        .add(tertiaryDisplayColor).add(rate).add(arrowColor).add(isMmol)
                        .add(newStatusText).add(shadeNight).add(displayGlucoseValue)
                        .add(glucose.sensorgen2)
                        .add((long) voiceAction)
                        .add(fallbackDisplay != null ? fallbackDisplay.getTimeMillis() : 0L)
                        .add((long) Applic.app.getResources().getConfiguration().hashCode())
                        .addPresentationPrefs(prefs)
                        .add(showChartCollapsed ? chartBitmapCollapsed : null)
                        .add(showChart ? chartBitmapExpanded : null);
                for (NotificationChartDrawer.ValueItem peer : peerValueItems) {
                    content.add(peer.text).add(peer.color).add(peer.rate);
                }
                fingerprint = content.value();
            } catch (Throwable th) {
                Log.stack(LOG_ID, "notificationFingerprint", th);
            }
        }
        return new GlucoseNotificationContent(notif, fallbackDisplay, fingerprint, inputsFingerprint,
                announcedReadingMillis, freshnessReadingMillis);
    }

    Notification getforgroundnotification() {
        // Use custom layout even for initial notification to show Graph Grid
        final String message = app
                .getString(SensorBluetooth.blueone != null ? R.string.connectwithsensor : R.string.exchangedata);

        if (!isWearable) {
            // The no-reading surface is service status; restored or genuine readings
            // take the normal rendering path.
            return makeRestoreStatusNotification(message);
        }

        long endT = System.currentTimeMillis();
        long startT = endT - 3 * 60 * 60 * 1000L;
        boolean isMmol = Applic.unit == 1;
        final String activeSensorSerial = NotificationHistorySource.resolveSensorSerial(resolvePrimarySensorName());

        final CurrentDisplaySource.Snapshot current = resolveNotificationCurrentSnapshot(activeSensorSerial);

        java.util.List<GlucosePoint> chartPoints;
        try {
            chartPoints = NotificationHistorySource.getDisplayHistory(startT, isMmol, activeSensorSerial);
        } catch (Exception e) {
            chartPoints = new java.util.ArrayList<>();
        }

        // Same canonical trend list as the update path, the dashboard hero and the broadcast.
        java.util.List<GlucosePoint> nativePoints = DisplayTrendSource.resolveTrendPoints(
                DisplayTrendSource.endingAtShown(chartPoints, current), current,
                activeSensorSerial);

        // Identify ViewMode for Startup
        int viewMode = 0;
        if (viewMode == 0) {
            try {
                String sensorName = activeSensorSerial;
                if (sensorName == null || sensorName.isEmpty()) {
                    sensorName = resolvePrimarySensorName();
                }
                viewMode = resolveSensorViewMode(sensorName);
            } catch (Throwable t) {
            }
        }

        // Startup Text using the shared current-value resolver.
        CharSequence startupValue = "---";
        long startupReadingMillis = current != null ? current.getTimeMillis() : 0L;
        if (current != null) {
            startupValue = current.getFullFormatted();
        } else if (!chartPoints.isEmpty()) {
            // Fallback if Natives.lastglucose() is not ready but history is
            // Manual fall back logic if formatGlucoseText can't be used (no string value)
            GlucosePoint latest = chartPoints.get(chartPoints.size() - 1);
            // Also check staleness of history
            long now = System.currentTimeMillis();
            if (Math.abs(now - latest.timestamp) < 15 * 60 * 1000L) {
                startupReadingMillis = latest.timestamp;
                String vStr = format(usedlocale, pureglucoseformat, latest.value);

                if (viewMode == 3 && latest.rawValue > 0.1f) {
                    String rStr = format(usedlocale, pureglucoseformat, latest.rawValue);
                    // startupValue = rStr + " · " + vStr;
                    startupValue = rStr + "/ " + vStr;
                } else {
                    startupValue = vStr;
                }
            }
        }
        // Check if chart is enabled
        // Check if chart is enabled
        android.content.SharedPreferences prefs = Applic.app
                .getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE);
        boolean showChart = canRenderNotificationCharts(prefs.getBoolean("notification_chart_enabled", true));
        float fontSize = prefs.getFloat("notification_font_size", 1.0f);
        int fontWeight = prefs.getInt("notification_font_weight", 400);
        int fontFamily = prefs.getInt("notification_font_family", 0); // 0=App, 1=System

        Bitmap chartBitmapCollapsed = null;
        Bitmap chartBitmapExpanded = null;

        if (showChart && (current != null || !chartPoints.isEmpty())) {
            chartPoints = DisplayTrendSource.augmentHistory(chartPoints, current, activeSensorSerial, startT);
            final NotificationPredictionBatch predictionBatch = new NotificationPredictionBatch();
            // Create Safe Context for Startup Notification too
            Context safeContext = Applic.app;
            try {
                android.util.DisplayMetrics systemDm = android.content.res.Resources.getSystem().getDisplayMetrics();
                android.content.res.Configuration config = new android.content.res.Configuration(
                        Applic.app.getResources().getConfiguration());
                config.densityDpi = (int) (systemDm.density * 160f);
                safeContext = Applic.app.createConfigurationContext(config);
            } catch (Throwable t) {
            }

            float density = android.content.res.Resources.getSystem().getDisplayMetrics().density;
            int collapsedHeight = (int) (48 * density);
            if (collapsedHeight < 48)
                collapsedHeight = 48;

            // The same resolved model as the main notification and the
            // dashboard, so this surface cannot disagree with them about a
            // minute the user has already been shown. No peers here and no
            // calibration, as before.
            final tk.glucodata.chart.HistoryChartModel startupModel = NotificationChartModelSource.build(
                    safeContext, chartPoints, activeSensorSerial, viewMode, false,
                    java.util.Collections.<NotificationChartDrawer.PeerSeries>emptyList(), startT, false);

            // Collapsed: Compact Mode = TRUE, Height 48dp
            chartBitmapCollapsed = NotificationChartDrawer.drawChartWithPrediction(safeContext, chartPoints, 0, collapsedHeight,
                    isMmol,
                    viewMode, true, false, true, activeSensorSerial,
                    java.util.Collections.<NotificationChartDrawer.PeerSeries>emptyList(), startupModel, predictionBatch);

            // Expanded: Compact Mode = FALSE, Height 256dp (via 0)
            chartBitmapExpanded = NotificationChartDrawer.drawChartWithPrediction(safeContext, chartPoints, 0, 0, isMmol,
                    viewMode, true, false, false, activeSensorSerial,
                    java.util.Collections.<NotificationChartDrawer.PeerSeries>emptyList(), startupModel, predictionBatch);
        }

        Bitmap arrowBitmap;

        // Semantic Color Logic for Startup
        float colorVal = 0f;
        if (current != null) {
            colorVal = current.getPrimaryValue();
        } else if (!chartPoints.isEmpty()) {
            colorVal = chartPoints.get(chartPoints.size() - 1).value;
        }
        int glucoseColor = NotificationChartDrawer.getGlucoseColor(Applic.app, colorVal, isMmol);

        float startupRate = DisplayTrendSource.resolveArrowRate(nativePoints, current, viewMode, isMmol, 0f);

        arrowBitmap = NotificationChartDrawer.drawArrow(Applic.app, startupRate, isMmol,
                glucoseColor);

        // Use native TextView for startup value
        RemoteViews remoteViews = new RemoteViews(Applic.app.getPackageName(), R.layout.notification_material);

        // Apply Font Logic
        // Hoisted variables
        android.text.SpannableStringBuilder ssb = new android.text.SpannableStringBuilder(startupValue);
        CharSequence finalText = ssb;
        String family = "sans-serif";
        boolean isBold = false;

        if (fontFamily == 0) { // App Font (IBM Plex) - Render as Bitmap
            remoteViews.setViewVisibility(R.id.notification_glucose, View.GONE);
            remoteViews.setViewVisibility(R.id.notification_glucose_image, View.VISIBLE);

            try {
                // Measure text using TextPaint to support Spans
                android.text.TextPaint textPaint = new android.text.TextPaint();
                textPaint.setAntiAlias(true);
                textPaint.setColor(glucoseColor);
                textPaint.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                        24 * fontSize, Applic.app.getResources().getDisplayMetrics()));

                android.graphics.Typeface tf = androidx.core.content.res.ResourcesCompat.getFont(Applic.app,
                        R.font.ibm_plex_sans_var);
                textPaint.setTypeface(tf);
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    textPaint.setFontVariationSettings("'wght' " + fontWeight + ", 'wdth' 100");
                }

                int desiredWidth = (int) Math.ceil(android.text.Layout.getDesiredWidth(startupValue, textPaint));
                // Add padding
                int width = desiredWidth + 4;
                if (width <= 0)
                    width = 100;

                // Create StaticLayout
                // Use deprecated constructor for broad compatibility (or logic check)
                // For simplicity in this file, standard deprecated constructor works well on
                // Android.
                android.text.StaticLayout layout = new android.text.StaticLayout(startupValue, textPaint, width,
                        android.text.Layout.Alignment.ALIGN_NORMAL, 1.0f, 0.0f, false);

                int height = layout.getHeight() + 4;
                if (height <= 0)
                    height = 50;

                android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(width, height,
                        android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);

                // Draw layout
                canvas.translate(2, 2); // padding
                layout.draw(canvas);

                remoteViews.setImageViewBitmap(R.id.notification_glucose_image, bmp);

            } catch (Exception e) {
                // Fallback to text view if bitmap creation fails
                remoteViews.setViewVisibility(R.id.notification_glucose, View.VISIBLE);
                remoteViews.setViewVisibility(R.id.notification_glucose_image, View.GONE);
                remoteViews.setTextViewText(R.id.notification_glucose, startupValue);
            }

        } else { // System Font (Google Sans / Roboto) - Use TextView
            remoteViews.setViewVisibility(R.id.notification_glucose, View.VISIBLE);
            remoteViews.setViewVisibility(R.id.notification_glucose_image, View.GONE);

            remoteViews.setViewVisibility(R.id.notification_glucose_image, View.GONE);

            // ssb already initialized above

            if (fontWeight >= 500) {
                family = "google-sans-medium";
            } else {
                family = "google-sans";
            }
            // If system defaults to sans-serif because google-sans missing, it handles it.

            ssb.setSpan(new android.text.style.TypefaceSpan(family), 0, ssb.length(),
                    android.text.Spannable.SPAN_INCLUSIVE_INCLUSIVE);

            if (fontSize != 1.0f) {
                ssb.setSpan(new android.text.style.RelativeSizeSpan(fontSize), 0, ssb.length(),
                        android.text.Spannable.SPAN_INCLUSIVE_INCLUSIVE);
            }

            remoteViews.setTextViewText(R.id.notification_glucose, ssb);
            remoteViews.setTextColor(R.id.notification_glucose, glucoseColor);
            remoteViews.setTextViewTextSize(R.id.notification_glucose, android.util.TypedValue.COMPLEX_UNIT_SP,
                    24 * fontSize);

            // Do not call setFontVariationSettings via RemoteViews: some OEMs (Huawei/EMUI)
            // reject this method and crash with RemoteServiceException (bad notification).

            finalText = ssb;
        }

        remoteViews.setImageViewBitmap(R.id.notification_arrow, arrowBitmap);

        if (showChart && chartBitmapCollapsed != null) {
            remoteViews.setViewVisibility(R.id.chart_container, View.VISIBLE);
            remoteViews.setImageViewBitmap(R.id.notification_chart, chartBitmapCollapsed);
            remoteViews.setViewVisibility(R.id.notification_chart, View.VISIBLE);
        } else {
            remoteViews.setViewVisibility(R.id.chart_container, View.GONE);
            remoteViews.setViewVisibility(R.id.notification_chart, View.GONE);
        }

        // Apply Style to Status Text (message)
        CharSequence styledMessage = message;
        if (message != null && !message.isEmpty()) {
            android.text.SpannableStringBuilder ssbMsg = new android.text.SpannableStringBuilder(message);
            ssbMsg.setSpan(new android.text.style.TypefaceSpan(family), 0, ssbMsg.length(),
                    android.text.Spannable.SPAN_INCLUSIVE_INCLUSIVE);
            if (isBold) {
                ssbMsg.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0,
                        ssbMsg.length(), android.text.Spannable.SPAN_INCLUSIVE_INCLUSIVE);
            }
            styledMessage = ssbMsg;
        }

        // Same explicit night-aware color as the live notification — the
        // layout's theme attribute renders near-invisible on dark shades.
        final boolean startupShadeNight = (Applic.app.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        final int startupStatusColor = startupShadeNight ? 0xB3FFFFFF : 0x8A000000;
        remoteViews.setViewVisibility(R.id.notification_status, View.VISIBLE);
        remoteViews.setTextViewText(R.id.notification_status, styledMessage);
        remoteViews.setTextColor(R.id.notification_status, startupStatusColor);

        RemoteViews remoteViewsExpanded = new RemoteViews(Applic.app.getPackageName(),
                R.layout.notification_material_regular_expanded);
        remoteViewsExpanded.setTextViewText(R.id.notification_glucose, finalText);
        remoteViewsExpanded.setTextColor(R.id.notification_glucose, glucoseColor);
        // Apply size and weight to expanded startup notification
        remoteViewsExpanded.setTextViewTextSize(R.id.notification_glucose, android.util.TypedValue.COMPLEX_UNIT_SP,
                28 * fontSize);
        // Keep expanded RemoteViews free of font-variation method calls for OEM compatibility.

        remoteViewsExpanded.setImageViewBitmap(R.id.notification_arrow, arrowBitmap);

        if (showChart && chartBitmapExpanded != null) {
            remoteViewsExpanded.setImageViewBitmap(R.id.notification_chart, chartBitmapExpanded);
            remoteViewsExpanded.setViewVisibility(R.id.notification_chart, View.VISIBLE);
        } else {
            remoteViewsExpanded.setViewVisibility(R.id.notification_chart, View.GONE);
        }
        remoteViewsExpanded.setViewVisibility(R.id.notification_status, View.VISIBLE);
        remoteViewsExpanded.setTextViewText(R.id.notification_status, styledMessage);
        remoteViewsExpanded.setTextColor(R.id.notification_status, startupStatusColor);

        var GluNotBuilder = mkbuilder(GLUCOSENOTIFICATION);
        if (Build.VERSION.SDK_INT >= 24) {
            GluNotBuilder.setStyle(new Notification.DecoratedCustomViewStyle());
            GluNotBuilder.setCustomContentView(remoteViews);
            GluNotBuilder.setCustomBigContentView(remoteViewsExpanded);
        } else {
            GluNotBuilder.setContent(remoteViews);
        }
        GluNotBuilder.setSmallIcon(R.drawable.novalue).setOnlyAlertOnce(true).setContentTitle(message);
        // The header carries the actual reading shown, if any. With no data no
        // timestamp is fabricated and no empty chart is rendered as data.
        applyReadingHeaderTimestamp(GluNotBuilder, startupReadingMillis);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            GluNotBuilder.setVisibility(VISIBILITY_PUBLIC);
            GluNotBuilder.setCategory(Notification.CATEGORY_SERVICE);
        }
        GluNotBuilder.setOngoing(true);
        Notification not = GluNotBuilder.build();
        not.flags |= FLAG_ONGOING_EVENT;
        return not;
    }

    private Notification.Builder mkbuilder(String type) {
        var build = mkbuilderintent(type, mkpending());
        build.setDeleteIntent(DeleteReceiver.getDeleteIntent());
        return build;
    }

    // static final private boolean alertseperate=true;

    void fornotify(Notification notif) {
        {
            if (doLog) {
                Log.i(LOG_ID, "fornotify ");
            }
            // Notify AOD/widgets of update immediately. The shared data-refresh
            // path also emits this, so the helper rate-limits duplicate sends.
            GlucoseUpdateBroadcaster.send(Applic.app);

            ;
        }
        ;
        if (isWearable) {
            var ongoing = OngoingNotificationAccess.get();
            if (ongoing != null) ongoing.updateStatus(Applic.app, glucosenotificationid);
            notificationManager.notify(glucosealarmid, notif);
        } else {
            synchronized (foregroundPublicationLock) {
                publishPhoneForegroundLocked(notif);
            }
        }
    }
    // static final long glucosetimeout=1000*60*3;

    /** Records a primary link outage for the ongoing display and Wear loss status. */
    static void notifySignalLoss(long lastReadingMillis) {
        synchronized (signalLossLock) {
            signalLossLastReadingMillis = lastReadingMillis;
            ++signalLossGeneration;
            signalLossActive = true;
            if (Applic.app == null) return;
            init(Applic.app);
            final Notify notify = onenot;
            if (notify != null) notify.signalLoss(lastReadingMillis);
        }
    }

    /**
     * Re-post only the outage that was active when the caller observed it. A reading or
     * sensor switch may have advanced the generation while the refresh was queued.
     */
    static void repostSignalLoss(long lastReadingMillis, long expectedGeneration) {
        synchronized (signalLossLock) {
            if (!signalLossActive || signalLossGeneration != expectedGeneration) return;
            if (Applic.app == null) return;
            init(Applic.app);
            final Notify notify = onenot;
            if (notify != null) notify.signalLoss(lastReadingMillis);
        }
    }

    /** True while a loss status owns the notification surface. */
    static boolean hasSignalLoss() {
        return signalLossActive;
    }

    /**
     * A complete packet or a valid reading ends the outage. On Wear restore the ongoing
     * status immediately; on the phone queue the normal visual reconciliation so the
     * loss text is replaced by the next reading/stale status.
     */
    static void clearSignalLoss() {
        final boolean wasActive;
        synchronized (signalLossLock) {
            wasActive = signalLossActive;
            signalLossActive = false;
            ++signalLossGeneration;
        }
        if (Applic.app == null) return;
        init(Applic.app);
        final Notify notify = onenot;
        if (notify == null) return;
        // The Wear fallback has a dedicated id and can survive a process restart, when
        // the in-memory latch starts false. Cancel it on every accepted reading.
        notify.notificationManager.cancel(signalLossNotificationId);
        if (!wasActive) return;
        if (isWearable) {
            final var ongoing = OngoingNotificationAccess.get();
            if (ongoing != null) ongoing.updateStatus(Applic.app, glucosenotificationid);
        } else if (notify.shouldKeepForegroundGlucoseNotification()) {
            notify.scheduleVisualNotificationRefresh();
        } else {
            notify.notificationManager.cancel(glucosenotificationid);
            Notify.forgetPublishedOngoingContent();
        }
    }

    private void signalLoss(long lastReadingMillis) {
        final String message = signalLossStatus(lastReadingMillis);
        if (isWearable) {
            // The watch owns its reading through the ongoing notification. Replace its
            // status text instead of posting a second notification; the next reading
            // calls updateStatus() and restores the normal value. If no ongoing activity
            // can be recovered, fall back to the normal notification slot.
            notificationManager.cancel(glucosealarmid);
            boolean updated = false;
            final var ongoing = OngoingNotificationAccess.get();
            if (ongoing != null) {
                updated = ongoing.updateStatusText(Applic.app, glucosenotificationid, message);
            }
            if (!updated) {
                final Notification lossNotification = makenotification(
                        R.drawable.loss, message, GLUCOSENOTIFICATION, true, true);
                // The latch prevents a repost during the same outage, so the fallback
                // must not be dismissible or auto-cancelled.
                lossNotification.flags |= FLAG_ONGOING_EVENT;
                lossNotification.flags &= ~Notification.FLAG_AUTO_CANCEL;
                notificationManager.notify(signalLossNotificationId, lossNotification);
            }
        } else {
            if (shouldKeepForegroundGlucoseNotification()) {
                scheduleVisualNotificationRefresh();
            }
        }
    }

    static String signalLossStatus(long lastReadingMillis) {
        final String loss = Applic.getContext().getString(R.string.lossofsignal);
        if (lastReadingMillis <= 0L) return loss;
        return loss + " (" + foregroundStaleReadingStatus(lastReadingMillis) + ")";
    }

    @SuppressWarnings("deprecation")
    private Notification makenotification(int draw, String message, String type, boolean once) {
        return makenotification(draw, message, type, once, false);
    }

    @SuppressWarnings("deprecation")
    private Notification makenotification(int draw, String message, String type, boolean once, boolean persistent) {
        var GluNotBuilder = mkbuilder(type);

        if (TargetSDK < 31 || Build.VERSION.SDK_INT < 31) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                GluNotBuilder.setStyle(new Notification.DecoratedCustomViewStyle());
            }
        }
        {
            if (doLog) {
                Log.i(LOG_ID, "makenotification " + message);
            }
            ;
        }
        ;

        GluNotBuilder.setSmallIcon(draw).setOnlyAlertOnce(once).setContentTitle(message).setShowWhen(true);

        if (!isWearable) {
            RemoteViews remoteViews = new RemoteViews(app.getPackageName(), R.layout.text);
            remoteViews.setTextColor(R.id.content, foregroundcolor);
            remoteViews.setTextViewText(R.id.content, message);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                GluNotBuilder.setCustomContentView(remoteViews);
            } else
                GluNotBuilder.setContent(remoteViews);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            GluNotBuilder.setVisibility(VISIBILITY_PUBLIC);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Status-only ("Loss of signal") must survive the whole outage; a reading
            // notification keeps the normal 5.5-minute lifetime.
            GluNotBuilder.setTimeoutAfter(persistent ? 0L : glucosetimeout);
        }
        if (isWearable) {
            GluNotBuilder.setAutoCancel(true);
        }
        if (once)
            GluNotBuilder.setPriority(Notification.PRIORITY_DEFAULT);
        else {
            // GluNotBuilder.setPriority(Notification.PRIORITY_HIGH);
            GluNotBuilder.setPriority(Notification.PRIORITY_MAX);
            // GluNotBuilder.setDefaults(Notification.DEFAULT_VIBRATE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                GluNotBuilder.setCategory(Notification.CATEGORY_ALARM);
            }
        }

        {
            if (doLog) {
                Log.i(LOG_ID, (once ? "" : "not ") + "only once");
            }
            ;
        }
        ;

        Notification notif = GluNotBuilder.build();
        notif.when = System.currentTimeMillis();
        if (persistent) {
            // A status that must survive the whole outage cannot be swiped away; the
            // latch prevents a repost until recovery.
            notif.flags |= FLAG_ONGOING_EVENT;
            notif.flags &= ~Notification.FLAG_AUTO_CANCEL;
        }
        return notif;

    }

    static public void shownovalue() {
        init(Applic.app);
        onenot.novalue();
    }

    private void novalue() {
        {
            if (doLog) {
                Log.i(LOG_ID, "novalue");
            }
            ;
        }
        ;

        fornotify(getforgroundnotification());
        // notificationManager.notify(glucosenotificationid,getforgroundnotification());
    }

    /**
     * Quiet standard-text status for an aged reading: the translated
     * {@code nonewvalue} status carries the actual last-reading time, the retained
     * numeric value is kept as content text, and the header timestamp is the actual
     * reading time. No arrow, no forecast, no chart, no timeout, no sound: this is a
     * status, not a current reading.
     */
    private Notification makeStaleReadingNotification(CurrentDisplaySource.Snapshot stale) {
        final long actualMillis = stale != null ? stale.getTimeMillis() : 0L;
        final String status = foregroundStaleReadingStatus(actualMillis);
        final Notification.Builder builder = mkbuilder(GLUCOSENOTIFICATION);
        builder.setSmallIcon(R.drawable.novalue).setOnlyAlertOnce(true)
                .setContentTitle(status)
                .setContentText(staleReadingBody(stale))
                .setOngoing(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            builder.setVisibility(VISIBILITY_PUBLIC);
            builder.setCategory(Notification.CATEGORY_SERVICE);
        }
        builder.setPriority(Notification.PRIORITY_DEFAULT);
        applyReadingHeaderTimestamp(builder, actualMillis);
        final Notification not = builder.build();
        not.flags |= FLAG_ONGOING_EVENT;
        return not;
    }

    private static void startForegroundService(Service service, int id, Notification notif) {
        if (Build.VERSION.SDK_INT >= 29) {
            service.startForeground(id, notif,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            service.startForeground(id, notif);
        }
    }

    private static CharSequence coloredUnavailableNotificationSlots(
            List<NotificationChartDrawer.ValueItem> slots) {
        final var title = new android.text.SpannableStringBuilder();
        for (var slot : slots) {
            if (title.length() > 0) title.append("   ");
            final int start = title.length();
            title.append(slot.text);
            if (slot.color != 0) {
                title.setSpan(new android.text.style.ForegroundColorSpan(slot.color), start, title.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return title;
    }

    // N1-STARTUP-REGION-BEGIN: extracted by NotificationStartupRestoreTests. Keep this
    // span free of unrelated members and compilable against stub Android types.
    private static final Object foregroundPublicationLock = new Object();
    private static long foregroundVisualGeneration = 0L;
    private static long startupTicketCounter = 0L;
    private static long startupPendingTicket = 0L;
    private static Service startupPendingService;
    /** Fingerprint of what the foreground ID currently shows, and who published it;
     * 0 when unknown (anything other than a fingerprinted render, or a cancel). Guarded
     * by {@link #foregroundPublicationLock}. */
    private long publishedContentFingerprint = 0L;
    private Service publishedContentOwner;
    /** {@link GlucoseNotificationContent#inputsFingerprint} of the same post, and when it was drawn. */
    private long publishedInputsFingerprint = 0L;
    private long publishedInputsAtElapsed = 0L;

    private void recordPublishedInputsLocked(long inputsFingerprint) {
        publishedInputsFingerprint = inputsFingerprint;
        publishedInputsAtElapsed = android.os.SystemClock.elapsedRealtime();
    }

    /** Actual phone publication while {@link #foregroundPublicationLock} is held. */
    private void publishPhoneForegroundLocked(Notification notification) {
        publishPhoneForegroundLocked(notification, 0L, 0L);
    }

    private void publishPhoneForegroundLocked(Notification notification, long fingerprint, long inputsFingerprint) {
        final Service owner = keeprunning.theservice;
        publishedContentFingerprint = 0L;
        publishedInputsFingerprint = 0L;
        if (owner != null) {
            owner.startForeground(glucosenotificationid, notification);
        } else {
            notificationManager.notify(glucosenotificationid, notification);
        }
        publishedContentFingerprint = fingerprint;
        publishedContentOwner = owner;
        recordPublishedInputsLocked(inputsFingerprint);
        ++foregroundVisualGeneration;
        if (startupPendingService == owner) {
            startupPendingTicket = 0L;
            startupPendingService = null;
        }
    }

    /** The foreground ID was cancelled or replaced by something unfingerprinted: the
     * next refresh must post even if its content matches the last fingerprinted one. */
    private void forgetPublishedContentLocked() {
        publishedContentFingerprint = 0L;
        publishedInputsFingerprint = 0L;
        publishedContentOwner = null;
    }

    /**
     * Invalidates any pending startup restore. keeprunning.stopper/onDestroy call
     * this under the publication gate before stopping, so a restore can never
     * publish after its service is gone.
     */
    static void invalidateStartupRestore(Service service) {
        synchronized (foregroundPublicationLock) {
            if (startupPendingService == service) {
                startupPendingTicket = 0L;
                startupPendingService = null;
            }
        }
    }

    public void foregroundno(Service service) {
        if (isWearable) {
            // Wear keeps the previous synchronous path for this phone subset: same
            // attachment, same foreground ID, no placeholder, no async restore.
            Notification not = getforgroundnotification();
            var ongoing = OngoingNotificationAccess.get();
            if (ongoing != null) not = ongoing.attach(service, not, glucosenotificationid);
            startForegroundService(service, glucosenotificationid, not);
            {
                if (doLog) {
                    Log.i(LOG_ID, "startforeground");
                }
                ;
            }
            ;
            return;
        }
        // Phone: promote the service immediately with a minimal standard-text
        // placeholder (truthful loading state, no reading, no chart, no connection
        // claim, no fabricated timestamp). The heavy Room/history/chart restore is
        // enqueued afterwards and never precedes service promotion.
        final Notification placeholder = makeRestoreStatusNotification(app.getString(R.string.loading_data));
        final long ticket;
        synchronized (foregroundPublicationLock) {
            forgetPublishedContentLocked();
            startForegroundService(service, glucosenotificationid, placeholder);
            ticket = ++startupTicketCounter;
            startupPendingTicket = ticket;
            startupPendingService = service;
            // A new service epoch invalidates visual renders begun before it.
            ++foregroundVisualGeneration;
        }
        // The ticket and target service are captured immutably at enqueue time: an
        // old dequeued invocation can never adopt a newer epoch.
        final Service target = service;
        glucoseRefreshHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    restoreStartupNotification(ticket, target);
                } catch (Throwable th) {
                    Log.stack(LOG_ID, "startupRestore", th);
                    synchronized (foregroundPublicationLock) {
                        if (ticket == startupPendingTicket && startupPendingService == target) {
                            scheduleFailedPublicationRetryLocked(foregroundVisualGeneration, target);
                        }
                    }
                }
            }
        });
        {
            if (doLog) {
                Log.i(LOG_ID, "startforeground");
            }
            ;
        }
        ;
    }

    /**
     * Minimal standard-text ongoing notification for startup: loading state without
     * a reading, chart, connection claim or fabricated timestamp. Used both as the
     * immediate foreground placeholder and for restore outcomes that carry no
     * current reading (waiting, no sensor).
     */
    private Notification makeRestoreStatusNotification(CharSequence message) {
        return makeRestoreStatusNotification(message, null);
    }

    private Notification makeRestoreStatusNotification(CharSequence message, CharSequence subtitle) {
        final Notification.Builder builder = mkbuilder(GLUCOSENOTIFICATION);
        builder.setSmallIcon(R.drawable.novalue).setOnlyAlertOnce(true)
                .setContentTitle(message).setWhen(0L).setShowWhen(false).setOngoing(true);
        if (subtitle != null) builder.setContentText(subtitle);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            builder.setVisibility(VISIBILITY_PUBLIC);
            builder.setCategory(Notification.CATEGORY_SERVICE);
        }
        Notification not = builder.build();
        not.flags |= FLAG_ONGOING_EVENT;
        return not;
    }

    /**
     * Asynchronous startup restore on the background handler. Freshness is
     * classified by the timestamp of the reading actually about to be rendered,
     * never by a max over undisplayed sources. A history failure propagates to the
     * caller (logged there); it is never silently converted into empty data, and
     * startup retries through the ongoing refresh path. Publication is visual-only
     * through the captured service under the publication gate.
     */
    private void restoreStartupNotification(long ticket, Service target) {
        final long generation;
        synchronized (foregroundPublicationLock) {
            if (ticket != startupPendingTicket) return;
            generation = foregroundVisualGeneration;
        }
        final long calibrationRevision = CalibrationAccess.getRevision();
        final String activeSensorSerial = resolveNotificationSensorSerial();
        final var snapshot = resolveNotificationCurrentSnapshot(activeSensorSerial);
        final boolean primaryLost = signalLossActive;
        final var peers = NotificationMultiSensorSource.peerCurrents(glucosetimeout, activeSensorSerial);
        final long now = System.currentTimeMillis();
        final boolean primaryFresh = activeSensorSerial != null && !activeSensorSerial.isEmpty()
                && !primaryLost && snapshot != null
                && NotificationRefreshPolicy.isFresh(snapshot.getTimeMillis(), now, glucosetimeout);
        final var peer = primaryFresh ? null : firstLivePeer(peers);
        final var shown = primaryFresh ? snapshot : peer != null ? peer.snapshot : null;
        if (shown == null) {
            final var unavailableSlots = unavailableNotificationSlots(activeSensorSerial, snapshot, peers);
            if (unavailableSlots != null) {
                publishStartupNotification(ticket, generation, target, makeRestoreStatusNotification(
                        app.getString(R.string.no_data_available), unavailableSlots));
            } else if (activeSensorSerial != null && !primaryLost && snapshot != null && snapshot.getTimeMillis() > 0L) {
                publishStartupNotification(ticket, generation, target, makeStaleReadingNotification(snapshot));
            } else {
                publishStartupNotification(ticket, generation, target, makeRestoreStatusNotification(
                        notificationUnavailableStatus(activeSensorSerial, snapshot, primaryLost)));
            }
            return;
        }
        synchronized (foregroundPublicationLock) {
            if (generation != foregroundVisualGeneration || ticket != startupPendingTicket) return;
        }
        final GlucoseNotificationContent content = renderOngoingReading(shown, peers, peer, activeSensorSerial, false);
        synchronized (foregroundPublicationLock) {
            if (generation != foregroundVisualGeneration || ticket != startupPendingTicket || startupPendingService != target
                    || keeprunning.theservice != target) {
                PeriodicGlucoseUpdates.releaseAnnouncement(content.announcedReadingMillis);
                return;
            }
            try {
                publishPhoneForegroundLocked(content.notification);
            } catch (RuntimeException failure) {
                PeriodicGlucoseUpdates.releaseAnnouncement(content.announcedReadingMillis);
                throw failure;
            }
            PeriodicGlucoseUpdates.commitAnnouncement(content.announcedReadingMillis);
            if (primaryFresh) {
                lastDisplayedGlucoseSnapshot = shown;
                lastDisplayedCalibrationRevision = calibrationRevision;
            }
            armFreshnessDeadlineLocked(foregroundVisualGeneration, content.freshnessReadingMillis);
        }
    }

    /** The retained value the stale status shows as its text: every displayed lane. */
    private static String staleReadingBody(CurrentDisplaySource.Snapshot stale) {
        if (stale == null) return "";
        final String full = stale.getFullFormatted();
        if (full != null) return full;
        final String primary = stale.getPrimaryStr();
        return primary != null ? primary : "";
    }

    /** Status shown when the latest reading passes the display timeout. */
    public static String staleReadingStatus(long lastReadingMillis) {
        return SensorReadingAge.unavailableStatus(Applic.getContext(), lastReadingMillis);
    }

    /** Visual-only status publication under the gate. */
    private void publishStartupNotification(long ticket, long generation, Service target, Notification notification) {
        synchronized (foregroundPublicationLock) {
            if (generation != foregroundVisualGeneration || ticket != startupPendingTicket
                    || startupPendingService != target || keeprunning.theservice != target) {
                return;
            }
            publishPhoneForegroundLocked(notification);
        }
    }

    /**
     * Applies the header timestamp for the reading actually displayed: setWhen to
     * that reading with showWhen, or hide the header when no valid reading is
     * displayed instead of fabricating a timestamp. Used by the ongoing builder
     * and the startup builder alike.
     */
    static void applyReadingHeaderTimestamp(Notification.Builder builder,
            long displayedReadingMillis) {
        if (NotificationStartupPolicy.showHeaderWhen(displayedReadingMillis)) {
            builder.setWhen(
                    NotificationStartupPolicy.resolveHeaderWhenMillis(displayedReadingMillis));
            builder.setShowWhen(true);
        } else {
            builder.setWhen(0L);
            builder.setShowWhen(false);
        }
    }
    // N1-STARTUP-REGION-END

    static public void foregroundnot(Service service) {
        // Application app=service.getApplication();
        init(service);
        onenot.foregroundno(service);
    }

    public void placelargenotification(int draw, String message, String type, boolean once) {
        placelargenotification(draw, message, type, once, false);
    }

    public void placelargenotification(int draw, String message, String type, boolean once, boolean persistent) {
        hasvalue = true;
        fornotify(makenotification(draw, message, type, once, persistent));
    }

    static int testtimes = 1;
    /*
     * static void testnot() {
     * float gl=11.4f;
     * var timmsec= System.currentTimeMillis()-1000;
     * float rate=(float)(1.6*Math.pow(-1,testtimes));
     * --testtimes;
     * boolean waiting=false;
     * var sglucose=new notGlucose(timmsec,
     * format(Applic.usedlocale,Notify.pureglucoseformat, gl) , rate);
     * // Notify.onenot.normalglucose(sglucose,gl, rate,waiting);
     * // var dr=GlucoseDraw.getgludraw(gl);
     * Notify.onenot.makearrownotification(2,gl,"message",sglucose,
     * GLUCOSENOTIFICATION ,false);
     * }
     * 
     * static void test2() {
     * float gl=7.8f;
     * float rate=0.0f;
     * SuperGattCallback.dowithglucose("Serialnumber", (int)(gl*18f), gl,rate,
     * 0,System.currentTimeMillis()) ;
     * }
     */

    public void arrowplacelargenotification(int kind, float glvalue, String message, notGlucose glucose, String type,
            boolean once) {
        if (!isWearable && GLUCOSENOTIFICATION.equals(type)) {
            postForegroundGlucoseNotification(kind, glvalue, message, glucose, once);
        } else {
            hasvalue = true;
            fornotify(makearrownotification(kind, glvalue, message, glucose, type, once));
        }
        if (once && GLUCOSENOTIFICATION.equals(type)) {
            scheduleInteractiveNotificationRefresh();
        }

    }

    public void lossofsensornotification(int draw, String message, String type, boolean once) {
        {
            if (doLog) {
                Log.i(LOG_ID, "notify " + message);
            }
            ;
        }
        ;
        fornotify(makenotification(draw, message, type, once));
    }

    public void arrowglucosenotification(int kind, float glvalue, String message, notGlucose glucose, String type,
            boolean once) {
        {
            if (doLog) {
                Log.i(LOG_ID, "notify " + message);
            }
            ;
        }
        ;
        if (NotificationRefreshPolicy.shouldPinOngoingGlucose(
                isWearable, GLUCOSENOTIFICATION.equals(type), once, alertwatch)) {
            // Genuine ongoing reading: pin the displayed snapshot and arm the freshness
            // deadline on it, exactly like the foreground post path. Alert surfaces
            // (other types, recurring alerts) keep the legacy direct publication below
            // with their own lifetime semantics.
            postForegroundGlucoseNotification(kind, glvalue, message, glucose, once);
        } else {
            fornotify(makearrownotification(kind, glvalue, message, glucose, type, once));
        }
        if (once && GLUCOSENOTIFICATION.equals(type)) {
            scheduleInteractiveNotificationRefresh();
        }
    }

    final private int numalarmid = 81432;

    static DateFormat timef = DateFormat.getTimeInstance(DateFormat.SHORT);

    public static void mkDateformat() {
        timef = DateFormat.getTimeInstance(DateFormat.SHORT);
    };

    Notification.Builder NumNotBuilder = null;

    @SuppressWarnings("deprecation")
    public void notifyer(int draw, String message, String type, int notid) {
        if (doLog)
            Log.d(LOG_ID, "notifyer called: type=" + type + " id=" + notid);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NumNotBuilder = new Notification.Builder(Applic.app, type);
        } else
            NumNotBuilder = new Notification.Builder(Applic.app);

        // notificationManager.cancel(glucosenotificationid);

        NumNotBuilder.setAutoCancel(true).setContentIntent(mkpending())
                .setDeleteIntent(DeleteReceiver.getDeleteIntent()).setContentTitle(message);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            NumNotBuilder.setVisibility(VISIBILITY_PUBLIC);
            NumNotBuilder.setCategory(Notification.CATEGORY_ALARM);
        }
        var timemess = timef.format(System.currentTimeMillis()) + ": " + message;

        if (!isWearable) {
            RemoteViews NumRemoteViewss = new RemoteViews(Applic.app.getPackageName(), R.layout.numalarm);
            NumRemoteViewss.setInt(R.id.text, "setBackgroundColor", WHITE);
            NumRemoteViewss.setTextColor(R.id.text, BLACK);
            NumRemoteViewss.setTextViewText(R.id.text, timemess);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                NumNotBuilder.setCustomContentView(NumRemoteViewss);
            } else
                NumNotBuilder.setContent(NumRemoteViewss);
        }

        NumNotBuilder.setSmallIcon(draw).setPriority(Notification.PRIORITY_MAX);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NumNotBuilder.setTimeoutAfter(1000L * 60 * 60 * 2);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
            NumNotBuilder.setGroup("aa1");
        }
        try {
            notificationManager.notify(notid, NumNotBuilder.build());
            if (doLog)
                Log.d(LOG_ID, "notifyer: notification posted successfully to " + type);
        } catch (Exception e) {
            Log.e(LOG_ID, "notifyer: failed to post notification: " + e.toString());
        }
    }

    public void amountalarm(String message) {
        try {
            mksound(3);
            notifyer(R.drawable.numalarm, message, NUMALARM, numalarmid);
        } catch (Throwable e) {
            Log.stack(LOG_ID, e);
        }
    }

    // final private int lossalarmid=77332;
    public boolean lossalarm(long time) {
        {
            if (doLog) {
                Log.i(LOG_ID, "lossalarm");
            }
            ;
        }
        ;
        final String message = "***  " + staleReadingStatus(time) + " ***";

        return lossofsignalalarm(4, R.drawable.loss, message, alertChannelForKind(4), true, false);
    }

}
