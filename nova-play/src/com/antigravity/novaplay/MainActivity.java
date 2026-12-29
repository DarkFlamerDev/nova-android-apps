package com.antigravity.novaplay;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.LruCache;
import android.util.Rational;
import android.util.Size;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

public class MainActivity extends Activity implements MediaPlaybackService.ControlListener, IVLCVout.OnNewVideoLayoutListener {
    private static final String TAG = "NovaPlay";
    private static final int REQ_MEDIA_PERM = 1001;
    private static final int REQ_PICK_FILE = 1002;
    private static final int REQ_PICK_SUB = 1003;
    private static final int MAX_THUMB_CACHE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_EXT_SUB_BYTES = 5 * 1024 * 1024;
    private static final int MAX_VIDEOS_SCAN = 500;
    private static final int MAX_AUDIOS_SCAN = 800;
    private static final long TICK_INTERVAL_MS = 350L;

    private static final String KEY_STATE_URI = "state_uri";
    private static final String KEY_STATE_TITLE = "state_title";
    private static final String KEY_STATE_ARTIST = "state_artist";
    private static final String KEY_STATE_VIDEO = "state_is_video";
    private static final String KEY_STATE_POS = "state_pos_ms";
    private static final String KEY_STATE_SW = "state_sw_decoder";
    private static final String KEY_STATE_SPEED = "state_speed";
    private static final String KEY_STATE_ASPECT = "state_aspect";

    private FrameLayout rootLayout;
    private SurfaceView videoSurface;
    private SurfaceView subSurface;
    private WebView webView;

    // LibVLC 3.7.8 universal engine (HEVC 10-bit, E-AC3, AC3, DTS, Opus, ASS/SSA/PGS)
    private LibVLC libVLC;
    private MediaPlayer vlcPlayer;
    private ParcelFileDescriptor currentPfd;
    private MediaPlayer.Equalizer vlcEqualizer;
    private volatile boolean useSoftwareDecoder = false;
    private boolean voutAttached = false;

    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean lastFocusIsVideo = false;
    private MediaSession mediaSession;
    private Vibrator vibrator;
    private OnBackInvokedCallback backCallback;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newFixedThreadPool(3);
    // Strict FIFO single-thread executor for LibVLC stop/release (zero ANR + zero libVLC use-after-free)
    private final ExecutorService releaseExecutor = Executors.newSingleThreadExecutor();
    private final LruCache<String, String> thumbCache = new LruCache<String, String>(MAX_THUMB_CACHE_BYTES) {
        @Override
        protected int sizeOf(String key, String value) {
            return value == null ? 0 : value.length() * 2;
        }
    };

