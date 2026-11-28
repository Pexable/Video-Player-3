package com.example.offlinevideoplayer;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PictureInPictureParams;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.audiofx.Equalizer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Rational;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class PlayerActivity extends Activity {
    static final String PREFS = "playback";
    private static final int DIALOG = android.R.style.Theme_Material_Dialog_Alert;
    private static final int ACCENT = 0xFFFF7A1A;

    private static PlayerActivity active;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExoPlayer player;
    private PlayerView playerView;
    private SharedPreferences prefs;
    private AudioManager audio;
    private Equalizer equalizer;

    private String[] ids, names;
    private long[] sizes, startPositions;

    private FrameLayout controls;
    private TextView title, timeNow, timeLeft, hint, audioLabel;
    private SeekBar seekBar;
    private Icon playIcon, unlockButton;

    private boolean locked, audioOnly, seeking, longPressed;
    private long abStart = -1, abEnd = -1;
    private int resizeIndex, rotateIndex, ticks;
    private float normalSpeed = 1f;

    private int dragMode; // 0 none, 1 seek, 2 brightness, 3 volume
    private long dragStartPos, dragTarget;
    private float dragStartLevel;

    private final Runnable hideControls = () -> {
        if (player != null && player.isPlaying() && !seeking) controls.setVisibility(View.GONE);
    };
    private final Runnable hideHint = () -> hint.setVisibility(View.GONE);
    private final Runnable hideUnlock = () -> unlockButton.setVisibility(View.GONE);
    private final Runnable sleep = () -> {
        if (player != null) player.pause();
        showHint("স্লিপ টাইমার: ভিডিও থামানো হয়েছে");
    };
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (player == null) return;
            long pos = player.getCurrentPosition();
            if (abStart >= 0 && abEnd > abStart && pos >= abEnd) player.seekTo(abStart);
            if (!seeking) updateTime(pos);
            if (++ticks % 8 == 0 && player.isPlaying()) saveCurrent();
            handler.postDelayed(this, 250);
        }
    };

    /* ---------- Lifecycle ---------- */
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (active != null) active.finish();
        active = this;

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        ids = getIntent().getStringArrayExtra("ids");
        names = getIntent().getStringArrayExtra("names");
        sizes = getIntent().getLongArrayExtra("sizes");
        startPositions = getIntent().getLongArrayExtra("positions");
        if (ids == null || ids.length == 0) {
            finish();
            return;
        }

        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(this, renderers).build();
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(), true);
        player.setHandleAudioBecomingNoisy(true);

        buildUi();
        playerView.setPlayer(player);
        player.addListener(listener);

        List<MediaItem> list = new ArrayList<>();
        for (String id : ids) {
            Uri uri = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
            list.add(new MediaItem.Builder().setUri(uri).setMediaId(id).build());
        }
        int index = state != null ? state.getInt("index") : getIntent().getIntExtra("index", 0);
        index = Math.max(0, Math.min(ids.length - 1, index));
        player.setMediaItems(list, index, resumePosition(index));
        player.prepare();
        player.play();
        title.setText(names[index]);
        handler.post(tick);
        showControls();
    }

    @Override
    protected void onPause() {
        saveCurrent();
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (player != null && !audioOnly) player.pause();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (player != null) out.putInt("index", player.getCurrentMediaItemIndex());
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (equalizer != null) equalizer.release();
        if (player != null) {
            saveCurrent();
            player.release();
            player = null;
        }
        if (active == this) active = null;
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (locked) showUnlock();
        else super.onBackPressed();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, Configuration config) {
        super.onPictureInPictureModeChanged(inPip, config);
        if (inPip) {
            controls.setVisibility(View.GONE);
            hint.setVisibility(View.GONE);
            unlockButton.setVisibility(View.GONE);
        } else if (!locked) {
            showControls();
        }
    }

    /* ---------- Player events ---------- */
    private final Player.Listener listener = new Player.Listener() {
        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            playIcon.setType(isPlaying ? Icon.PAUSE : Icon.PLAY);
            if (isPlaying) {
                handler.removeCallbacks(hideControls);
                handler.postDelayed(hideControls, 4000);
            } else {
                saveCurrent();
            }
        }

        @Override
        public void onMediaItemTransition(MediaItem item, int reason) {
            abStart = abEnd = -1;
            title.setText(names[player.getCurrentMediaItemIndex()]);
        }

        @Override
        public void onPositionDiscontinuity(Player.PositionInfo from, Player.PositionInfo to, int reason) {
            if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
                    && from.mediaItemIndex != to.mediaItemIndex) {
                store(from.mediaItemIndex, 0);
                long resume = resumePosition(to.mediaItemIndex);
                if (resume > 0) player.seekTo(resume);
            }
        }

        @Override
        public void onPlaybackStateChanged(int playbackState) {
            if (playbackState == Player.STATE_ENDED) {
                store(player.getCurrentMediaItemIndex(), 0);
                controls.setVisibility(locked ? View.GONE : View.VISIBLE);
            }
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            Toast.makeText(PlayerActivity.this,
                    "ভিডিও চালানো যায়নি: " + error.getErrorCodeName(), Toast.LENGTH_LONG).show();
        }
    };

    /* ---------- Resume position ---------- */
    private long resumePosition(int index) {
        long fallback = startPositions != null ? startPositions[index] : 0;
        return prefs.getLong("p_" + ids[index], fallback);
    }

    private void store(int index, long position) {
        prefs.edit()
                .putLong("p_" + ids[index], position)
                .putLong("t_" + ids[index], System.currentTimeMillis())
                .apply();
    }

    private void saveCurrent() {
        if (player == null || player.getPlaybackState() == Player.STATE_IDLE) return;
        long duration = player.getDuration();
        if (duration == C.TIME_UNSET) return;
        long pos = player.getCurrentPosition();
        store(player.getCurrentMediaItemIndex(), pos > duration - 3000 ? 0 : pos);
    }

    /* ---------- UI ---------- */
    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(float size) {
        TextView t = new TextView(this);
        t.setTextColor(Color.WHITE);
        t.setTextSize(size);
        return t;
    }

    private GradientDrawable pill(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(14));
        return d;
    }

    private Icon button(LinearLayout row, int type, String label, View.OnClickListener action) {
        Icon icon = new Icon(this, type);
        icon.setContentDescription(label);
        icon.setOnClickListener(v -> {
            showControls();
            action.onClick(v);
        });
        row.addView(icon, new LinearLayout.LayoutParams(0, dp(52), 1));
        return icon;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        playerView = new PlayerView(this);
        playerView.setUseController(false);
        root.addView(playerView, new FrameLayout.LayoutParams(-1, -1));

        audioLabel = text(18);
        audioLabel.setText("♪ অডিও মোড");
        audioLabel.setGravity(Gravity.CENTER);
        audioLabel.setBackgroundColor(Color.BLACK);
        audioLabel.setVisibility(View.GONE);
        root.addView(audioLabel, new FrameLayout.LayoutParams(-1, -1));

        View touch = new View(this);
        setupGestures(touch);
        root.addView(touch, new FrameLayout.LayoutParams(-1, -1));

        controls = new FrameLayout(this);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(4), dp(28), dp(4), dp(24));
        top.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xCC000000, 0x00000000}));
        Icon back = new Icon(this, Icon.BACK);
        back.setContentDescription("ফিরে যান");
        back.setOnClickListener(v -> finish());
        top.addView(back, new LinearLayout.LayoutParams(dp(52), dp(52)));
        title = text(16);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Icon lock = new Icon(this, Icon.LOCK);
        lock.setContentDescription("লক");
        lock.setOnClickListener(v -> setLocked(true));
        top.addView(lock, new LinearLayout.LayoutParams(dp(52), dp(52)));
        controls.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(8), dp(24), dp(8), dp(20));
        bottom.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xDD000000, 0x00000000}));

        LinearLayout times = new LinearLayout(this);
        times.setPadding(dp(16), 0, dp(16), 0);
        timeNow = text(13);
        timeLeft = text(13);
        timeLeft.setGravity(Gravity.END);
        times.addView(timeNow, new LinearLayout.LayoutParams(0, -2, 1));
        times.addView(timeLeft, new LinearLayout.LayoutParams(0, -2, 1));
        bottom.addView(times);

        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        styleSeekBar(seekBar);
        seekBar.setPadding(dp(16), dp(12), dp(16), dp(12));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                long duration = player.getDuration();
                if (fromUser && duration != C.TIME_UNSET) updateTime(duration * progress / 1000);
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                seeking = true;
                handler.removeCallbacks(hideControls);
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                long duration = player.getDuration();
                if (duration != C.TIME_UNSET) player.seekTo(duration * bar.getProgress() / 1000);
                seeking = false;
                showControls();
            }
        });
        bottom.addView(seekBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout row = new LinearLayout(this);
        button(row, Icon.ROTATE, "স্ক্রিন ঘোরান", v -> rotate());
        playIcon = button(row, Icon.PLAY, "চালান বা থামান", v -> togglePlay());
        button(row, Icon.ASPECT, "ফিট বা জুম", v -> changeResize());
        button(row, Icon.MORE, "আরো", v -> showMenu());
        bottom.addView(row);
        controls.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        root.addView(controls, new FrameLayout.LayoutParams(-1, -1));

        hint = text(18);
        hint.setBackground(pill(0xBB000000));
        hint.setPadding(dp(20), dp(12), dp(20), dp(12));
        hint.setGravity(Gravity.CENTER);
        hint.setVisibility(View.GONE);
        root.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        unlockButton = new Icon(this, Icon.LOCK);
        unlockButton.setContentDescription("আনলক");
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0x99000000);
        unlockButton.setBackground(circle);
        unlockButton.setVisibility(View.GONE);
        unlockButton.setOnClickListener(v -> setLocked(false));
        FrameLayout.LayoutParams unlockParams =
                new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.END);
        unlockParams.topMargin = dp(32);
        unlockParams.rightMargin = dp(32);
        root.addView(unlockButton, unlockParams);

        setContentView(root);
    }

    private void styleSeekBar(SeekBar bar) {
        GradientDrawable track = line(0x55FFFFFF);
        ClipDrawable buffered = new ClipDrawable(line(0x00FFFFFF), Gravity.START, ClipDrawable.HORIZONTAL);
        ClipDrawable played = new ClipDrawable(line(ACCENT), Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new android.graphics.drawable.Drawable[]{track, buffered, played});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.secondaryProgress);
        layers.setId(2, android.R.id.progress);
        for (int i = 0; i < 3; i++) {
            layers.setLayerHeight(i, dp(3));
            layers.setLayerGravity(i, Gravity.CENTER_VERTICAL | Gravity.FILL_HORIZONTAL);
        }
        bar.setProgressDrawable(layers);

        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(ACCENT);
        thumb.setSize(dp(14), dp(14));
        bar.setThumb(thumb);
        bar.setThumbOffset(dp(7));
        bar.setSplitTrack(false);
        bar.setBackground(null);
    }

    private GradientDrawable line(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(2));
        d.setSize(-1, dp(3));
        return d;
    }

    private void showControls() {
        if (locked) return;
        controls.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideControls);
        handler.postDelayed(hideControls, 4000);
    }

    private void showHint(String message) {
        hint.setText(message);
        hint.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideHint);
        handler.postDelayed(hideHint, 900);
    }

    private void showUnlock() {
        unlockButton.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideUnlock);
        handler.postDelayed(hideUnlock, 3000);
    }

    private void setLocked(boolean value) {
        locked = value;
        if (value) {
            controls.setVisibility(View.GONE);
            showUnlock();
        } else {
            unlockButton.setVisibility(View.GONE);
            showControls();
        }
    }

    private void updateTime(long pos) {
        long duration = player.getDuration();
        timeNow.setText(format(pos));
        if (duration == C.TIME_UNSET || duration <= 0) {
            timeLeft.setText("");
            return;
        }
        timeLeft.setText("-" + format(Math.max(0, duration - pos)) + " / " + format(duration));
        if (!seeking) seekBar.setProgress((int) (pos * 1000 / duration));
    }

    private static String format(long ms) {
        long s = ms / 1000, h = s / 3600, m = s % 3600 / 60;
        s %= 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, s)
                : String.format(Locale.US, "%d:%02d", m, s);
    }

    /* ---------- Basic actions ---------- */
    private void togglePlay() {
        if (player.getPlaybackState() == Player.STATE_ENDED) {
            player.seekTo(0);
            player.play();
        } else if (player.getPlaybackState() == Player.STATE_IDLE) {
            player.prepare();
            player.play();
        } else if (player.getPlayWhenReady()) {
            player.pause();
        } else {
            player.play();
        }
    }

    private long clamp(long pos) {
        long duration = player.getDuration();
        if (duration != C.TIME_UNSET) pos = Math.min(pos, duration);
        return Math.max(0, pos);
    }

    private void skip(long ms) {
        player.seekTo(clamp(player.getCurrentPosition() + ms));
        showHint(ms > 0 ? "+১০ সেকেন্ড" : "-১০ সেকেন্ড");
    }

    private void go(int step) {
        int next = player.getCurrentMediaItemIndex() + step;
        if (next < 0 || next >= ids.length) {
            showHint(step > 0 ? "এটাই শেষ ভিডিও" : "এটাই প্রথম ভিডিও");
            return;
        }
        saveCurrent();
        player.seekTo(next, resumePosition(next));
        if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
        player.play();
    }

    private void changeResize() {
        int[] modes = {AspectRatioFrameLayout.RESIZE_MODE_FIT,
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM, AspectRatioFrameLayout.RESIZE_MODE_FILL};
        String[] labels = {"ফিট", "জুম", "স্ট্রেচ"};
        resizeIndex = (resizeIndex + 1) % modes.length;
        playerView.setResizeMode(modes[resizeIndex]);
        showHint(labels[resizeIndex]);
    }

    private void rotate() {
        int[] modes = {ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT};
        String[] labels = {"অটো রোটেট", "ল্যান্ডস্কেপ", "পোর্ট্রেট"};
        rotateIndex = (rotateIndex + 1) % modes.length;
        setRequestedOrientation(modes[rotateIndex]);
        showHint(labels[rotateIndex]);
    }

    /* ---------- Gestures ---------- */
    private void setupGestures(View touch) {
        GestureDetector detector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                dragMode = 0;
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (locked) showUnlock();
                else if (controls.getVisibility() == View.VISIBLE) controls.setVisibility(View.GONE);
                else showControls();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (locked) return true;
                float x = e.getX() / touch.getWidth();
                if (x < 0.35f) skip(-10000);
                else if (x > 0.65f) skip(10000);
                else togglePlay();
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                if (locked || !player.isPlaying()) return;
                longPressed = true;
                normalSpeed = player.getPlaybackParameters().speed;
                player.setPlaybackSpeed(2f);
                showHint("2x স্পিড");
            }

            @Override
            public boolean onScroll(MotionEvent start, MotionEvent now, float dx, float dy) {
                if (locked || longPressed || start == null || now.getPointerCount() > 1) return true;
                float h = touch.getHeight(), w = touch.getWidth();
                if (start.getY() < h * 0.08f || start.getY() > h * 0.92f) return true;
                float moveX = now.getX() - start.getX();
                float moveY = start.getY() - now.getY();
                if (dragMode == 0) {
                    if (Math.abs(moveX) > Math.abs(moveY)) {
                        dragMode = 1;
                        dragStartPos = dragTarget = player.getCurrentPosition();
                    } else if (start.getX() < w / 2) {
                        dragMode = 2;
                        float b = getWindow().getAttributes().screenBrightness;
                        dragStartLevel = b < 0 ? 0.5f : b;
                    } else {
                        dragMode = 3;
                        dragStartLevel = (float) audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                                / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    }
                }
                if (dragMode == 1) {
                    dragTarget = clamp(dragStartPos + (long) (moveX / w * 120000));
                    long diff = dragTarget - dragStartPos;
                    showHint(format(dragTarget) + "  (" + (diff < 0 ? "-" : "+") + format(Math.abs(diff)) + ")");
                } else {
                    float level = Math.max(0f, Math.min(1f, dragStartLevel + moveY / (h * 0.7f)));
                    if (dragMode == 2) {
                        WindowManager.LayoutParams p = getWindow().getAttributes();
                        p.screenBrightness = Math.max(0.01f, level);
                        getWindow().setAttributes(p);
                        showHint("উজ্জ্বলতা " + Math.round(level * 100) + "%");
                    } else {
                        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(level * max), 0);
                        showHint("ভলিউম " + Math.round(level * 100) + "%");
                    }
                }
                return true;
            }
        });
        touch.setOnTouchListener((v, event) -> {
            detector.onTouchEvent(event);
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (longPressed) {
                    longPressed = false;
                    player.setPlaybackSpeed(normalSpeed);
                }
                if (dragMode == 1 && action == MotionEvent.ACTION_UP) player.seekTo(dragTarget);
                dragMode = 0;
            }
            return true;
        });
    }

    /* ---------- Menu ---------- */
    private void list(String heading, String[] items, int checked, Choice choice) {
        AlertDialog.Builder b = new AlertDialog.Builder(this, DIALOG).setTitle(heading);
        if (checked >= 0) {
            b.setSingleChoiceItems(items, checked, (d, i) -> {
                d.dismiss();
                choice.pick(i);
            });
        } else {
            b.setItems(items, (d, i) -> choice.pick(i));
        }
        b.show();
    }

    private interface Choice {
        void pick(int index);
    }

    private void showMenu() {
        String ab = abStart < 0 ? "A-B রিপিট: শুরু (A) ঠিক করুন"
                : abEnd < 0 ? "A-B রিপিট: শেষ (B) ঠিক করুন" : "A-B রিপিট বন্ধ করুন";
        String[] items = {"আগের ভিডিও", "পরের ভিডিও", "সাবটাইটেল", "অডিও ট্র্যাক", "স্ক্রিন লক",
                "স্লিপ টাইমার", "প্লেব্যাক স্পিড", "নির্দিষ্ট সময়ে যান", "ইকুয়ালাইজার",
                audioOnly ? "ভিডিও মোডে ফিরুন" : "অডিও হিসেবে চালান", "পপ-আপ প্লেয়ার",
                "রিপিট মোড", "বুকমার্ক", ab, "ভিডিওর তথ্য"};
        list("আরো অপশন", items, -1, i -> {
            switch (i) {
                case 0: go(-1); break;
                case 1: go(1); break;
                case 2: chooseTrack(C.TRACK_TYPE_TEXT, "সাবটাইটেল"); break;
                case 3: chooseTrack(C.TRACK_TYPE_AUDIO, "অডিও ট্র্যাক"); break;
                case 4: setLocked(true); break;
                case 5: sleepTimer(); break;
                case 6: speed(); break;
                case 7: jump(); break;
                case 8: equalizer(); break;
                case 9: toggleAudioOnly(); break;
                case 10: popup(); break;
                case 11: repeat(); break;
                case 12: bookmarks(); break;
                case 13: abRepeat(); break;
                default: info(); break;
            }
        });
    }

    private void sleepTimer() {
        int[] minutes = {0, 10, 20, 30, 45, 60, -1};
        String[] items = {"বন্ধ", "১০ মিনিট", "২০ মিনিট", "৩০ মিনিট", "৪৫ মিনিট", "৬০ মিনিট", "এই ভিডিও শেষে"};
        list("স্লিপ টাইমার", items, -1, i -> {
            handler.removeCallbacks(sleep);
            player.setPauseAtEndOfMediaItems(minutes[i] < 0);
            if (minutes[i] > 0) handler.postDelayed(sleep, minutes[i] * 60000L);
            showHint("স্লিপ টাইমার: " + items[i]);
        });
    }

    private void speed() {
        float[] values = {0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f};
        String[] items = new String[values.length];
        int checked = 3;
        for (int i = 0; i < values.length; i++) {
            items[i] = values[i] + "x";
            if (values[i] == player.getPlaybackParameters().speed) checked = i;
        }
        list("প্লেব্যাক স্পিড", items, checked, i -> player.setPlaybackSpeed(values[i]));
    }

    private void jump() {
        EditText input = new EditText(this);
        input.setHint("ঘণ্টা:মিনিট:সেকেন্ড, যেমন 1:05:30");
        input.setInputType(android.text.InputType.TYPE_CLASS_DATETIME
                | android.text.InputType.TYPE_DATETIME_VARIATION_TIME);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(Color.GRAY);
        new AlertDialog.Builder(this, DIALOG)
                .setTitle("নির্দিষ্ট সময়ে যান")
                .setView(input)
                .setPositiveButton("যান", (d, w) -> {
                    try {
                        long seconds = 0;
                        for (String part : input.getText().toString().trim().split(":")) {
                            seconds = seconds * 60 + Long.parseLong(part);
                        }
                        player.seekTo(clamp(seconds * 1000));
                    } catch (NumberFormatException e) {
                        showHint("সময় সঠিক নয়");
                    }
                })
                .setNegativeButton("বাতিল", null)
                .show();
    }

    private void equalizer() {
        try {
            if (equalizer == null) equalizer = new Equalizer(0, player.getAudioSessionId());
            int count = equalizer.getNumberOfPresets();
            String[] items = new String[count + 1];
            items[0] = "বন্ধ";
            for (int i = 0; i < count; i++) items[i + 1] = equalizer.getPresetName((short) i);
            int checked = equalizer.getEnabled() ? equalizer.getCurrentPreset() + 1 : 0;
            list("ইকুয়ালাইজার", items, Math.max(0, checked), i -> {
                try {
                    if (i > 0) equalizer.usePreset((short) (i - 1));
                    equalizer.setEnabled(i > 0);
                } catch (RuntimeException e) {
                    showHint("ইকুয়ালাইজার চালু করা যায়নি");
                }
            });
        } catch (RuntimeException e) {
            showHint("এই ফোনে ইকুয়ালাইজার নেই");
        }
    }

    private void toggleAudioOnly() {
        audioOnly = !audioOnly;
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, audioOnly)
                .build());
        audioLabel.setVisibility(audioOnly ? View.VISIBLE : View.GONE);
    }

    private void popup() {
        if (Build.VERSION.SDK_INT < 26
                || !getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            showHint("এই ফোনে পপ-আপ প্লেয়ার নেই");
            return;
        }
        VideoSize size = player.getVideoSize();
        Rational ratio = new Rational(16, 9);
        if (size.width > 0 && size.height > 0) {
            float r = (float) size.width / size.height;
            if (r > 0.42f && r < 2.38f) ratio = new Rational(size.width, size.height);
        }
        try {
            controls.setVisibility(View.GONE);
            enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(ratio).build());
        } catch (RuntimeException e) {
            showHint("ফোনের সেটিংসে Picture-in-picture অনুমতি দিন");
        }
    }

    private void repeat() {
        int[] modes = {Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ONE, Player.REPEAT_MODE_ALL};
        String[] items = {"রিপিট বন্ধ", "এই ভিডিও বারবার", "ফোল্ডারের সব ভিডিও বারবার"};
        int checked = 0;
        for (int i = 0; i < modes.length; i++) if (modes[i] == player.getRepeatMode()) checked = i;
        list("রিপিট মোড", items, checked, i -> player.setRepeatMode(modes[i]));
    }

    private void bookmarks() {
        String key = "b_" + ids[player.getCurrentMediaItemIndex()];
        List<Long> marks = new ArrayList<>();
        for (String s : prefs.getString(key, "").split(",")) {
            if (!s.isEmpty()) marks.add(Long.parseLong(s));
        }
        String[] items = new String[marks.size() + (marks.isEmpty() ? 1 : 2)];
        items[0] = "+ এই সময় সেভ করুন (" + format(player.getCurrentPosition()) + ")";
        for (int i = 0; i < marks.size(); i++) items[i + 1] = "▶ " + format(marks.get(i));
        if (!marks.isEmpty()) items[items.length - 1] = "সব বুকমার্ক মুছুন";
        list("বুকমার্ক", items, -1, i -> {
            if (i == 0) {
                marks.add(player.getCurrentPosition());
                Collections.sort(marks);
                prefs.edit().putString(key, TextUtils.join(",", marks)).apply();
                showHint("বুকমার্ক সেভ হয়েছে");
            } else if (i <= marks.size()) {
                player.seekTo(marks.get(i - 1));
            } else {
                prefs.edit().remove(key).apply();
            }
        });
    }

    private void abRepeat() {
        long pos = player.getCurrentPosition();
        if (abStart < 0) {
            abStart = pos;
            showHint("A: " + format(pos));
        } else if (abEnd < 0) {
            if (pos <= abStart + 500) {
                showHint("B অবশ্যই A-এর পরে হতে হবে");
                return;
            }
            abEnd = pos;
            player.seekTo(abStart);
            showHint("A-B রিপিট চালু");
        } else {
            abStart = abEnd = -1;
            showHint("A-B রিপিট বন্ধ");
        }
    }

    private void info() {
        int index = player.getCurrentMediaItemIndex();
        VideoSize size = player.getVideoSize();
        Format video = player.getVideoFormat();
        Format sound = player.getAudioFormat();
        StringBuilder s = new StringBuilder(names[index]);
        if (sizes != null) {
            s.append("\n\nসাইজ: ").append(String.format(Locale.US, "%.1f MB", sizes[index] / 1048576.0));
        }
        if (player.getDuration() != C.TIME_UNSET) s.append("\nদৈর্ঘ্য: ").append(format(player.getDuration()));
        if (size.width > 0) s.append("\nরেজোলিউশন: ").append(size.width).append(" × ").append(size.height);
        if (video != null) s.append("\nভিডিও কোডেক: ").append(video.sampleMimeType);
        if (sound != null) {
            s.append("\nঅডিও কোডেক: ").append(sound.sampleMimeType);
            if (sound.channelCount > 0) s.append("\nঅডিও চ্যানেল: ").append(sound.channelCount);
        }
        new AlertDialog.Builder(this, DIALOG).setTitle("ভিডিওর তথ্য").setMessage(s)
                .setPositiveButton("ঠিক আছে", null).show();
    }

    private void chooseTrack(int type, String heading) {
        List<String> labels = new ArrayList<>();
        List<TrackSelectionOverride> choices = new ArrayList<>();
        labels.add("বন্ধ");
        choices.add(null);
        int checked = 0;
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != type) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i)) continue;
                Format f = group.getTrackFormat(i);
                String label = "ট্র্যাক " + labels.size();
                if (f.language != null && !"und".equals(f.language)) {
                    label += " • " + new Locale(f.language).getDisplayLanguage();
                }
                if (f.label != null) label += " • " + f.label;
                if (group.isTrackSelected(i)) checked = labels.size();
                labels.add(label);
                choices.add(new TrackSelectionOverride(group.getMediaTrackGroup(), i));
            }
        }
        if (labels.size() == 1) {
            showHint(type == C.TRACK_TYPE_TEXT ? "এই ভিডিওতে সাবটাইটেল নেই" : "চালানোর মতো অডিও ট্র্যাক নেই");
            return;
        }
        list(heading, labels.toArray(new String[0]), checked, i -> {
            TrackSelectionOverride pick = choices.get(i);
            androidx.media3.common.TrackSelectionParameters.Builder b =
                    player.getTrackSelectionParameters().buildUpon()
                            .setTrackTypeDisabled(type, pick == null);
            if (pick != null) b.setOverrideForType(pick);
            player.setTrackSelectionParameters(b.build());
        });
    }

    /* ---------- Icons (drawn on a 24x24 grid) ---------- */
    private static class Icon extends View {
        static final int BACK = 0, PLAY = 1, PAUSE = 2, PREVIOUS = 3, NEXT = 4, REWIND = 5,
                FORWARD = 6, SUBTITLE = 7, AUDIO = 8, ROTATE = 9, ASPECT = 10, MORE = 11, LOCK = 12;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int type;

        Icon(Context context, int type) {
            super(context);
            this.type = type;
            setClickable(true);
        }

        void setType(int value) {
            type = value;
            invalidate();
        }

        private void line(Canvas c, float... p) {
            paint.setStyle(Paint.Style.STROKE);
            Path path = new Path();
            path.moveTo(p[0], p[1]);
            for (int i = 2; i < p.length; i += 2) path.lineTo(p[i], p[i + 1]);
            c.drawPath(path, paint);
        }

        private void solid(Canvas c, float... p) {
            paint.setStyle(Paint.Style.FILL);
            Path path = new Path();
            path.moveTo(p[0], p[1]);
            for (int i = 2; i < p.length; i += 2) path.lineTo(p[i], p[i + 1]);
            path.close();
            c.drawPath(path, paint);
        }

        @Override
        protected void onDraw(Canvas c) {
            float density = getResources().getDisplayMetrics().density;
            float scale = (type == PLAY || type == PAUSE ? 36 : 26) * density / 24f;
            c.translate(getWidth() / 2f - 12 * scale, getHeight() / 2f - 12 * scale);
            c.scale(scale, scale);
            paint.setColor(Color.WHITE);
            paint.setStrokeWidth(2);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            switch (type) {
                case BACK:
                    line(c, 20, 12, 4, 12);
                    line(c, 11, 5, 4, 12, 11, 19);
                    break;
                case PLAY:
                    solid(c, 7, 4, 20, 12, 7, 20);
                    break;
                case PAUSE:
                    solid(c, 6, 4, 10, 4, 10, 20, 6, 20);
                    solid(c, 14, 4, 18, 4, 18, 20, 14, 20);
                    break;
                case PREVIOUS:
                    solid(c, 19, 5, 9, 12, 19, 19);
                    line(c, 6, 5, 6, 19);
                    break;
                case NEXT:
                    solid(c, 5, 5, 15, 12, 5, 19);
                    line(c, 18, 5, 18, 19);
                    break;
                case REWIND:
                    solid(c, 12, 6, 3, 12, 12, 18);
                    solid(c, 21, 6, 12, 12, 21, 18);
                    break;
                case FORWARD:
                    solid(c, 3, 6, 12, 12, 3, 18);
                    solid(c, 12, 6, 21, 12, 12, 18);
                    break;
                case SUBTITLE:
                    line(c, 3, 5, 21, 5, 21, 19, 3, 19, 3, 5);
                    line(c, 7, 12, 10, 12);
                    line(c, 14, 12, 17, 12);
                    line(c, 7, 15.5f, 14, 15.5f);
                    break;
                case AUDIO:
                    line(c, 10, 18, 10, 5, 18, 4, 18, 8, 10, 9);
                    paint.setStyle(Paint.Style.FILL);
                    c.drawCircle(7, 18, 3, paint);
                    break;
                case ROTATE:
                    line(c, 12, 3, 21, 12, 12, 21, 3, 12, 12, 3);
                    line(c, 17, 3, 21, 3, 21, 7);
                    line(c, 3, 17, 3, 21, 7, 21);
                    break;
                case ASPECT:
                    line(c, 3, 5, 21, 5, 21, 19, 3, 19, 3, 5);
                    line(c, 7, 12, 7, 9, 10, 9);
                    line(c, 17, 12, 17, 15, 14, 15);
                    break;
                case MORE:
                    paint.setStyle(Paint.Style.FILL);
                    c.drawCircle(5, 12, 2, paint);
                    c.drawCircle(12, 12, 2, paint);
                    c.drawCircle(19, 12, 2, paint);
                    break;
                default:
                    line(c, 5, 11, 19, 11, 19, 21, 5, 21, 5, 11);
                    line(c, 8, 11, 8, 6, 10, 3.5f, 14, 3.5f, 16, 6, 16, 11);
                    break;
            }
        }
    }
}