    private boolean isVideoMode = false;
    private boolean isPrepared = false;
    private boolean hasAudioFocus = false;
    private boolean resumeOnFocusGain = false;
    private boolean isNoisyRegistered = false;
    private int playbackGeneration = 0;
    private boolean bgAudioEnabled = true;
    private boolean isTickerRunning = false;
    private boolean isActivityVisible = false;
    private String currentAspect = "Fit";
    private int videoWidth = 16;
    private int videoHeight = 9;
    private float currentSpeed = 1.0f;
    private long pendingSeekMs = 0L;
    private long pendingConfirmSeekMs = 0L;
    private long lastKnownPosMs = 0L;
    private int pendingRestoreAudioTrackId = -2;
    private int pendingRestoreSubTrackId = -2;
    private long currentSpuDelayUs = 0L;
    private String currentUri = null;
    private String currentTitle = "";
    private String currentArtist = "";
    private String pendingTracksJson = "[]";
    private String pendingSubTracksJson = "[]";
    private String lastEqBandsJson = "[3,1,0,2,4]";
    private int lastBass = 250;
    private int lastVirt = 200;
    private String pendingIntentUri = null;
    private String pendingIntentTitle = null;
    private boolean pendingIntentIsAudio = false;
    private Bundle pendingRestoreBundle = null;
    private boolean pageLoaded = false;
    private boolean recoveredDuringSession = false;
    private final int[] portSafe = {0, 0, 0, 0}; // L, T, R, B
    private final int[] landSafe = {0, 0, 0, 0}; // L, T, R, B

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                mainHandler.post(() -> {
                    if (vlcPlayer != null && vlcPlayer.isPlaying()) {
                        vlcPlayer.pause();
                        updateMediaSessionState(false);
                        updatePlaybackNotification(false);
                        pushCurrentState();
                    }
                });
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> mainHandler.post(() -> {
        if (vlcPlayer == null) return;
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            hasAudioFocus = false;
            resumeOnFocusGain = false;
            if (vlcPlayer.isPlaying()) {
                vlcPlayer.pause();
                updateMediaSessionState(false);
                updatePlaybackNotification(false);
                pushCurrentState();
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            hasAudioFocus = false;
            if (vlcPlayer.isPlaying()) {
                resumeOnFocusGain = true;
                vlcPlayer.pause();
                updateMediaSessionState(false);
                updatePlaybackNotification(false);
                pushCurrentState();
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            try { vlcPlayer.setVolume(30); } catch (RuntimeException ignored) {}
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            hasAudioFocus = true;
            try { vlcPlayer.setVolume(100); } catch (RuntimeException ignored) {}
            if (resumeOnFocusGain) {
                resumeOnFocusGain = false;
                vlcPlayer.play();
                startTicker();
                updateMediaSessionState(true);
                updatePlaybackNotification(true);
                pushCurrentState();
            }
        }
    });

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (!isTickerRunning) return;
            if (vlcPlayer != null) {
                long rawPos = vlcPlayer.getTime();
                long rawDur = vlcPlayer.getLength();
                if (rawPos >= 0L) lastKnownPosMs = rawPos;
                boolean playing = vlcPlayer.isPlaying();
                evalJs("window.onNativeState && window.onNativeState("
                        + (rawPos >= 0L ? rawPos : -1L) + "," + (rawDur > 0L ? rawDur : -1L) + "," + playing + ","
                        + JSONObject.quote(pendingTracksJson) + ");");
                if (!playing && !isActivityVisible) {
                    stopTicker();
                    return;
                }
            } else {
                stopTicker();
                return;
            }
            mainHandler.postDelayed(this, TICK_INTERVAL_MS);
        }
    };

    private void initLibVLC() {
        if (libVLC != null) return;
        try {
            ArrayList<String> options = new ArrayList<>();
            options.add("--drop-late-frames");
            options.add("--skip-frames");
            options.add("--android-display-chroma");
            options.add("RV32");
            options.add("--file-caching=1500");
            options.add("--network-caching=2000");
            options.add("--avcodec-threads=0");
            options.add("--sub-text-scale=100");
            options.add("--freetype-rel-fontsize=18");
            options.add("--freetype-bold");
            options.add("--audio-resampler=soxr");
            libVLC = new LibVLC(this, options);
            Log.i(TAG, "LibVLC initialized: " + LibVLC.version());
        } catch (RuntimeException | UnsatisfiedLinkError e) {
            Log.e(TAG, "LibVLC init failed", e);
            libVLC = null;
        }
    }

    private void executeBg(Runnable task) {
        try {
            if (!bgExecutor.isShutdown()) {
                bgExecutor.execute(task);
            }
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "Background task skipped after shutdown");
        }
    }

    private void startTicker() {
        if (!isTickerRunning && vlcPlayer != null) {
            isTickerRunning = true;
            mainHandler.removeCallbacks(progressTicker);
            mainHandler.post(progressTicker);
        }
    }

    private void stopTicker() {
        isTickerRunning = false;
        mainHandler.removeCallbacks(progressTicker);
    }

    private void pushCurrentState() {
        if (vlcPlayer == null) return;
        long rawPos = vlcPlayer.getTime();
        long rawDur = vlcPlayer.getLength();
        if (rawPos >= 0L) lastKnownPosMs = rawPos;
        boolean playing = vlcPlayer.isPlaying();
        evalJs("window.onNativeState && window.onNativeState("
                + (rawPos >= 0L ? rawPos : -1L) + "," + (rawDur > 0L ? rawDur : -1L) + "," + playing + ","
                + JSONObject.quote(pendingTracksJson) + ");");
    }

    private void pushDeviceLevels() {
        try {
            double vol = 0.7;
            if (audioManager != null) {
                int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                if (max > 0) vol = (double) cur / (double) max;
            }
            double bright = 0.7;
            Window w = getWindow();
            if (w != null) {
                float sb = w.getAttributes().screenBrightness;
                if (sb >= 0f) bright = Math.max(0.01f, Math.min(1.0f, sb));
            }
            evalJs("window.onNativeDeviceLevels && window.onNativeDeviceLevels(" + vol + "," + bright + ");");
        } catch (RuntimeException e) {
            Log.w(TAG, "pushDeviceLevels failed", e);
        }
    }

    private void evalJs(final String js) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (webView != null && pageLoaded) {
                webView.evaluateJavascript(js, null);
            }
        } else {
            mainHandler.post(() -> {
                if (webView != null && pageLoaded) {
                    webView.evaluateJavascript(js, null);
                }
            });
        }
    }

    private void notifyJsError(String message) {
        String safe = message == null || message.trim().isEmpty() ? getString(R.string.err_media_open) : message;
        evalJs("window.onNativeError && window.onNativeError(" + JSONObject.quote(safe) + ");");
    }

    private void restoreDefaultBrightness() {
        try {
            Window window = getWindow();
            if (window == null) return;
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            window.setAttributes(lp);
        } catch (RuntimeException e) {
            Log.w(TAG, "restoreDefaultBrightness failed", e);
        }
    }

    @SuppressWarnings("deprecation")
    private Vibrator obtainVibrator() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                return vm != null ? vm.getDefaultVibrator() : null;
            }
            return (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void initMediaSession() {
        try {
            mediaSession = new MediaSession(this, "NovaPlaySession");
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    mainHandler.post(() -> {
                        if (vlcPlayer != null && !vlcPlayer.isPlaying() && requestAudioFocus()) {
                            vlcPlayer.play();
                            startTicker();
                            updateMediaSessionState(true);
                            updatePlaybackNotification(true);
                            pushCurrentState();
                        }
                    });
                }

                @Override
                public void onPause() {
                    mainHandler.post(() -> {
                        if (vlcPlayer != null && vlcPlayer.isPlaying()) {
                            vlcPlayer.pause();
                            updateMediaSessionState(false);
                            updatePlaybackNotification(false);
                            pushCurrentState();
                        }
                    });
                }

                @Override
                public void onSkipToNext() {
                    evalJs("window.onNativeEnded && window.onNativeEnded();");
                }

                @Override
                public void onStop() {
                    onNotifStop();
                }

                @Override
                public void onSeekTo(long pos) {
                    mainHandler.post(() -> {
                        if (vlcPlayer != null) {
                            long clamped = Math.max(0L, pos);
                            lastKnownPosMs = clamped;
                            vlcPlayer.setTime(clamped, true);
                            updateMediaSessionState(vlcPlayer.isPlaying());
                            updatePlaybackNotification(vlcPlayer.isPlaying());
                            pushCurrentState();
                        }
                    });
                }
            });
            mediaSession.setActive(true);
        } catch (RuntimeException e) {
            Log.w(TAG, "MediaSession init failed", e);
        }
    }

    private void updateMediaSessionState(boolean playing) {
        if (mediaSession == null) return;
        try {
            long rawPos = vlcPlayer != null ? vlcPlayer.getTime() : 0L;
            long pos = rawPos >= 0L ? rawPos : Math.max(0L, lastKnownPosMs);
            long dur = vlcPlayer != null ? Math.max(0L, vlcPlayer.getLength()) : 0L;
            long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP
                    | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_SKIP_TO_NEXT;
            // Android 14 lockscreen scrubber keeps ticking if rate > 0 while PAUSED — must pass 0f when paused!
            PlaybackState ps = new PlaybackState.Builder()
                    .setActions(actions)
                    .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, pos, playing ? currentSpeed : 0f)
                    .build();
            mediaSession.setPlaybackState(ps);
            MediaMetadata meta = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle.isEmpty() ? getString(R.string.app_name) : currentTitle)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, dur)
                    .build();
            mediaSession.setMetadata(meta);
        } catch (RuntimeException e) {
            Log.w(TAG, "updateMediaSessionState failed", e);
        }
    }

    private void updatePlaybackNotification(boolean playing) {
        if (isVideoMode || !bgAudioEnabled || currentUri == null) {
            stopNotificationService();
            return;
        }
        try {
            Intent svc = new Intent(this, MediaPlaybackService.class);
            svc.setAction(MediaPlaybackService.ACTION_UPDATE);
            svc.putExtra(MediaPlaybackService.EXTRA_TITLE, currentTitle);
            svc.putExtra(MediaPlaybackService.EXTRA_SUBTITLE, currentArtist);
            svc.putExtra(MediaPlaybackService.EXTRA_PLAYING, playing);
            if (mediaSession != null) {
                svc.putExtra(MediaPlaybackService.EXTRA_TOKEN, mediaSession.getSessionToken());
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Notification service start skipped", e);
        }
    }

    private void stopNotificationService() {
        try {
            stopService(new Intent(this, MediaPlaybackService.class));
        } catch (RuntimeException e) {
            Log.w(TAG, "stopNotificationService failed", e);
        }
    }

    @Override
    public void onNotifToggle() {
        mainHandler.post(() -> {
            if (vlcPlayer == null) return;
            if (vlcPlayer.isPlaying()) {
                vlcPlayer.pause();
                updateMediaSessionState(false);
                updatePlaybackNotification(false);
            } else if (requestAudioFocus()) {
                vlcPlayer.play();
                startTicker();
                updateMediaSessionState(true);
                updatePlaybackNotification(true);
            }
            pushCurrentState();
        });
    }

    @Override
    public void onNotifStop() {
        mainHandler.post(() -> {
            releasePlayer();
            isVideoMode = false;
            setVideoSurfaceUI(false);
            stopNotificationService();
            updateMediaSessionState(false);
            evalJs("window.onNativeStopped && window.onNativeStopped();");
        });
    }

    private boolean requestAudioFocus() {
        if (audioManager == null) return true;
        if (hasAudioFocus && lastFocusIsVideo == isVideoMode) return true;
        try {
            int res;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (focusRequest == null || lastFocusIsVideo != isVideoMode) {
                    lastFocusIsVideo = isVideoMode;
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(isVideoMode ? AudioAttributes.CONTENT_TYPE_MOVIE : AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build())
                            .setAcceptsDelayedFocusGain(true)
                            .setOnAudioFocusChangeListener(focusListener)
                            .build();
                }
                res = audioManager.requestAudioFocus(focusRequest);
            } else {
                lastFocusIsVideo = isVideoMode;
                res = requestLegacyAudioFocus();
            }
            hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
            return hasAudioFocus;
        } catch (RuntimeException e) {
            Log.w(TAG, "requestAudioFocus failed", e);
            return true;
        }
    }

    @SuppressWarnings("deprecation")
    private int requestLegacyAudioFocus() {
        return audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
    }

    @SuppressWarnings("deprecation")
    private void abandonAudioFocus() {
        if (audioManager == null) return;
        hasAudioFocus = false;
        resumeOnFocusGain = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(focusListener);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "abandonAudioFocus failed", e);
        }
    }

    private void registerNoisyReceiver() {
        if (isNoisyRegistered) return;
        try {
            IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(noisyReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(noisyReceiver, f);
            }
            isNoisyRegistered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "registerNoisyReceiver failed", e);
        }
    }

    private void unregisterNoisyReceiver() {
        if (!isNoisyRegistered) return;
        try {
            unregisterReceiver(noisyReceiver);
        } catch (IllegalArgumentException ignored) {}
        isNoisyRegistered = false;
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void createWebView() {
        webView = new WebView(this);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        webView.setBackgroundColor(Color.parseColor("#04060d"));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        float fontScale = getResources().getConfiguration().fontScale;
        settings.setTextZoom(Math.max(85, Math.min(125, Math.round(fontScale * 100f))));
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                if (cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.e(TAG, "JS Error: " + cm.message() + " @" + cm.lineNumber());
                }
                return super.onConsoleMessage(cm);
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                return u == null || !"file".equalsIgnoreCase(u.getScheme());
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    Log.e(TAG, "WebView main-frame error: " + error.getDescription());
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                Log.e(TAG, "WebView renderer crashed, recreating");
                recoveredDuringSession = (vlcPlayer != null && currentUri != null);
                rootLayout.removeView(webView);
                try { webView.destroy(); } catch (RuntimeException ignored) {}
                webView = null;
                pageLoaded = false;
                createWebView();
                if (isVideoMode) {
                    webView.setBackgroundColor(Color.TRANSPARENT);
                }
                rootLayout.addView(webView);
                if (isVideoMode) {
                    applyWebViewMargins(0, 0, 0, 0);
                }
                webView.loadUrl("file:///android_asset/index.html");
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageLoaded = true;
                if (rootLayout != null) rootLayout.requestApplyInsets();
                pushDeviceLevels();
                evalJs("window.onNativeEngineReady && window.onNativeEngineReady('LibVLC ' + "
                        + JSONObject.quote(libVLC != null ? LibVLC.version() : "unavailable")
                        + "," + useSoftwareDecoder + ");");
                if (hasMediaPermission()) {
                    scanDeviceMediaAsync();
                }
                if (recoveredDuringSession && currentUri != null) {
                    recoveredDuringSession = false;
                    try {
                        JSONObject rec = new JSONObject();
                        rec.put("uri", currentUri);
                        rec.put("title", currentTitle);
                        rec.put("artist", currentArtist);
                        rec.put("isVideo", isVideoMode);
                        rec.put("aspect", currentAspect);
                        rec.put("speed", currentSpeed);
                        rec.put("sw", useSoftwareDecoder);
                        rec.put("playing", vlcPlayer != null && vlcPlayer.isPlaying());
                        evalJs("window.onNativeResumedSession && window.onNativeResumedSession("
                                + JSONObject.quote(rec.toString()) + ");");
                        evalJs("window.onNativeTracksUpdated && window.onNativeTracksUpdated("
                                + JSONObject.quote(pendingTracksJson) + ","
                                + JSONObject.quote(pendingSubTracksJson) + ");");
                        pushCurrentState();
                    } catch (JSONException ignored) {}
                } else if (pendingIntentUri != null) {
                    deliverPickedIntentFile();
                } else if (pendingRestoreBundle != null) {
                    deliverRestoredState(pendingRestoreBundle);
                    pendingRestoreBundle = null;
                }
            }
        });
        webView.addJavascriptInterface(new MediaBridge(), "AndroidBridge");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        vibrator = obtainVibrator();
        MediaPlaybackService.setControlListener(this);
        initMediaSession();
        registerNoisyReceiver();
        initLibVLC();

        if (savedInstanceState != null && savedInstanceState.getString(KEY_STATE_URI) != null) {
            pendingRestoreBundle = new Bundle(savedInstanceState);
        }

        enableEdgeToEdgeAndCutout();

        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(Color.parseColor("#04060d"));
        rootLayout.setFitsSystemWindows(false);
        rootLayout.setClipChildren(true);
        rootLayout.setClipToPadding(true);

        // 1. LibVLC hardware/software video SurfaceView
        videoSurface = new SurfaceView(this);
        videoSurface.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START));
        videoSurface.setVisibility(View.GONE);
        rootLayout.addView(videoSurface);

        // 2. LibVLC dedicated transparent subtitle SurfaceView (styled ASS/SSA/SRT/PGS!)
        subSurface = new SurfaceView(this);
        subSurface.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START));
        subSurface.setZOrderMediaOverlay(true);
        subSurface.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        subSurface.setVisibility(View.GONE);
        rootLayout.addView(subSurface);

        // 3. Futuristic HUD & Library WebView on top
        createWebView();
        rootLayout.addView(webView);

        rootLayout.setOnApplyWindowInsetsListener((v, insets) -> {
            applyInsetsForMode(insets);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return WindowInsets.CONSUMED;
            }
            return consumeLegacyInsets(insets);
        });

        rootLayout.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (isVideoMode && ((r - l) != (or - ol) || (b - t) != (ob - ot))) {
                applyAspectRatio();
            }
        });

        setContentView(rootLayout);
        applyDarkSystemBars();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback = this::handleBackAction;
            try {
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
            } catch (RuntimeException e) {
                Log.w(TAG, "Back callback registration failed", e);
            }
        }

        handleIncomingIntent(getIntent());
        webView.loadUrl("file:///android_asset/index.html");

        if (!hasMediaPermission()) {
            requestMediaPermissions();
        }
    }

    @SuppressWarnings("deprecation")
    private WindowInsets consumeLegacyInsets(WindowInsets insets) {
        return insets.consumeSystemWindowInsets();
    }

    private void applyWebViewMargins(int left, int top, int right, int bottom) {
        if (webView == null) return;
        ViewGroup.LayoutParams raw = webView.getLayoutParams();
        if (raw instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams wlp = (FrameLayout.LayoutParams) raw;
            if (wlp.leftMargin != left || wlp.topMargin != top || wlp.rightMargin != right || wlp.bottomMargin != bottom) {
                wlp.setMargins(left, top, right, bottom);
                webView.setLayoutParams(wlp);
            }
        }
    }

    private int[] currentSafeArr() {
        return isLandscapeNow() ? landSafe : portSafe;
    }

    private void pushSafeInsetsCss() {
        int[] s = currentSafeArr();
        float density = Math.max(1f, getResources().getDisplayMetrics().density);
        int l = Math.round(s[0] / density);
        int t = Math.round(s[1] / density);
        int r = Math.round(s[2] / density);
        int b = Math.round(s[3] / density);
        evalJs("window.onNativeSafeInsets && window.onNativeSafeInsets(" + t + "," + r + "," + b + "," + l + ");");
    }

    @SuppressWarnings("deprecation")
    private void applyInsetsForMode(WindowInsets insets) {
        if (rootLayout == null || webView == null || insets == null) return;
        rootLayout.setPadding(0, 0, 0, 0);
        webView.setPadding(0, 0, 0, 0);

        int left, top, right, bottom;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            left = safe.left; top = safe.top; right = safe.right; bottom = safe.bottom;
        } else {
            left = insets.getSystemWindowInsetLeft();
            top = insets.getSystemWindowInsetTop();
            right = insets.getSystemWindowInsetRight();
            bottom = insets.getSystemWindowInsetBottom();
        }
        int[] target = currentSafeArr();
        if (top > 0 || bottom > 0 || left > 0 || right > 0) {
            target[0] = left;
            target[1] = top;
            target[2] = right;
            target[3] = bottom;
        }
        if (isVideoMode) {
            applyWebViewMargins(0, 0, 0, 0);
            pushSafeInsetsCss();
            mainHandler.post(this::applyAspectRatio);
        } else {
            applyWebViewMargins(left, top, right, bottom);
            evalJs("window.onNativeSafeInsets && window.onNativeSafeInsets(0,0,0,0);");
        }
    }

    @SuppressWarnings("deprecation")
    private void enableEdgeToEdgeAndCutout() {
        try {
            Window window = getWindow();
            if (window == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false);
            } else {
                window.getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            }
            WindowManager.LayoutParams lp = window.getAttributes();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            window.setAttributes(lp);
        } catch (RuntimeException e) {
            Log.w(TAG, "enableEdgeToEdgeAndCutout failed", e);
        }
    }

    private void applyDarkSystemBars() {
        try {
            Window window = getWindow();
            if (window == null) return;
            int bg = Color.parseColor("#04060d");
            window.setStatusBarColor(bg);
            window.setNavigationBarColor(bg);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController c = window.getInsetsController();
                if (c != null) {
                    c.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
                    c.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "applyDarkSystemBars failed", e);
        }
    }

    @SuppressWarnings("deprecation")
    private void updateSystemBarsForVideo(boolean video, boolean landscape) {
        try {
            Window window = getWindow();
            if (window == null) return;
            enableEdgeToEdgeAndCutout();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController c = window.getInsetsController();
                if (c != null) {
                    if (video && landscape) {
                        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                        c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    } else {
                        c.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    }
                }
            } else {
                int base = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
                if (video && landscape) {
                    base |= View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION;
                }
                window.getDecorView().setSystemUiVisibility(base);
            }
            if (rootLayout != null) {
                rootLayout.setPadding(0, 0, 0, 0);
                rootLayout.requestApplyInsets();
            }
            if (webView != null) {
                webView.setPadding(0, 0, 0, 0);
                if (video) {
                    applyWebViewMargins(0, 0, 0, 0);
                    pushSafeInsetsCss();
                } else {
                    int[] s = landscape ? landSafe : portSafe;
                    applyWebViewMargins(s[0], s[1], s[2], s[3]);
                    evalJs("window.onNativeSafeInsets && window.onNativeSafeInsets(0,0,0,0);");
                }
            }
            applyDarkSystemBars();
        } catch (RuntimeException e) {
            Log.w(TAG, "updateSystemBarsForVideo failed", e);
        }
    }

    private boolean isLandscapeNow() {
        return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    private void pushOrientationState() {
        evalJs("window.onNativeOrientationChanged && window.onNativeOrientationChanged(" + isLandscapeNow() + ");");
    }

    private void deliverRestoredState(Bundle b) {
        try {
            useSoftwareDecoder = b.getBoolean(KEY_STATE_SW, false);
            currentSpeed = b.getFloat(KEY_STATE_SPEED, 1.0f);
            if (!Float.isFinite(currentSpeed)) currentSpeed = 1.0f;
            currentSpeed = Math.max(0.25f, Math.min(4.0f, currentSpeed));
            String savedAsp = b.getString(KEY_STATE_ASPECT, "Fit");
            currentAspect = savedAsp != null ? savedAsp : "Fit";

            JSONObject obj = new JSONObject();
            obj.put("id", "restored-" + System.currentTimeMillis());
            obj.put("uri", b.getString(KEY_STATE_URI));
            obj.put("title", b.getString(KEY_STATE_TITLE, "Media File"));
            obj.put("artist", b.getString(KEY_STATE_ARTIST, ""));
            obj.put("isAudio", !b.getBoolean(KEY_STATE_VIDEO, false));
            obj.put("resumePos", Math.max(0, b.getInt(KEY_STATE_POS, 0)));
            obj.put("sw", useSoftwareDecoder);
            obj.put("speed", currentSpeed);
            obj.put("aspect", currentAspect);
            obj.put("duration", 0);
            evalJs("window.onNativeFilePicked && window.onNativeFilePicked(" + JSONObject.quote(obj.toString()) + ");");
        } catch (JSONException e) {
            Log.w(TAG, "deliverRestoredState failed", e);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (currentUri != null) {
            outState.putString(KEY_STATE_URI, currentUri);
            outState.putString(KEY_STATE_TITLE, currentTitle);
            outState.putString(KEY_STATE_ARTIST, currentArtist);
            outState.putBoolean(KEY_STATE_VIDEO, isVideoMode);
            long rawPos = vlcPlayer != null ? vlcPlayer.getTime() : -1L;
            long safePos = rawPos >= 0L ? rawPos : Math.max(0L, lastKnownPosMs);
            outState.putInt(KEY_STATE_POS, (int) Math.min(Integer.MAX_VALUE, safePos));
            outState.putBoolean(KEY_STATE_SW, useSoftwareDecoder);
            outState.putFloat(KEY_STATE_SPEED, currentSpeed);
            outState.putString(KEY_STATE_ASPECT, currentAspect);
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
                && audioManager != null) {
            mainHandler.postDelayed(this::pushDeviceLevels, 80);
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private boolean isAudioExtension(String name) {
        if (name == null) return false;
        String low = name.toLowerCase(Locale.ROOT);
        return low.endsWith(".mp3") || low.endsWith(".flac") || low.endsWith(".wav")
                || low.endsWith(".m4a") || low.endsWith(".ogg") || low.endsWith(".aac")
                || low.endsWith(".opus") || low.endsWith(".amr") || low.endsWith(".wma")
                || low.endsWith(".alac") || low.endsWith(".aiff");
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            final Uri uri = intent.getData();
            final String mime = intent.getType();
            if ((intent.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
                try {
                    getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException ignored) {}
            }
            executeBg(() -> {
                String resolvedName = resolveDisplayName(uri);
                String effectiveMime = mime;
                if (effectiveMime == null || "*/*".equals(effectiveMime)) {
                    try { effectiveMime = getContentResolver().getType(uri); } catch (SecurityException ignored) {}
                }
                boolean isAudio = (effectiveMime != null && effectiveMime.startsWith("audio/"))
                        || isAudioExtension(resolvedName)
                        || isAudioExtension(uri.getLastPathSegment());
                final String finalName = resolvedName;
                final boolean finalIsAudio = isAudio;
                mainHandler.post(() -> {
                    pendingIntentUri = uri.toString();
                    pendingIntentTitle = finalName;
                    pendingIntentIsAudio = finalIsAudio;
                    if (pageLoaded) deliverPickedIntentFile();
                });
            });
        }
    }

    private void deliverPickedIntentFile() {
        if (pendingIntentUri == null) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("id", "ext-" + System.currentTimeMillis());
            obj.put("title", pendingIntentTitle == null ? "Media File" : pendingIntentTitle);
            obj.put("uri", pendingIntentUri);
            obj.put("folder", "External");
            obj.put("isAudio", pendingIntentIsAudio);
            obj.put("duration", 0);
            pendingIntentUri = null;
            pendingIntentTitle = null;
            evalJs("window.onNativeFilePicked && window.onNativeFilePicked(" + JSONObject.quote(obj.toString()) + ");");
        } catch (JSONException e) {
            pendingIntentUri = null;
        }
    }

    private boolean hasVideoPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasAudioPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasPartialVisualPermission() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                && !hasVideoPermission()
                && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasMediaPermission() {
        return hasVideoPermission() || hasAudioPermission() || hasPartialVisualPermission();
    }

    private void requestMediaPermissions() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                requestPermissions(new String[]{
                        Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.READ_MEDIA_AUDIO,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                        Manifest.permission.POST_NOTIFICATIONS
                }, REQ_MEDIA_PERM);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(new String[]{
                        Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.READ_MEDIA_AUDIO,
                        Manifest.permission.POST_NOTIFICATIONS
                }, REQ_MEDIA_PERM);
            } else {
                requestPermissions(new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE
                }, REQ_MEDIA_PERM);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "requestMediaPermissions failed", e);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MEDIA_PERM) {
            if (hasMediaPermission()) {
                scanDeviceMediaAsync();
            } else {
                notifyJsError(getString(R.string.err_perm_denied));
            }
        }
    }

    private void scanDeviceMediaAsync() {
        executeBg(() -> {
            JSONArray videosArr = new JSONArray();
            JSONArray audiosArr = new JSONArray();
            boolean vidPerm = hasVideoPermission();
            boolean audPerm = hasAudioPermission();
            boolean partialVid = hasPartialVisualPermission();

            if (vidPerm || partialVid) try {
                String[] vProj = {
                        MediaStore.Video.Media._ID,
                        MediaStore.Video.Media.DISPLAY_NAME,
                        MediaStore.Video.Media.DURATION,
                        MediaStore.Video.Media.SIZE,
                        MediaStore.Video.Media.HEIGHT,
                        MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                        MediaStore.Video.Media.DATE_ADDED
                };
                try (Cursor cur = getContentResolver().query(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        vProj, null, null,
                        MediaStore.Video.Media.DATE_ADDED + " DESC")) {
                    if (cur != null) {
                        int limit = 0;
                        while (cur.moveToNext() && limit < MAX_VIDEOS_SCAN) {
                            try {
                                long id = cur.getLong(0);
                                Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                                JSONObject o = new JSONObject();
                                o.put("id", String.valueOf(id));
                                o.put("title", cur.getString(1) != null ? cur.getString(1) : "Video");
                                o.put("uri", uri.toString());
                                o.put("duration", Math.max(0L, cur.getLong(2)));
                                o.put("size", Math.max(0L, cur.getLong(3)));
                                o.put("height", Math.max(0, cur.getInt(4)));
                                o.put("folder", cur.getString(5) != null ? cur.getString(5) : "Device");
                                o.put("dateAdded", cur.getLong(6));
                                videosArr.put(o);
                                limit++;
                            } catch (RuntimeException | JSONException e) {
                                Log.w(TAG, "Skipped corrupt video row", e);
                            }
                        }
                    }
                }
            } catch (SecurityException | IllegalArgumentException e) {
                Log.w(TAG, "Video scan unavailable", e);
            }

            if (audPerm) try {
                String[] aProj = {
                        MediaStore.Audio.Media._ID,
                        MediaStore.Audio.Media.TITLE,
                        MediaStore.Audio.Media.ARTIST,
                        MediaStore.Audio.Media.ALBUM,
                        MediaStore.Audio.Media.DURATION
                };
                try (Cursor cur = getContentResolver().query(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        aProj,
                        MediaStore.Audio.Media.DURATION + " >= 1500",
                        null,
                        MediaStore.Audio.Media.DATE_ADDED + " DESC")) {
                    if (cur != null) {
                        int limit = 0;
                        while (cur.moveToNext() && limit < MAX_AUDIOS_SCAN) {
                            try {
                                long id = cur.getLong(0);
                                Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
                                JSONObject o = new JSONObject();
                                o.put("id", "a" + id);
                                o.put("title", cur.getString(1) != null ? cur.getString(1) : "Audio Track");
                                String artist = cur.getString(2);
                                o.put("artist", artist != null && !"<unknown>".equals(artist) ? artist : "Unknown Artist");
                                o.put("album", cur.getString(3) != null ? cur.getString(3) : "");
                                o.put("duration", Math.max(0L, cur.getLong(4)));
                                o.put("uri", uri.toString());
                                audiosArr.put(o);
                                limit++;
                            } catch (RuntimeException | JSONException e) {
                                Log.w(TAG, "Skipped corrupt audio row", e);
                            }
                        }
                    }
                }
            } catch (SecurityException | IllegalArgumentException e) {
                Log.w(TAG, "Audio scan unavailable", e);
            }

            try {
                JSONObject perm = new JSONObject();
                perm.put("video", vidPerm);
                perm.put("audio", audPerm);
                perm.put("partialVideo", partialVid);
                JSONObject payload = new JSONObject();
                payload.put("videos", videosArr);
                payload.put("audios", audiosArr);
                payload.put("permStatus", perm);
                evalJs("window.onNativeMediaLoaded && window.onNativeMediaLoaded(" + JSONObject.quote(payload.toString()) + ");");
            } catch (JSONException e) {
                Log.w(TAG, "Payload encode failed", e);
            }
        });
    }

    @SuppressWarnings("deprecation")
    private Bitmap loadLegacyThumbnail(long id) {
        return MediaStore.Video.Thumbnails.getThumbnail(
                getContentResolver(), id, MediaStore.Video.Thumbnails.MINI_KIND, null);
    }

    private void loadVideoThumbAsync(final String idStr) {
        if (idStr == null || idStr.trim().isEmpty()) return;
        String cached = thumbCache.get(idStr);
        if (cached != null) {
            sendThumbToJs(idStr, cached);
            return;
        }
        executeBg(() -> {
            try {
                long id = Long.parseLong(idStr);
                Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                Bitmap bmp;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    bmp = getContentResolver().loadThumbnail(uri, new Size(220, 132), null);
                } else {
                    bmp = loadLegacyThumbnail(id);
                }
                if (bmp != null) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos);
                    byte[] bytes = bos.toByteArray();
                    bmp.recycle();
                    if (bytes.length > 0) {
                        String dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
                        thumbCache.put(idStr, dataUrl);
                        sendThumbToJs(idStr, dataUrl);
                    }
                }
            } catch (NumberFormatException | IOException | SecurityException e) {
                Log.w(TAG, "Thumb load skipped for id=" + idStr);
            }
        });
    }

    private void sendThumbToJs(String id, String dataUrl) {
        evalJs("window.onNativeThumb && window.onNativeThumb(" + JSONObject.quote(id) + "," + JSONObject.quote(dataUrl) + ");");
    }

    // --- LibVLC Playback Engine (Main-thread owned) ---
    private void releasePlayer() {
        playbackGeneration++;
        isPrepared = false;
        pendingConfirmSeekMs = 0L;
        lastKnownPosMs = 0L;
        stopTicker();
        final MediaPlayer old = vlcPlayer;
        final ParcelFileDescriptor oldPfd = currentPfd;
        vlcPlayer = null;
        currentPfd = null;
        if (old != null) {
            try { old.setEventListener(null); } catch (RuntimeException ignored) {}
            if (voutAttached) {
                try { old.getVLCVout().detachViews(); } catch (RuntimeException ignored) {}
                voutAttached = false;
            }
            // Offload blocking JNI stop/release to strict-FIFO executor so UI thread never freezes/ANRs
            try {
                releaseExecutor.execute(() -> {
                    try { old.stop(); } catch (RuntimeException ignored) {}
                    try { old.release(); } catch (RuntimeException ignored) {}
                    if (oldPfd != null) {
                        try { oldPfd.close(); } catch (IOException ignored) {}
                    }
                });
            } catch (RejectedExecutionException ignored) {
                try { old.stop(); } catch (RuntimeException ignored2) {}
                try { old.release(); } catch (RuntimeException ignored2) {}
                if (oldPfd != null) {
                    try { oldPfd.close(); } catch (IOException ignored2) {}
                }
            }
        } else if (oldPfd != null) {
            try { oldPfd.close(); } catch (IOException ignored) {}
        }
        pendingTracksJson = "[]";
        pendingSubTracksJson = "[]";
        currentUri = null;
        abandonAudioFocus();
        stopNotificationService();
    }

    private void setVideoSurfaceUI(boolean video) {
        if (video) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (rootLayout != null) rootLayout.setBackgroundColor(Color.BLACK);
            if (webView != null) webView.setBackgroundColor(Color.TRANSPARENT);
            videoSurface.setVisibility(View.VISIBLE);
            subSurface.setVisibility(View.VISIBLE);
            updateSystemBarsForVideo(true, isLandscapeNow());
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            restoreDefaultBrightness();
            if (rootLayout != null) rootLayout.setBackgroundColor(Color.parseColor("#04060d"));
            videoSurface.setVisibility(View.GONE);
            subSurface.setVisibility(View.GONE);
            if (webView != null) webView.setBackgroundColor(Color.parseColor("#04060d"));
            updateSystemBarsForVideo(false, false);
        }
        updatePipParams();
    }

    private PictureInPictureParams buildPipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null;
        Rational aspect = new Rational(Math.max(1, videoWidth), Math.max(1, videoHeight));
        float r = aspect.floatValue();
        if (r < 0.42f) aspect = new Rational(42, 100);
        if (r > 2.38f) aspect = new Rational(238, 100);
        PictureInPictureParams.Builder b = new PictureInPictureParams.Builder().setAspectRatio(aspect);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setAutoEnterEnabled(isVideoMode && vlcPlayer != null && isPrepared);
        }
        return b.build();
    }

    private void updatePipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                PictureInPictureParams params = buildPipParams();
                if (params != null) setPictureInPictureParams(params);
            } catch (RuntimeException e) {
                Log.w(TAG, "updatePipParams skipped", e);
            }
        }
    }

    private void applyEQInternal(String bandsJson, int bass, int virt) {
        if (bandsJson != null) lastEqBandsJson = bandsJson;
        lastBass = Math.max(0, Math.min(1000, bass));
        lastVirt = Math.max(0, Math.min(1000, virt));
        if (vlcPlayer == null) return;
        try {
            if (vlcEqualizer == null) {
                vlcEqualizer = MediaPlayer.Equalizer.create();
            }
            JSONArray arr = new JSONArray(lastEqBandsJson);
            // Map 5 UI bands (60, 230, 910, 3.6k, 14k) across LibVLC's 10 bands smoothly
            float[] ui = new float[5];
            for (int i = 0; i < 5; i++) {
                ui[i] = (float) Math.max(-20.0, Math.min(20.0, arr.optDouble(i, 0.0)));
            }
            float bassBoostDb = (lastBass / 1000f) * 6f;
            // Spatial air/clarity contour mapped from Virtualizer slider (LibVLC EQ bands)
            float spatialAirDb = (lastVirt / 1000f) * 3.5f;
            float[] ten = {
                    ui[0] + bassBoostDb * 0.9f,
                    ui[0] + bassBoostDb * 0.7f,
                    (ui[0] + ui[1]) * 0.5f + bassBoostDb * 0.4f,
                    ui[1],
                    (ui[1] + ui[2]) * 0.5f - spatialAirDb * 0.25f,
                    ui[2] - spatialAirDb * 0.25f,
                    (ui[2] + ui[3]) * 0.5f + spatialAirDb * 0.35f,
                    ui[3] + spatialAirDb * 0.7f,
                    (ui[3] + ui[4]) * 0.5f + spatialAirDb * 0.9f,
                    ui[4] + spatialAirDb
            };
            int bandCount = Math.min(MediaPlayer.Equalizer.getBandCount(), ten.length);
            for (int i = 0; i < bandCount; i++) {
                vlcEqualizer.setAmp(i, Math.max(-20f, Math.min(20f, ten[i])));
            }
            vlcEqualizer.setPreAmp(0f);
            vlcPlayer.setEqualizer(vlcEqualizer);
        } catch (JSONException | RuntimeException e) {
            Log.w(TAG, "LibVLC EQ update skipped", e);
        }
    }

    @SuppressWarnings("deprecation")
    private String resolveReadableFilePath(Uri uri) {
        if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) return null;
        try (Cursor c = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.DATA}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String path = c.getString(0);
                if (path != null && !path.trim().isEmpty()) {
                    File f = new File(path);
                    if (f.isFile() && f.canRead()) {
                        return path;
                    }
                }
            }
        } catch (SecurityException | IllegalArgumentException ignored) {}
        return null;
    }

    private void startPlaybackOnMain(String uriStr, String title, String artist, boolean video, int startMs) {
        startPlaybackOnMain(uriStr, title, artist, video, startMs, false, -2, -2);
    }

    private void startPlaybackOnMain(String uriStr, String title, String artist, boolean video, int startMs,
                                     boolean keepSpuDelay, int restoreAudioId, int restoreSubId) {
        releasePlayer();
        if (uriStr == null || uriStr.trim().isEmpty()) {
            notifyJsError(getString(R.string.err_empty_uri));
            return;
        }
        initLibVLC();
        if (libVLC == null) {
            notifyJsError("LibVLC native engine failed to load on this device");
            return;
        }

        final int gen = playbackGeneration;
        isVideoMode = video;
        isPrepared = false;
        currentUri = uriStr;
        currentTitle = title == null ? "" : title;
        currentArtist = artist == null ? "" : artist;
        pendingSeekMs = Math.max(0L, startMs);
        pendingConfirmSeekMs = pendingSeekMs;
        lastKnownPosMs = pendingSeekMs;
        pendingRestoreAudioTrackId = restoreAudioId;
        pendingRestoreSubTrackId = restoreSubId;
        if (!keepSpuDelay) currentSpuDelayUs = 0L;
        setVideoSurfaceUI(video);
        boolean focused = requestAudioFocus();

        try {
            vlcPlayer = new MediaPlayer(libVLC);
            if (video) {
                IVLCVout vout = vlcPlayer.getVLCVout();
                vout.setVideoView(videoSurface);
                vout.setSubtitlesView(subSurface);
                int[] sz = getTrueWindowSize();
                if (sz[0] > 0 && sz[1] > 0) {
                    vout.setWindowSize(sz[0], sz[1]);
                }
                vout.attachViews(this);
                voutAttached = true;
                applyAspectRatio();
            }

            Uri uri = Uri.parse(uriStr);
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
            Media media;
            if ("content".equals(scheme)) {
                // Prefer real readable path when allowed so LibVLC auto-detects sidecar .srt/.ass files!
                String readablePath = resolveReadableFilePath(uri);
                if (readablePath != null) {
                    media = new Media(libVLC, readablePath);
                } else {
                    try {
                        currentPfd = getContentResolver().openFileDescriptor(uri, "r");
                    } catch (IOException | SecurityException e) {
                        currentPfd = null;
                    }
                    if (currentPfd != null) {
                        media = new Media(libVLC, currentPfd.getFileDescriptor());
                    } else {
                        media = new Media(libVLC, uri);
                    }
                }
            } else {
                media = new Media(libVLC, uri);
            }

            // Enable HW decoding with automatic SW fallback (or force pure SW when user toggles SW)
            // Handles HEVC 10-bit, E-AC3, AC3, DTS, Opus, ASS/SSA/PGS natively!
            media.setHWDecoderEnabled(!useSoftwareDecoder, useSoftwareDecoder);
            if (pendingSeekMs > 2000L) {
                media.addOption(":start-time=" + String.format(Locale.US, "%.2f", pendingSeekMs / 1000.0));
            }
            media.addOption(":network-caching=2000");
            media.addOption(":file-caching=1500");

            vlcPlayer.setMedia(media);
            media.release();

            vlcPlayer.setEventListener(event -> mainHandler.post(() -> {
                if (gen != playbackGeneration || vlcPlayer == null) return;
                switch (event.type) {
                    case MediaPlayer.Event.Opening:
                        evalJs("window.onNativeBuffering && window.onNativeBuffering(true, 0);");
                        break;
                    case MediaPlayer.Event.Buffering:
                        float buf = event.getBuffering();
                        evalJs("window.onNativeBuffering && window.onNativeBuffering(" + (buf < 99.5f) + "," + Math.round(buf) + ");");
                        break;
                    case MediaPlayer.Event.Playing:
                        isPrepared = true;
                        pendingSeekMs = 0L;
                        evalJs("window.onNativeBuffering && window.onNativeBuffering(false, 100);");
                        // Confirm resume/decoder-switch seek position in case :start-time was ignored on fd://
                        if (pendingConfirmSeekMs > 2000L) {
                            long targetSeek = pendingConfirmSeekMs;
                            pendingConfirmSeekMs = 0L;
                            long nowPos = vlcPlayer.getTime();
                            if (nowPos < 0L || nowPos + 2500L < targetSeek) {
                                try { vlcPlayer.setTime(targetSeek, true); } catch (RuntimeException ignored) {}
                            }
                        }
                        if (Math.abs(currentSpeed - 1.0f) > 0.01f) {
                            try { vlcPlayer.setRate(currentSpeed); } catch (RuntimeException ignored) {}
                        }
                        if (currentSpuDelayUs != 0L) {
                            try { vlcPlayer.setSpuDelay(currentSpuDelayUs); } catch (RuntimeException ignored) {}
                        }
                        applyEQInternal(lastEqBandsJson, lastBass, lastVirt);
                        refreshVlcTracks();
                        if (isVideoMode) applyAspectRatio();
                        updatePipParams();
                        updateMediaSessionState(true);
                        updatePlaybackNotification(true);
                        pushOrientationState();
                        pushCurrentState();
                        startTicker();
                        break;
                    case MediaPlayer.Event.Paused:
                        updateMediaSessionState(false);
                        updatePlaybackNotification(false);
                        pushCurrentState();
                        break;
                    case MediaPlayer.Event.ESAdded:
                    case MediaPlayer.Event.ESDeleted:
                    case MediaPlayer.Event.ESSelected:
                        refreshVlcTracks();
                        break;
                    case MediaPlayer.Event.LengthChanged:
                        pushCurrentState();
                        break;
                    case MediaPlayer.Event.EndReached:
                        stopTicker();
                        updateMediaSessionState(false);
                        evalJs("window.onNativeEnded && window.onNativeEnded();");
                        break;
                    case MediaPlayer.Event.EncounteredError:
                        handlePlaybackError(gen, "LibVLC could not play this file — try toggling SW decoder or check file integrity");
                        break;
                    default:
                        break;
                }
            }));

            if (focused) {
                vlcPlayer.play();
            } else {
                resumeOnFocusGain = true;
                evalJs("window.onNativeToast && window.onNativeToast('Audio focus unavailable — paused');");
                updateMediaSessionState(false);
            }
            evalJs("window.onNativeAudioWarning && window.onNativeAudioWarning('');");
        } catch (RuntimeException err) {
            handlePlaybackError(gen, getString(R.string.err_media_open) + ": " + (err.getMessage() != null ? err.getMessage() : "error"));
        }
    }

    private void handlePlaybackError(int gen, String reason) {
        if (gen != playbackGeneration) return;
        boolean wasVideo = isVideoMode;
        releasePlayer();
        isVideoMode = false;
        if (wasVideo) {
            setVideoSurfaceUI(false);
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        }
        evalJs("window.onNativeBuffering && window.onNativeBuffering(false, 0);");
        notifyJsError(reason);
    }

    private void applyPendingTrackRestore() {
        if (vlcPlayer == null) return;
        try {
            if (pendingRestoreAudioTrackId >= -1) {
                MediaPlayer.TrackDescription[] aTracks = vlcPlayer.getAudioTracks();
                if (aTracks != null) {
                    for (MediaPlayer.TrackDescription t : aTracks) {
                        if (t != null && t.id == pendingRestoreAudioTrackId) {
                            vlcPlayer.setAudioTrack(pendingRestoreAudioTrackId);
                            pendingRestoreAudioTrackId = -2;
                            break;
                        }
                    }
                }
            }
            if (pendingRestoreSubTrackId >= -1) {
                MediaPlayer.TrackDescription[] sTracks = vlcPlayer.getSpuTracks();
                if (pendingRestoreSubTrackId == -1) {
                    if (sTracks != null && sTracks.length > 0) {
                        vlcPlayer.setSpuTrack(-1);
                        pendingRestoreSubTrackId = -2;
                    }
                } else if (sTracks != null) {
                    for (MediaPlayer.TrackDescription t : sTracks) {
                        if (t != null && t.id == pendingRestoreSubTrackId) {
                            vlcPlayer.setSpuTrack(pendingRestoreSubTrackId);
                            pendingRestoreSubTrackId = -2;
                            break;
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private void refreshVlcTracks() {
        if (vlcPlayer == null) return;
        applyPendingTrackRestore();
        JSONArray audioArr = new JSONArray();
        JSONArray subArr = new JSONArray();
        try {
            int activeAud = vlcPlayer.getAudioTrack();
            MediaPlayer.TrackDescription[] aTracks = vlcPlayer.getAudioTracks();
            if (aTracks != null) {
                for (MediaPlayer.TrackDescription t : aTracks) {
                    if (t == null || t.id < 0) continue; // skip "Disable"
                    JSONObject o = new JSONObject();
                    o.put("index", t.id);
                    o.put("label", t.name != null && !t.name.isEmpty() ? t.name : ("Audio Track " + t.id));
                    o.put("lang", "");
                    o.put("codec", "VLC");
                    o.put("supported", true);
                    o.put("selected", t.id == activeAud);
                    audioArr.put(o);
                }
            }
            int activeSub = vlcPlayer.getSpuTrack();
            MediaPlayer.TrackDescription[] sTracks = vlcPlayer.getSpuTracks();
            if (sTracks != null) {
                for (MediaPlayer.TrackDescription t : sTracks) {
                    if (t == null || t.id < 0) continue; // skip "Disable"
                    JSONObject o = new JSONObject();
                    o.put("index", t.id);
                    o.put("label", t.name != null && !t.name.isEmpty() ? t.name : ("Subtitle " + t.id));
                    o.put("lang", "");
                    o.put("codec", "VLC");
                    o.put("selected", t.id == activeSub);
                    subArr.put(o);
                }
            }
        } catch (RuntimeException | JSONException e) {
            Log.w(TAG, "refreshVlcTracks failed", e);
        }
        pendingTracksJson = audioArr.toString();
        pendingSubTracksJson = subArr.toString();
        evalJs("window.onNativeTracksUpdated && window.onNativeTracksUpdated("
                + JSONObject.quote(pendingTracksJson) + ","
                + JSONObject.quote(pendingSubTracksJson) + ");");
    }

    @Override
    public void onNewVideoLayout(IVLCVout vlcVout, int width, int height, int visibleWidth, int visibleHeight, int sarNum, int sarDen) {
        if (width > 0 && height > 0) {
            int dw = visibleWidth > 0 ? visibleWidth : width;
            int dh = visibleHeight > 0 ? visibleHeight : height;
            if (sarNum > 0 && sarDen > 0 && sarNum != sarDen) {
                dw = Math.round(dw * ((float) sarNum / (float) sarDen));
            }
            videoWidth = Math.max(1, dw);
            videoHeight = Math.max(1, dh);
            mainHandler.post(() -> {
                applyAspectRatio();
                updatePipParams();
            });
        }
    }

    @SuppressWarnings("deprecation")
    private int[] getTrueWindowSize() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Rect b = getWindowManager().getCurrentWindowMetrics().getBounds();
                if (b.width() > 0 && b.height() > 0) return new int[]{b.width(), b.height()};
            } else {
                DisplayMetrics dm = new DisplayMetrics();
                getWindowManager().getDefaultDisplay().getRealMetrics(dm);
                if (dm.widthPixels > 0 && dm.heightPixels > 0) return new int[]{dm.widthPixels, dm.heightPixels};
            }
        } catch (RuntimeException ignored) {}
        return new int[]{rootLayout != null ? rootLayout.getWidth() : 0, rootLayout != null ? rootLayout.getHeight() : 0};
    }

    private void applySurfaceLayout(SurfaceView sv, int sw, int sh, int cw, int ch) {
        if (sv == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) sv.getLayoutParams();
        if (lp == null) {
            lp = new FrameLayout.LayoutParams(sw, sh, Gravity.TOP | Gravity.START);
        }
        int lm = (cw - sw) / 2;
        int tm = (ch - sh) / 2;
        if (lp.width != sw || lp.height != sh || lp.leftMargin != lm || lp.topMargin != tm || lp.gravity != (Gravity.TOP | Gravity.START)) {
            lp.width = sw;
            lp.height = sh;
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.setMargins(lm, tm, 0, 0);
            sv.setLayoutParams(lp);
        }
    }

    private void applyAspectRatio() {
        if (vlcPlayer == null || !isVideoMode || videoSurface == null) return;
        int[] sz = getTrueWindowSize();
        int cw = rootLayout != null && rootLayout.getWidth() > 0 ? Math.max(rootLayout.getWidth(), sz[0]) : sz[0];
        int ch = rootLayout != null && rootLayout.getHeight() > 0 ? Math.max(rootLayout.getHeight(), sz[1]) : sz[1];
        if (cw <= 0 || ch <= 0) return;

        double vw = Math.max(1, videoWidth);
        double vh = Math.max(1, videoHeight);
        double dar = (double) cw / (double) ch;
        double ar = vw / vh;
        int sw = cw;
        int sh = ch;
        String vlcAr = null;

        switch (currentAspect) {
            case "Fill":
                if (dar < ar) {
                    sh = ch;
                    sw = (int) Math.round(ch * ar);
                } else {
                    sw = cw;
                    sh = (int) Math.round(cw / ar);
                }
                break;
            case "Stretch":
                sw = cw;
                sh = ch;
                vlcAr = cw + ":" + ch;
                break;
            case "16:9":
                ar = 16.0 / 9.0;
                if (dar < ar) { sw = cw; sh = (int) Math.round(cw / ar); }
                else { sh = ch; sw = (int) Math.round(ch * ar); }
                vlcAr = "16:9";
                break;
            case "4:3":
                ar = 4.0 / 3.0;
                if (dar < ar) { sw = cw; sh = (int) Math.round(cw / ar); }
                else { sh = ch; sw = (int) Math.round(ch * ar); }
                vlcAr = "4:3";
                break;
            case "Fit":
            default:
                if (dar < ar) {
                    sw = cw;
                    sh = (int) Math.round(cw / ar);
                } else {
                    sh = ch;
                    sw = (int) Math.round(ch * ar);
                }
                break;
        }

        // Exact pixel-centered sizing (bypasses VideoHelper==null no-op & OxygenOS FrameLayout clamping)
        applySurfaceLayout(videoSurface, Math.max(1, sw), Math.max(1, sh), cw, ch);
        // Clamp subtitle surface inside visible viewport so ASS/SRT lines never crop off-screen on Fill zoom
        int subW = Math.min(Math.max(1, sw), cw);
        int subH = Math.min(Math.max(1, sh), ch);
        applySurfaceLayout(subSurface, subW, subH, cw, ch);

        if (voutAttached) {
            try { vlcPlayer.getVLCVout().setWindowSize(Math.max(1, sw), Math.max(1, sh)); } catch (RuntimeException ignored) {}
        }
        try {
            vlcPlayer.setScale(0f);
            vlcPlayer.setAspectRatio(vlcAr);
        } catch (RuntimeException ignored) {}
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateSystemBarsForVideo(isVideoMode, newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE);
        pushOrientationState();
        if (isVideoMode) {
            mainHandler.postDelayed(this::applyAspectRatio, 120);
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPiP, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPiP, newConfig);
        if (webView != null) {
            webView.setVisibility(isInPiP ? View.INVISIBLE : View.VISIBLE);
        }
        if (!isInPiP) {
            updateSystemBarsForVideo(isVideoMode, isLandscapeNow());
        }
        if (isVideoMode) {
            mainHandler.postDelayed(this::applyAspectRatio, 100);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        if ((data.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {}
        }

        if (requestCode == REQ_PICK_SUB) {
            // Copy content:// subtitle to cacheDir (file://) so native LibVLC libass/srt always opens it reliably!
            executeBg(() -> {
                String name = resolveDisplayName(uri);
                Uri slaveUri = copySubtitleToCache(uri, name);
                final Uri targetUri = slaveUri != null ? slaveUri : uri;
                final String finalName = name;
                mainHandler.post(() -> {
                    if (vlcPlayer != null && isVideoMode) {
                        boolean added = vlcPlayer.addSlave(IMedia.Slave.Type.Subtitle, targetUri, true);
                        refreshVlcTracks();
                        mainHandler.postDelayed(this::refreshVlcTracks, 350);
                        evalJs("window.onNativeToast && window.onNativeToast("
                                + JSONObject.quote(added ? ("Loaded subtitle: " + finalName) : "Could not attach subtitle file") + ");");
                    }
                });
            });
        } else if (requestCode == REQ_PICK_FILE) {
            executeBg(() -> {
                String mime = null;
                try { mime = getContentResolver().getType(uri); } catch (SecurityException ignored) {}
                String name = resolveDisplayName(uri);
                boolean isAudio = (mime != null && mime.startsWith("audio/")) || isAudioExtension(name);
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", "pick-" + System.currentTimeMillis());
                    o.put("title", name == null ? "Media File" : name);
                    o.put("uri", uri.toString());
                    o.put("folder", "Picked");
                    o.put("isAudio", isAudio);
                    o.put("duration", 0);
                    evalJs("window.onNativeFilePicked && window.onNativeFilePicked(" + JSONObject.quote(o.toString()) + ");");
                } catch (JSONException ignored) {}
            });
        }
    }

    private String resolveDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n;
            }
        } catch (SecurityException | IllegalArgumentException ignored) {}
        String last = uri.getLastPathSegment();
        if (last != null) {
            int colon = last.lastIndexOf(':');
            if (colon >= 0 && colon + 1 < last.length()) last = last.substring(colon + 1);
            int slash = last.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < last.length()) last = last.substring(slash + 1);
            if (!last.trim().isEmpty()) return last;
        }
        return "Media File";
    }

    private Uri copySubtitleToCache(Uri uri, String displayName) {
        if (uri == null) return null;
        if ("file".equalsIgnoreCase(uri.getScheme())) return uri;
        cleanupCachedSubtitles();
        String safe = (displayName == null ? "subtitle.srt" : displayName).replaceAll("[^a-zA-Z0-9._-]", "_");
        if (!safe.contains(".")) safe = safe + ".srt";
        File outFile = new File(getCacheDir(), "ext_sub_" + System.currentTimeMillis() + "_" + safe);
        try (InputStream in = getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(outFile)) {
            if (in == null) return null;
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_EXT_SUB_BYTES) {
                    Log.w(TAG, "External subtitle exceeded 5MB limit");
                    break;
                }
                out.write(buf, 0, n);
            }
            out.flush();
            return total > 0 ? Uri.fromFile(outFile) : null;
        } catch (IOException | SecurityException e) {
            Log.w(TAG, "copySubtitleToCache failed", e);
            if (outFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
            }
            return null;
        }
    }

    private void cleanupCachedSubtitles() {
        try {
            File[] files = getCacheDir().listFiles();
            if (files == null) return;
            for (File f : files) {
                if (f != null && f.getName().startsWith("ext_sub_")) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private void handleBackAction() {
        mainHandler.post(() -> {
            if (webView == null || !pageLoaded) { finish(); return; }
            webView.evaluateJavascript("(function(){ return window.handleAndroidBack ? window.handleAndroidBack() : false; })()",
                    value -> { if (!"true".equals(value)) finish(); });
        });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBackAction();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && isVideoMode) {
            updateSystemBarsForVideo(true, isLandscapeNow());
            mainHandler.post(this::applyAspectRatio);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        isActivityVisible = true;
        updateSystemBarsForVideo(isVideoMode, isLandscapeNow());
        pushDeviceLevels();
        if (vlcPlayer != null) {
            startTicker();
            mainHandler.postDelayed(this::applyAspectRatio, 80);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        isActivityVisible = false;
        boolean inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode();
        if (vlcPlayer != null && !inPip) {
            if (isVideoMode || !bgAudioEnabled) {
                if (vlcPlayer.isPlaying()) {
                    vlcPlayer.pause();
                    updateMediaSessionState(false);
                }
                stopTicker();
            }
        } else if (!inPip) {
            stopTicker();
        }
    }

    @Override
    protected void onDestroy() {
        stopTicker();
        restoreDefaultBrightness();
        unregisterNoisyReceiver();
        MediaPlaybackService.setControlListener(null);
        bgExecutor.shutdownNow();
        releasePlayer();
        vlcEqualizer = null;
        final LibVLC oldLib = libVLC;
        libVLC = null;
        if (oldLib != null) {
            try {
                releaseExecutor.execute(() -> {
                    try { oldLib.release(); } catch (RuntimeException ignored) {}
                    cleanupCachedSubtitles();
                });
            } catch (RejectedExecutionException ignored) {
                try { oldLib.release(); } catch (RuntimeException ignored2) {}
                cleanupCachedSubtitles();
            }
        } else {
            cleanupCachedSubtitles();
        }
        releaseExecutor.shutdown();
        if (mediaSession != null) {
            try { mediaSession.release(); } catch (RuntimeException ignored) {}
            mediaSession = null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallback != null) {
            try { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback); } catch (RuntimeException ignored) {}
        }
        if (webView != null) {
            if (rootLayout != null) {
                try { rootLayout.removeView(webView); } catch (RuntimeException ignored) {}
            }
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    // --- JavaScript Bridge (LibVLC 3.7.8) ---
    public class MediaBridge {
        @JavascriptInterface
        public void scanMedia() { scanDeviceMediaAsync(); }

        @JavascriptInterface
        public void requestPermissions() { mainHandler.post(MainActivity.this::requestMediaPermissions); }

        @JavascriptInterface
        public void requestThumb(String id) { loadVideoThumbAsync(id); }

        @JavascriptInterface
        public void playVideo(String uri, String title, int startMs) {
            mainHandler.post(() -> startPlaybackOnMain(uri, title, "", true, startMs));
        }

        @JavascriptInterface
        public void playAudio(String uri, String title, String artist) {
            mainHandler.post(() -> startPlaybackOnMain(uri, title, artist, false, 0));
        }

        @JavascriptInterface
        public void stopVideo() {
            mainHandler.post(() -> {
                releasePlayer();
                isVideoMode = false;
                setVideoSurfaceUI(false);
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            });
        }

        @JavascriptInterface
        public void togglePlayPause() {
            mainHandler.post(() -> {
                if (vlcPlayer == null) return;
                if (vlcPlayer.isPlaying()) {
                    vlcPlayer.pause();
                    updateMediaSessionState(false);
                    updatePlaybackNotification(false);
                } else if (requestAudioFocus()) {
                    vlcPlayer.play();
                    startTicker();
                    updateMediaSessionState(true);
                    updatePlaybackNotification(true);
                }
                pushCurrentState();
            });
        }

        @JavascriptInterface
        public void seekTo(int ms) {
            mainHandler.post(() -> {
                long safeMs = Math.max(0L, ms);
                if (vlcPlayer == null) { pendingSeekMs = safeMs; lastKnownPosMs = safeMs; return; }
                long dur = Math.max(0L, vlcPlayer.getLength());
                long target = dur > 0L ? Math.min(safeMs, dur) : safeMs;
                lastKnownPosMs = target;
                vlcPlayer.setTime(target, true);
                updateMediaSessionState(vlcPlayer.isPlaying());
                pushCurrentState();
            });
        }

        @JavascriptInterface
        public void setSpeed(double speed) {
            mainHandler.post(() -> {
                if (!Double.isFinite(speed)) return;
                currentSpeed = (float) Math.max(0.25, Math.min(4.0, speed));
                if (vlcPlayer != null) {
                    try { vlcPlayer.setRate(currentSpeed); } catch (RuntimeException ignored) {}
                    updateMediaSessionState(vlcPlayer.isPlaying());
                }
            });
        }

        @JavascriptInterface
        public void setAspect(String mode) {
            mainHandler.post(() -> {
                currentAspect = mode == null ? "Fit" : mode;
                applyAspectRatio();
            });
        }

        @JavascriptInterface
        public void setSubDelay(int delayMs) {
            mainHandler.post(() -> {
                currentSpuDelayUs = delayMs * 1000L;
                if (vlcPlayer != null) {
                    try { vlcPlayer.setSpuDelay(currentSpuDelayUs); } catch (RuntimeException ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void toggleDecoder() {
            mainHandler.post(() -> {
                useSoftwareDecoder = !useSoftwareDecoder;
                if (vlcPlayer != null && currentUri != null) {
                    long rawPos = vlcPlayer.getTime();
                    int pos = (int) (rawPos >= 0L ? rawPos : Math.max(0L, lastKnownPosMs));
                    int audId = -2;
                    int subId = -2;
                    try { audId = vlcPlayer.getAudioTrack(); } catch (RuntimeException ignored) {}
                    try { subId = vlcPlayer.getSpuTrack(); } catch (RuntimeException ignored) {}
                    String u = currentUri, t = currentTitle, a = currentArtist;
                    boolean v = isVideoMode;
                    startPlaybackOnMain(u, t, a, v, pos, true, audId, subId);
                }
                evalJs("window.onNativeToast && window.onNativeToast("
                        + JSONObject.quote(useSoftwareDecoder ? "Switched to Software Decoder (SW)" : "Switched to Hardware+Auto Decoder (HW+)") + ");");
            });
        }

        @JavascriptInterface
        public void setBrightness(double level) {
            mainHandler.post(() -> {
                if (!Double.isFinite(level)) return;
                try {
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = Math.max(0.01f, Math.min(1.0f, (float) level));
                    getWindow().setAttributes(lp);
                } catch (RuntimeException ignored) {}
            });
        }

        @JavascriptInterface
        public void resetBrightness() {
            mainHandler.post(MainActivity.this::restoreDefaultBrightness);
        }

        @JavascriptInterface
        public void setVolume(double level) {
            mainHandler.post(() -> {
                if (!Double.isFinite(level)) return;
                try {
                    if (audioManager == null) return;
                    int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int target = Math.max(0, Math.min(max, (int) Math.round(level * max)));
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
                } catch (RuntimeException ignored) {}
            });
        }

        @JavascriptInterface
        public void applyEQ(String bandsJson, int bass, int virt) {
            mainHandler.post(() -> applyEQInternal(bandsJson, bass, virt));
        }

        @JavascriptInterface
        public void selectTrack(int trackIndex) {
            mainHandler.post(() -> {
                if (vlcPlayer == null) return;
                pendingRestoreAudioTrackId = -2;
                vlcPlayer.setAudioTrack(trackIndex);
                refreshVlcTracks();
                mainHandler.postDelayed(MainActivity.this::refreshVlcTracks, 220);
            });
        }

        @JavascriptInterface
        public void selectSubTrack(int trackIndex) {
            mainHandler.post(() -> {
                if (vlcPlayer == null) return;
                pendingRestoreSubTrackId = -2;
                vlcPlayer.setSpuTrack(trackIndex);
                refreshVlcTracks();
                mainHandler.postDelayed(MainActivity.this::refreshVlcTracks, 220);
            });
        }

        @JavascriptInterface
        public void deselectSubTrack() {
            mainHandler.post(() -> {
                if (vlcPlayer == null) return;
                pendingRestoreSubTrackId = -2;
                vlcPlayer.setSpuTrack(-1);
                refreshVlcTracks();
                mainHandler.postDelayed(MainActivity.this::refreshVlcTracks, 220);
            });
        }

        @JavascriptInterface
        public void setBgAudio(boolean enabled) {
            mainHandler.post(() -> {
                bgAudioEnabled = enabled;
                if (!enabled) stopNotificationService();
            });
        }

        private String resolveExactMime(Uri uri, String uriStr, String title) {
            try {
                String detected = getContentResolver().getType(uri);
                if (detected != null && !detected.isEmpty() && !"*/*".equals(detected)) return detected;
            } catch (SecurityException ignored) {}
            String[] checks = {uriStr != null ? uriStr : "", title != null ? title : ""};
            for (String raw : checks) {
                String low = raw.toLowerCase(Locale.ROOT);
                if (low.endsWith(".mkv")) return "video/x-matroska";
                if (low.endsWith(".mp4") || low.endsWith(".m4v")) return "video/mp4";
                if (low.endsWith(".webm")) return "video/webm";
                if (low.endsWith(".avi")) return "video/x-msvideo";
                if (low.endsWith(".mov")) return "video/quicktime";
                if (low.endsWith(".ts") || low.endsWith(".m2ts")) return "video/mp2t";
                if (low.endsWith(".m3u8")) return "application/x-mpegURL";
                if (low.endsWith(".mp3")) return "audio/mpeg";
                if (low.endsWith(".flac")) return "audio/flac";
                if (low.endsWith(".m4a")) return "audio/mp4";
            }
            return isVideoMode ? "video/*" : "*/*";
        }

        @JavascriptInterface
        public void openExternal(String uriStr, String title) {
            mainHandler.post(() -> {
                if (uriStr == null || uriStr.trim().isEmpty()) return;
                try {
                    Uri parsed = Uri.parse(uriStr);
                    String mime = resolveExactMime(parsed, uriStr, title);
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(parsed, mime);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "Open with external player"));
                } catch (RuntimeException e) {
                    notifyJsError("No external player app found");
                }
            });
        }

        @JavascriptInterface
        public void toggleOrientation() {
            mainHandler.post(() -> {
                boolean goPortrait = isLandscapeNow();
                setRequestedOrientation(goPortrait
                        ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                updateSystemBarsForVideo(isVideoMode, !goPortrait);
                evalJs("window.onNativeOrientationChanged && window.onNativeOrientationChanged(" + (!goPortrait) + ");");
                mainHandler.postDelayed(MainActivity.this::applyAspectRatio, 180);
            });
        }

        @JavascriptInterface
        public void enterPiP() {
            mainHandler.post(() -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isVideoMode) {
                    try {
                        PictureInPictureParams params = buildPipParams();
                        if (params != null) enterPictureInPictureMode(params);
                    } catch (IllegalStateException ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void pickFile(String mime) {
            mainHandler.post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType(mime == null ? "*/*" : mime);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(i, REQ_PICK_FILE);
                } catch (RuntimeException e) {
                    notifyJsError("File picker unavailable");
                }
            });
        }

        @JavascriptInterface
        public void pickSubtitle() {
            mainHandler.post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivityForResult(i, REQ_PICK_SUB);
                } catch (RuntimeException e) {
                    notifyJsError("Subtitle picker unavailable");
                }
            });
        }

        @JavascriptInterface
        @SuppressWarnings("deprecation")
        public void vibrate(int ms) {
            try {
                if (vibrator == null || !vibrator.hasVibrator()) return;
                long dur = Math.max(5, Math.min(ms, 80));
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    vibrator.vibrate(dur);
                }
            } catch (RuntimeException ignored) {}
        }
    }
}
