package com.nemesis.numen;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The Numen screen on the head unit: the phones, the features card, pairing (the QR for Numen to scan), and the
 * daemon's log. Every position is in design pixels on a 1920 x 720 screen and scaled to the real one. It talks only to
 * numen.ctl. With intent extra preview=<screen> it shows fake data and never touches the socket. Screens: home,
 * home-empty, home-off, remove-confirm, pair, paired, log, error-park, error-full, error-paused, and welcome (the
 * intro over home; other previews skip it).
 */
public final class MainActivity extends Activity {
    static final int DESIGN_W = 1920, DESIGN_H = 720;
    static final long PAIR_MS = 120000, PAUSE_MS = 600000, POLL_MS = 2000, PAIR_GRACE_MS = 3000;
    static final int ROWS_Y = 244, ROW_H = 104, ROW_GAP = 10;

    // Numen's Midnight palette (ui tokens in myIONIQ/Design/Palettes.swift), and the climate / cooling accents
    static final int CANVAS = 0xFF0A0A0F, SURFACE = 0xFF1C1C22, SUNKEN = 0xFF08080C, SEPARATOR = 0xFF2C2C29,
            WHITE = 0xFFFFFFFF, SECONDARY = 0xFF8E8E93, ACCENT = 0xFFE8E4DA, POSITIVE = 0xFF56C07A,
            WARNING = 0xFFE0AA4C, WARNING_WASH = 0xFF3A2D17, CRITICAL = 0xFFE0655A, CRITICAL_WASH = 0xFF3A201E,
            CLIMATE = 0xFFE08A4C, CLIMATE_WASH = 0xFF2B211A, POSITIVE_WASH = 0xFF16301F, SCRIM = 0xB3000000;
    /** home: phones on the left (PHONES_W), features as tiles on the right, two to a row, the last across both */
    static final int PHONES_W = 640, FEAT_X = 64 + PHONES_W + 32, FEAT_W = 1856 - FEAT_X, FEAT_GAP = 16;
    /** the status groups under Features after Preconditioning, in the daemon's FEATURES names, and their titles */
    static final String[] FEAT_GROUPS = {"soc", "charging", "body"};
    static final String[] FEAT_TITLES = {"Battery Level", "Charging Status", "Doors and Trunk"};

    static final int KIND_OTHER = 0, KIND_PARK = 1, KIND_FULL = 2, KIND_PAUSED = 3;
    /** the welcome: the icon and wordmark come in, hold, then the home screen crossfades in under them */
    static final long WELCOME_IN_MS = 600, WELCOME_HOLD_MS = 700, WELCOME_OUT_MS = 400;

    private float scale = 1f;
    private String preview;
    private String screen = "home";
    private FrameLayout root;
    /** the welcome over the screen, outside root so render() never touches it; null once it is gone */
    private FrameLayout welcome;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // what the daemon last said
    private final List<Phone> phones = new ArrayList<Phone>();
    private boolean answered = true;
    /** true after the first phone list from the daemon: until then nothing counts as a new phone */
    private boolean listLoaded;
    private String cond = "STATE off - -1";
    /** the car's name from the daemon (CAR); "IONIQ 6" in the previews */
    private String carName = "Your car";
    private volatile boolean carAsked;
    private String sig = "";
    // FEATURES: when the warming state last changed; when each group last went to a phone (0: never) and with a value
    private long condAt;
    private final long[] featAt = new long[FEAT_GROUPS.length];
    private final boolean[] featHas = new boolean[FEAT_GROUPS.length];
    // WALKAWAY: on or off, what it is doing, and when it last locked (0: not this power cycle)
    private boolean walkOn;
    private String walkState = "off";
    private long walkLockAt;

    // the remove confirmation, the errors, and the pairing in progress
    private Phone pendingRemove;
    private String error, errorBody;
    private int errorKind = KIND_OTHER;
    private long pausedUntil;
    private TextView errorTitle;
    private String qr;
    private long pairStarted;
    private boolean pairingOpen;
    private String pairedName;
    private TextView countdown;
    private Ring ring;
    private String logText = "";
    private ScrollView logScroll;

    static final class Phone {
        final String id, name;
        final long lastSeen;
        final boolean connected;

        Phone(String id, String name, long lastSeen, boolean connected) {
            this.id = id;
            this.name = name;
            this.lastSeen = lastSeen;
            this.connected = connected;
        }
    }

    /** the pairing countdown: a ring that drains as the time runs out */
    static final class Ring extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private final float stroke;
        private float frac = 1f;

        Ring(Context c, float stroke) {
            super(c);
            this.stroke = stroke;
        }

        void setFraction(float f) {
            frac = Math.max(0f, Math.min(1f, f));
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            oval.set(stroke / 2, stroke / 2, w - stroke / 2, h - stroke / 2);
        }

        @Override
        protected void onDraw(Canvas c) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            paint.setColor(SEPARATOR);
            c.drawOval(oval, paint);
            if (frac > 0f) {
                paint.setColor(ACCENT);
                paint.setStrokeCap(Paint.Cap.ROUND);
                c.drawArc(oval, -90, 360f * frac, false, paint);
            }
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // the whole panel, nav bar included: the layout is 1920 x 720 design pixels, scaled to it
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        scale = Math.min(dm.widthPixels / (float) DESIGN_W, dm.heightPixels / (float) DESIGN_H);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        FrameLayout top = new FrameLayout(this);
        top.setBackgroundColor(CANVAS);
        root = new FrameLayout(this);
        top.addView(root, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(top);
        preview = getIntent().getStringExtra("preview");
        if (preview != null) {
            carName = "IONIQ 6";
            usePreview(preview);
        } else {
            ui.post(poll);
        }
        ui.post(tick);
        render();
        // a fresh launch only: not a restore, and not a preview other than welcome
        if (state == null && (preview == null || preview.equals("welcome"))) showWelcome(top);
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(poll);
        ui.removeCallbacks(tick);
        ui.removeCallbacks(welcomeOut);
        super.onDestroy();
    }

    /** fake data for the emulator: the screen named in the extra */
    private void usePreview(String name) {
        long now = System.currentTimeMillis();
        phones.add(new Phone("preview-1", "Jacob's iPhone", now, true));
        phones.add(new Phone("preview-2", "Sam's iPhone", now - 2 * 3600000L, false));
        cond = "STATE active numen 540";
        condAt = now - 2000;
        featAt[0] = now - 60000;
        featHas[0] = true;
        featAt[1] = now - 20 * 60000;
        featHas[1] = true;
        featAt[2] = now - 30000;
        featHas[2] = true;
        if (name.equals("home-empty")) {
            phones.clear();
            cond = "STATE off - -1";
            condAt = now - 50 * 60000;
            for (int i = 0; i < featAt.length; i++) featAt[i] = 0;
        } else if (name.equals("home-off")) {
            cond = "STATE off - -1";
            condAt = now - 50 * 60000;
            for (int i = 0; i < featAt.length; i++) featAt[i] = now - 4 * 60000L;
            phones.set(0, new Phone("preview-1", "Jacob's iPhone", now - 4 * 60000L, false));
        } else if (name.equals("remove-confirm")) {
            pendingRemove = phones.get(0);
        } else if (name.equals("pair")) {
            qr = "numen://pair?v=1&car=AQIDBAUGBwgJCgsMDQ4PEA&p=AAAAAAAAAAA&s=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&name=IONIQ%206";
            pairStarted = now;
            pairingOpen = true;
            screen = "pair";
        } else if (name.equals("paired")) {
            screen = "paired";
            pairedName = "Jacob's iPhone";
        } else if (name.equals("log")) {
            screen = "log";
            logText = fakeLog();
        } else if (name.equals("error-park")) {
            error = "Shift to P to pair a phone";
            errorKind = KIND_PARK;
        } else if (name.equals("error-full")) {
            phones.add(new Phone("preview-3", "Alex's iPhone", now - 86400000L, false));
            phones.add(new Phone("preview-4", "Taylor's iPhone", now - 3 * 86400000L, false));
            error = "This car has 4 phones. Remove one first.";
            errorKind = KIND_FULL;
        } else if (name.equals("error-paused")) {
            error = "Pairing paused";
            errorKind = KIND_PAUSED;
            errorBody = "Five pairings failed in a row.";
            pausedUntil = now + (9 * 60 + 42) * 1000L;
        }
    }

    private String fakeLog() {
        StringBuilder sb = new StringBuilder();
        String[] lines = {
                "12:00:01.102 I setup: package 1.8.0, model CEEV, can 250818, car IONIQ 6",
                "12:00:01.105 I setup: uid 1000",
                "12:00:01.210 I setup: wlan0 present",
                "12:00:01.214 I setup: arp wlan0 192.168.43.7 flags 0x2",
                "12:00:01.260 I setup: warming STATE off - -1",
                "12:00:01.301 I setup: car ready EV_RDY=44: raw 1",
                "12:00:01.302 I setup: car setting EV_BATTERYCONDITIONING=94: raw 2",
                "12:00:01.303 I setup: car indicator getBattCondIndSta: raw 0",
                "12:00:01.304 W setup: car gear: not found (no call known yet)",
                "12:00:04.010 I discovery: address found: 192.168.43.7",
                "12:00:04.020 I link: connect 192.168.43.7: ok",
                "12:00:04.031 I link: hello to 192.168.43.7, pairing closed",
                "12:00:04.080 I link: auth ok: stored phone Jacob's iPhone (q3Xa9b)",
                "12:00:04.090 I link: connected: Jacob's iPhone (q3Xa9b)",
                "12:00:04.200 I link: subscribed: 7 groups, every 1000 ms",
                "12:00:06.500 I cond: REQ now q3Xa9b: 38 km, 20 min, lease 600 s: OK",
                "12:02:06.610 E cond: REL q3Xa9b (lease ran out): OK"};
        for (String l : lines) sb.append(l).append('\n');
        return sb.toString();
    }

    // ---- daemon --------------------------------------------------------------------------------------------------

    /** every two seconds while the screen is open: the phones, the conditioning and whether pairing is open */
    private final Runnable poll = new Runnable() {
        public void run() {
            new Thread("numen-ui-fetch") {
                public void run() {
                    fetch();
                }
            }.start();
            ui.postDelayed(poll, POLL_MS);
        }
    };

    /** once a second: the pairing countdown and ring, the pause countdown, and the ends of both */
    private final Runnable tick = new Runnable() {
        public void run() {
            if (screen.equals("pair")) {
                long left = pairLeft();
                if (left <= 0 && preview == null) {
                    screen = "home";
                    qr = null;
                    render();
                } else {
                    if (countdown != null) countdown.setText(clock(left));
                    if (ring != null) ring.setFraction(left / (float) PAIR_MS);
                }
            }
            if (errorTitle != null) {
                long left = pausedLeft();
                if (left <= 0) {
                    dismissError();
                } else {
                    errorTitle.setText("Pairing paused. Try again in " + clock(left));
                }
            }
            ui.postDelayed(tick, 1000);
        }
    };

    private void fetch() {
        boolean ok = true;
        final List<Phone> got = new ArrayList<Phone>();
        String c = cond;
        boolean open = false;
        final long[] at = new long[FEAT_GROUPS.length + 1];
        final String[] walk = {null};
        final String[] gotCar = {null};
        final boolean[] has = new boolean[FEAT_GROUPS.length];
        try {
            JSONArray arr = new JSONObject(CtlClient.ask("PHONES")).getJSONArray("phones");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject p = arr.getJSONObject(i);
                got.add(new Phone(p.getString("id"), p.getString("name"), p.getLong("lastSeen"), p.getBoolean("connected")));
            }
            c = CtlClient.ask("COND");
            open = CtlClient.ask("STATE").contains("pairing=open");
        } catch (Exception e) {
            ok = false;
        }
        // on its own: a daemon without FEATURES leaves the times blank (at 0), not the whole screen
        if (ok) {
            try {
                JSONObject feats = new JSONObject(CtlClient.ask("FEATURES"));
                at[0] = feats.getJSONObject("condition").getLong("at");
                for (int i = 0; i < FEAT_GROUPS.length; i++) {
                    JSONObject g = feats.getJSONObject(FEAT_GROUPS[i]);
                    at[i + 1] = g.getLong("at");
                    has[i] = g.getBoolean("has");
                }
            } catch (Exception e) {
                java.util.Arrays.fill(at, 0);
                java.util.Arrays.fill(has, false);
            }
            if (!carAsked) {
                // once: an unknown model stays "Your car"; a failure here doesn't mark the daemon as not answering
                try {
                    String car = CtlClient.ask("CAR");
                    if (car.startsWith("CAR ")) gotCar[0] = car.substring(4).trim();
                    carAsked = true;
                } catch (Exception e) {
                    gotCar[0] = null;
                }
            }
            try {
                String w = CtlClient.ask("WALKAWAY");
                if (w.startsWith("WALKAWAY ")) walk[0] = w;
            } catch (Exception e) {
                walk[0] = null;
            }
        }
        final boolean answering = ok, pairing = open;
        final String condNow = c;
        ui.post(new Runnable() {
            public void run() {
                answered = answering;
                if (answering) {
                    Set<String> before = new HashSet<String>();
                    for (Phone p : phones) before.add(p.id);
                    String added = null;
                    if (listLoaded) for (Phone p : got) if (!before.contains(p.id)) added = p.name;
                    listLoaded = true;
                    phones.clear();
                    phones.addAll(got);
                    if (pendingRemove != null) {
                        boolean still = false;
                        for (Phone p : got) if (p.id.equals(pendingRemove.id)) still = true;
                        if (!still) pendingRemove = null;
                    }
                    cond = condNow;
                    condAt = at[0];
                    for (int i = 0; i < FEAT_GROUPS.length; i++) {
                        featAt[i] = at[i + 1];
                        featHas[i] = has[i];
                    }
                    if (walk[0] != null) parseWalk(walk[0]);
                    if (gotCar[0] != null && !gotCar[0].isEmpty()) carName = gotCar[0];
                    pairingOpen = pairing;
                    if (added != null && screen.equals("pair")) {
                        pairedName = added;
                        screen = "paired";
                        qr = null;
                    } else if (screen.equals("pair") && !pairingOpen && pairLeft() < PAIR_MS - PAIR_GRACE_MS) {
                        screen = "home";
                        qr = null;
                    }
                }
                renderIfChanged();
            }
        });
    }

    private void renderIfChanged() {
        if (screen.equals("log")) return; // the log is redrawn only by Refresh, so its scroll position stays
        StringBuilder s = new StringBuilder(screen).append('|').append(answered).append('|').append(cond).append('|');
        for (Phone p : phones) s.append(p.id).append(p.name).append(p.lastSeen / 60000).append(p.connected).append(';');
        s.append(error).append('|').append(errorKind).append('|').append(qr != null).append('|');
        s.append(pendingRemove == null ? "" : pendingRemove.id).append('|').append(pairedName).append('|');
        for (Feature f : features()) s.append(f.state).append(f.when).append(';');
        if (!s.toString().equals(sig)) {
            sig = s.toString();
            render();
        }
    }

    /** a control command on a background thread; the reply goes to done on the UI thread */
    private void ask(final String line, final Runnable[] done, final String[] reply) {
        new Thread("numen-ui-ctl") {
            public void run() {
                String r;
                try {
                    r = CtlClient.ask(line);
                } catch (Exception e) {
                    r = "ERR unreachable";
                }
                reply[0] = r;
                ui.post(done[0]);
            }
        }.start();
    }

    // ---- actions -------------------------------------------------------------------------------------------------

    private void pairNew() {
        if (preview != null) {
            screen = "pair";
            render();
            return;
        }
        final String[] reply = new String[1];
        final Runnable[] done = new Runnable[1];
        done[0] = new Runnable() {
            public void run() {
                if (reply[0].startsWith("numen://")) {
                    qr = reply[0];
                    pairStarted = System.currentTimeMillis();
                    pairingOpen = true;
                    error = null;
                    screen = "pair";
                } else {
                    showError(reply[0]);
                }
                render();
            }
        };
        ask("PAIR_OPEN", done, reply);
    }

    private void showError(String reply) {
        if (reply.equals("ERR not_park")) {
            error = "Shift to P to pair a phone";
            errorKind = KIND_PARK;
            errorBody = null;
        } else if (reply.equals("ERR full")) {
            error = "This car has 4 phones. Remove one first.";
            errorKind = KIND_FULL;
            errorBody = null;
        } else if (reply.equals("ERR paused")) {
            error = "Pairing paused";
            errorKind = KIND_PAUSED;
            errorBody = "Five pairings failed in a row.";
            pausedUntil = System.currentTimeMillis() + PAUSE_MS;
        } else {
            error = "Numen couldn't open pairing";
            errorKind = KIND_OTHER;
            errorBody = null;
        }
        screen = "home";
    }

    private void dismissError() {
        error = null;
        errorBody = null;
        errorKind = KIND_OTHER;
        errorTitle = null;
        render();
    }

    private void cancelPair() {
        if (preview != null) {
            screen = "home";
            render();
            return;
        }
        final String[] reply = new String[1];
        final Runnable[] done = new Runnable[1];
        done[0] = new Runnable() {
            public void run() {
                qr = null;
                pairingOpen = false;
                screen = "home";
                render();
            }
        };
        ask("PAIR_CANCEL", done, reply);
    }

    private void remove(final Phone p) {
        if (preview != null) {
            phones.remove(p);
            render();
            return;
        }
        final String[] reply = new String[1];
        final Runnable[] done = new Runnable[1];
        done[0] = new Runnable() {
            public void run() {
                new Thread("numen-ui-fetch") {
                    public void run() {
                        fetch();
                    }
                }.start();
            }
        };
        ask("REMOVE " + p.id, done, reply);
    }

    private void openLog() {
        screen = "log";
        if (preview != null) {
            render();
            return;
        }
        refreshLog();
    }

    private void refreshLog() {
        final String[] reply = new String[1];
        final Runnable[] done = new Runnable[1];
        done[0] = new Runnable() {
            public void run() {
                logText = reply[0].startsWith("ERR") ? "Numen didn't answer: " + reply[0] : reply[0];
                render();
            }
        };
        ask("LOG 200", done, reply);
    }

    // ---- drawing -------------------------------------------------------------------------------------------------

    private void render() {
        root.removeAllViews();
        countdown = null;
        ring = null;
        errorTitle = null;
        logScroll = null;
        if (screen.equals("pair")) renderPair();
        else if (screen.equals("paired")) renderPaired();
        else if (screen.equals("log")) renderLog();
        else renderHome();
        if (pendingRemove != null) renderRemove();
        else if (error != null) renderError();
    }

    private int d(int v) {
        return Math.round(v * scale);
    }

    private void place(View v, int x, int y, int w, int h) {
        placeIn(root, v, x, y, w, h);
    }

    private void placeIn(FrameLayout parent, View v, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(d(w), d(h));
        lp.leftMargin = d(x);
        lp.topMargin = d(y);
        parent.addView(v, lp);
    }

    // ---- welcome -------------------------------------------------------------------------------------------------

    /** the intro: the Numen icon and wordmark fade and scale in on the canvas; a tap skips it */
    private void showWelcome(FrameLayout top) {
        welcome = new FrameLayout(this);
        welcome.setBackgroundColor(CANVAS);
        welcome.setClickable(true);   // the home screen underneath gets no taps while it shows
        welcome.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                endWelcome(150);
            }
        });
        top.addView(welcome, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        int iconS = 200, gap = 32, wordH = 96, y = (DESIGN_H - iconS - gap - wordH) / 2;
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.numen_icon);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        placeIn(welcome, icon, (DESIGN_W - iconS) / 2, y, iconS, iconS);
        TextView word = new TextView(this);
        word.setText("Numen");
        word.setTextSize(TypedValue.COMPLEX_UNIT_PX, d(72));
        word.setTextColor(ACCENT);
        word.setTypeface(Typeface.DEFAULT_BOLD);
        word.setIncludeFontPadding(false);
        word.setGravity(Gravity.CENTER);
        placeIn(welcome, word, 0, y + iconS + gap, DESIGN_W, wordH);

        DecelerateInterpolator ease = new DecelerateInterpolator(2f);
        icon.setAlpha(0f);
        icon.setScaleX(0.82f);
        icon.setScaleY(0.82f);
        icon.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(WELCOME_IN_MS).setInterpolator(ease);
        word.setAlpha(0f);
        word.setTranslationY(d(16));
        word.animate().alpha(1f).translationY(0f).setStartDelay(WELCOME_IN_MS / 3).setDuration(WELCOME_IN_MS)
                .setInterpolator(ease);
        root.setAlpha(0f);
        ui.postDelayed(welcomeOut, WELCOME_IN_MS + WELCOME_HOLD_MS);
    }

    private final Runnable welcomeOut = new Runnable() {
        public void run() {
            endWelcome(WELCOME_OUT_MS);
        }
    };

    /** the crossfade to the screen: the welcome fades out as root fades in, then the welcome is removed */
    private void endWelcome(long ms) {
        ui.removeCallbacks(welcomeOut);
        if (welcome == null) return;
        final FrameLayout w = welcome;
        welcome = null;
        w.setOnClickListener(null);
        w.setClickable(false);   // the screen takes taps again while the welcome fades
        // hardware layers for the fade: the head unit's GPU blends two textures instead of redrawing every view
        root.animate().alpha(1f).setDuration(ms).withLayer();
        w.animate().alpha(0f).setDuration(ms).withLayer().setListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                if (w.getParent() != null) ((ViewGroup) w.getParent()).removeView(w);
            }
        });
    }

    private GradientDrawable rounded(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private void box(int x, int y, int w, int h, int color, int radius) {
        View v = new View(this);
        v.setBackground(rounded(color, d(radius)));
        place(v, x, y, w, h);
    }

    /** the dimmed backdrop of a dialog: it takes the taps so nothing underneath gets them */
    private void scrim() {
        View v = new View(this);
        v.setBackgroundColor(SCRIM);
        v.setClickable(true);
        place(v, 0, 0, DESIGN_W, DESIGN_H);
    }

    /** a rounded outline (a circle when the radius is half the side): the phone and clock glyphs */
    private void outline(int x, int y, int w, int h, int color, int stroke, int radius) {
        View v = new View(this);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(d(radius));
        g.setStroke(d(stroke), color);
        v.setBackground(g);
        place(v, x, y, w, h);
    }

    private TextView text(String s, int size, int color, boolean bold, int x, int y, int w, int h) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, d(size));
        t.setTextColor(color);
        t.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        t.setIncludeFontPadding(false);
        t.setGravity(Gravity.CENTER_VERTICAL);
        place(t, x, y, w, h);
        return t;
    }

    private TextView textCenter(String s, int size, int color, boolean bold, int x, int y, int w, int h) {
        TextView t = text(s, size, color, bold, x, y, w, h);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    /** a pill-shaped button: its height is the radius; the whole pill is the touch target (80 px or more) */
    private TextView pill(String label, int x, int y, int w, int h, int bg, int fg, View.OnClickListener click) {
        TextView t = textCenter(label, 30, fg, true, x, y, w, h);
        t.setBackground(rounded(bg, d(h) / 2f));
        t.setOnClickListener(click);
        return t;
    }

    /** a status pill, not clickable */
    private void badge(String label, int x, int y, int w, int h, int fg, int bg) {
        TextView t = textCenter(label, 24, fg, true, x, y, w, h);
        t.setBackground(rounded(bg, d(h) / 2f));
    }

    private void renderHome() {
        text("Numen", 60, WHITE, true, 64, 36, 600, 80);
        Phone on = null;
        for (Phone p : phones) if (p.connected) on = p;
        String line;
        int dot;
        if (!answered) {
            line = carName + " · Numen isn't answering";
            dot = SECONDARY;
        } else if (on != null) {
            line = carName + " · " + on.name + " connected";
            dot = POSITIVE;
        } else {
            line = carName + " · No phone connected";
            dot = SECONDARY;
        }
        box(64, 134, 16, 16, dot, 8);
        text(line, 26, SECONDARY, false, 92, 122, 920, 40);
        // the header pills, right-aligned to the 64 px margin: Setup Log, Pair New Phone, Exit
        pill("Setup Log", 1044, 44, 240, 88, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                openLog();
            }
        });
        pill("Pair New Phone", 1304, 44, 372, 88, ACCENT, CANVAS, new View.OnClickListener() {
            public void onClick(View v) {
                pairNew();
            }
        });
        pill("Exit", 1696, 44, 160, 88, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });

        text("PHONES", 24, SECONDARY, true, 64, 196, 600, 36);
        if (phones.isEmpty()) {
            renderEmptyPhones();
        }
        for (int i = 0; i < phones.size() && i < 4; i++) {
            final Phone p = phones.get(i);
            int y = ROWS_Y + i * (ROW_H + ROW_GAP);
            box(64, y, PHONES_W, ROW_H, SURFACE, 24);
            box(88, y + 24, 56, 56, SUNKEN, 14);
            outline(105, y + 33, 22, 38, SECONDARY, 3, 6);
            text(p.name, 30, WHITE, true, 168, y + 14, PHONES_W - 104 - 176, 40);
            box(168, y + 66, 12, 12, p.connected ? POSITIVE : SECONDARY, 6);
            if (p.connected) text("Connected now", 24, POSITIVE, false, 188, y + 54, PHONES_W - 124 - 160, 36);
            else text("Last seen " + ago(p.lastSeen), 24, SECONDARY, false, 188, y + 54, PHONES_W - 124 - 160, 36);
            TextView remove = textCenter("Remove", 26, SECONDARY, false, 64 + PHONES_W - 168, y + 12, 152, 80);
            remove.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    pendingRemove = p;
                    render();
                }
            });
        }

        renderFeatures();
    }

    private void renderEmptyPhones() {
        box(64, ROWS_Y, PHONES_W, 446, SURFACE, 28);
        outline(64 + PHONES_W / 2 - 30, ROWS_Y + 64, 60, 96, SECONDARY, 5, 14);
        textCenter("No phones yet", 36, WHITE, true, 64, 420, PHONES_W, 50);
        textCenter("Pair Numen on your iPhone to start.", 26, SECONDARY, false, 64, 476, PHONES_W, 40);
        pill("Pair New Phone", 64 + (PHONES_W - 380) / 2, 560, 380, 88, ACCENT, CANVAS, new View.OnClickListener() {
            public void onClick(View v) {
                pairNew();
            }
        });
    }

    /** WALKAWAY on=0|1 state=<word> lastLock=<ms> */
    private void parseWalk(String line) {
        for (String kv : line.split(" ")) {
            if (kv.startsWith("on=")) walkOn = kv.equals("on=1");
            else if (kv.startsWith("state=")) walkState = kv.substring(6);
            else if (kv.startsWith("lastLock=")) {
                try {
                    walkLockAt = Long.parseLong(kv.substring(9));
                } catch (NumberFormatException e) {
                    walkLockAt = 0;
                }
            }
        }
    }

    /** turns walk-away lock on or off from its pill */
    private void toggleWalk() {
        if (preview != null) {
            walkOn = !walkOn;
            render();
            return;
        }
        final String[] reply = {null};
        final Runnable[] done = {null};
        done[0] = new Runnable() {
            public void run() {
                if (reply[0] != null && reply[0].startsWith("WALKAWAY ")) parseWalk(reply[0]);
                render();
            }
        };
        ask("WALKAWAY " + (walkOn ? "off" : "on"), done, reply);
    }

    /** the walk-away row's second line */
    private String walkWhen() {
        if (!walkOn) return "Locks the car when your phone leaves";
        if (walkState.equals("locking") || walkState.equals("locked")) {
            return walkLockAt > 0 ? "Locked " + ago(walkLockAt) : "Car is locked";
        }
        if (walkState.equals("armed")) return "Armed";
        if (walkState.equals("door_open")) return "Waiting for the doors to close";
        if (walkState.equals("lock_unknown")) return "Waiting for the lock state";
        if (walkState.equals("phone_lost_near")) return "Lost your phone nearby";
        if (walkState.equals("phone_near")) return "Your phone is near";
        if (walkState.equals("no_phone")) return "No phone seen yet";
        if (walkState.equals("driving")) return "Arms when the car is off";
        return "Arms after the next drive";
    }

    /** one row of the features card: its title, a state pill, and when it was last updated */
    static final class Feature {
        final String title, state, when;
        final int fg, bg;
        View.OnClickListener click;

        Feature(String title, String state, int fg, int bg, String when) {
            this.title = title;
            this.state = state;
            this.fg = fg;
            this.bg = bg;
            this.when = when;
        }
    }

    /**
     * The features card's rows: Preconditioning from the warming state, then the status groups the daemon sends to
     * a connected phone (On with a value, No data while the car reads nothing for it, Paused with no phone connected).
     */
    private List<Feature> features() {
        List<Feature> out = new ArrayList<Feature>();
        String[] c = parseCond();
        String state = c[0], label;
        int fg = SECONDARY, bg = SEPARATOR;
        if (state.equals("active")) {
            label = c[1].equals("numen") ? "Warming" : "Other source";
            fg = CLIMATE;
            bg = CLIMATE_WASH;
        } else if (state.equals("requested") || state.equals("waiting")) {
            label = "Requested";
        } else if (state.equals("timed_out")) {
            label = "Didn't start";
            fg = CRITICAL;
            bg = CRITICAL_WASH;
        } else if (state.equals("ended")) {
            label = "Stopped by car";
        } else if (state.equals("unknown")) {
            label = "Unknown";
        } else {
            label = "Off";
        }
        out.add(new Feature("Preconditioning", label, fg, bg, condAt > 0 ? "Updated " + ago(condAt) : "Not known yet"));
        boolean live = false;
        for (Phone p : phones) if (p.connected) live = true;
        for (int i = 0; i < FEAT_GROUPS.length; i++) {
            long at = featAt[i];
            if (!live) {
                out.add(new Feature(FEAT_TITLES[i], "Paused", SECONDARY, SEPARATOR,
                        at > 0 ? "Last sent " + ago(at) : "Not sent yet"));
            } else if (at == 0) {
                out.add(new Feature(FEAT_TITLES[i], "Not sent yet", SECONDARY, SEPARATOR, "Numen hasn't asked for it"));
            } else if (!featHas[i]) {
                out.add(new Feature(FEAT_TITLES[i], "No data", SECONDARY, SEPARATOR, "Updated " + ago(at)));
            } else {
                out.add(new Feature(FEAT_TITLES[i], "On", POSITIVE, POSITIVE_WASH, "Updated " + ago(at)));
            }
        }
        Feature walk = new Feature("Walk-Away Lock", walkOn ? "On" : "Off", walkOn ? POSITIVE : SECONDARY,
                walkOn ? POSITIVE_WASH : SEPARATOR, walkWhen());
        walk.click = new View.OnClickListener() {
            public void onClick(View v) {
                toggleWalk();
            }
        };
        out.add(walk);
        return out;
    }

    /** the features: a tile each, two to a row, the last (Walk-Away Lock) across the whole width */
    private void renderFeatures() {
        text("FEATURES", 24, SECONDARY, true, FEAT_X, 196, 500, 36);
        List<Feature> rows = features();
        int cols = 2, tileW = (FEAT_W - FEAT_GAP) / cols;
        int lines = (rows.size() + 1) / cols;
        int tileH = (446 - FEAT_GAP * (lines - 1)) / lines;
        for (int i = 0; i < rows.size(); i++) {
            Feature f = rows.get(i);
            boolean wide = i == rows.size() - 1 && rows.size() % cols == 1;
            int x = FEAT_X + (i % cols) * (tileW + FEAT_GAP), y = ROWS_Y + (i / cols) * (tileH + FEAT_GAP);
            int w = wide ? FEAT_W : tileW;
            box(x, y, w, tileH, SURFACE, 24);
            int pw = 48 + 14 * f.state.length();
            if (f.click != null) pw = Math.max(pw, 120);   // a tappable pill: wide enough to hit
            int tw = w - 64 - pw - 24;   // the title and the time stop short of the pill
            int top = y + (tileH - 78) / 2;
            text(f.title, 30, WHITE, true, x + 32, top, tw, 42);
            text(f.when, 22, SECONDARY, false, x + 32, top + 44, tw, 34);
            int py = y + (tileH - 56) / 2;
            if (f.click != null) {
                TextView p = pill(f.state, x + w - 32 - pw, py, pw, 56, f.bg, f.fg, f.click);
                p.setTextSize(TypedValue.COMPLEX_UNIT_PX, d(24));
            } else {
                badge(f.state, x + w - 32 - pw, py + 2, pw, 52, f.fg, f.bg);
            }
        }
    }

    private void renderPair() {
        box(120, 120, 488, 488, WHITE, 28);
        if (qr != null) {
            QrView q = new QrView(this, qr);
            place(q, 144, 144, 440, 440);
        }
        text("Pair a Phone", 60, WHITE, true, 760, 120, 1000, 80);
        String[] steps = {"Open Numen on your iPhone", "Settings › Head Unit › Connect", "Point the camera at this code"};
        for (int i = 0; i < steps.length; i++) {
            int y = 230 + i * 70;
            TextView n = textCenter(String.valueOf(i + 1), 24, CANVAS, true, 760, y, 44, 44);
            n.setBackground(rounded(ACCENT, d(22)));
            text(steps[i], 30, WHITE, false, 824, y, 1000, 44);
        }
        ring = new Ring(this, d(8));
        place(ring, 760, 460, 120, 120);
        long left = pairLeft();
        countdown = textCenter(clock(left), 36, WHITE, true, 760, 460, 120, 120);
        ring.setFraction(left / (float) PAIR_MS);
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminate(true);
        spinner.getIndeterminateDrawable().setColorFilter(ACCENT, PorterDuff.Mode.SRC_IN);
        place(spinner, 920, 496, 48, 48);
        text("Waiting for your iPhone…", 28, SECONDARY, false, 990, 492, 700, 56);
        pill("Cancel", 760, 604, 320, 96, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                cancelPair();
            }
        });
    }

    /** the success screen: a check in a positive circle, the name, and Done */
    private void renderPaired() {
        box(860, 130, 200, 200, POSITIVE, 100);
        check(927, 250, 50, 45);
        check(980, 232, 100, -45);
        textCenter((pairedName == null ? "Your iPhone" : pairedName) + " is paired", 56, WHITE, true, 160, 370, 1600, 80);
        pill("Done", 810, 490, 300, 96, ACCENT, CANVAS, new View.OnClickListener() {
            public void onClick(View v) {
                pairedName = null;
                screen = "home";
                render();
            }
        });
    }

    /** one stroke of the check mark, centred on (mx, my), rotated by angle degrees */
    private void check(int mx, int my, int len, int angle) {
        View v = new View(this);
        v.setBackground(rounded(CANVAS, d(12)));
        place(v, mx - len / 2, my - 12, len, 24);
        v.setRotation(angle);
    }

    private void renderLog() {
        text("Log", 60, WHITE, true, 64, 36, 160, 80);
        int lines = countLines(logText);
        text(lines + (lines == 1 ? " line" : " lines"), 26, SECONDARY, false, 210, 56, 400, 48);
        pill("Refresh", 1296, 44, 260, 88, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                if (preview == null) refreshLog();
                else render();
            }
        });
        pill("Back", 1576, 44, 280, 88, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                screen = "home";
                render();
            }
        });
        box(64, 160, 1792, 530, SURFACE, 24);
        logScroll = new ScrollView(this);
        TextView t = new TextView(this);
        t.setText(colored(logText));
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, d(20));
        t.setTextColor(WHITE);
        t.setIncludeFontPadding(false);
        t.setPadding(d(24), d(20), d(24), d(20));
        logScroll.addView(t);
        place(logScroll, 88, 176, 1744, 498);
        logScroll.post(new Runnable() {
            public void run() {
                if (logScroll != null) logScroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    /** the log with its level letter coloured: I secondary, W warning, E critical */
    private CharSequence colored(String s) {
        if (s.length() == 0) return "No lines yet";
        SpannableStringBuilder b = new SpannableStringBuilder(s);
        int pos = 0;
        for (String l : s.split("\n")) {
            if (l.length() > 13) {
                char lv = l.charAt(13);
                int color = lv == 'E' ? CRITICAL : lv == 'W' ? WARNING : lv == 'I' ? SECONDARY : WHITE;
                b.setSpan(new ForegroundColorSpan(color), pos + 13, pos + 14, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                b.setSpan(new StyleSpan(Typeface.BOLD), pos + 13, pos + 14, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            pos += l.length() + 1;
        }
        return b;
    }

    private static int countLines(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') n++;
        if (s.length() > 0 && s.charAt(s.length() - 1) != '\n') n++;
        return n;
    }

    /** the remove confirmation over the dimmed screen */
    private void renderRemove() {
        final Phone p = pendingRemove;
        int w = 900, h = 324, x = (DESIGN_W - w) / 2, y = (DESIGN_H - h) / 2;
        scrim();
        box(x, y, w, h, SURFACE, 28);
        text("Remove " + p.name + "?", 40, WHITE, true, x + 48, y + 48, w - 96, 52);
        text("It can't start conditioning until you pair it again.", 28, SECONDARY, false, x + 48, y + 116, w - 96, 40);
        pill("Cancel", x + 48, y + h - 48 - 88, 240, 88, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                pendingRemove = null;
                render();
            }
        });
        pill("Remove", x + w - 48 - 240, y + h - 48 - 88, 240, 88, CRITICAL_WASH, CRITICAL, new View.OnClickListener() {
            public void onClick(View v) {
                pendingRemove = null;
                remove(p);
            }
        });
    }

    /** the error card over the dimmed screen: an icon, the message, an optional line, the phones (when full), and OK */
    private void renderError() {
        int pad = 48, w = 1200, iconS = 72, textX = pad + iconS + 32, textW = w - textX - pad;
        boolean full = errorKind == KIND_FULL;
        final int n = full ? Math.min(4, phones.size()) : 0;
        int bodyH = errorBody != null ? 56 : 0;
        int rowsH = n > 0 ? 24 + n * 80 + (n - 1) * 8 : 0;
        int btnH = 88;
        int h = pad + iconS + bodyH + rowsH + 24 + btnH + pad;
        int x = (DESIGN_W - w) / 2, y = (DESIGN_H - h) / 2;
        scrim();
        box(x, y, w, h, SURFACE, 28);
        int hy = y + pad;
        icon(errorKind, x + pad, hy);
        String title = errorKind == KIND_PAUSED ? "Pairing paused. Try again in " + clock(pausedLeft()) : error;
        TextView t = text(title, 40, WHITE, true, x + textX, hy, textW, iconS);
        if (errorKind == KIND_PAUSED) errorTitle = t;
        int by = hy + iconS;
        if (errorBody != null) {
            text(errorBody, 28, SECONDARY, false, x + textX, by + 12, textW, 40);
            by += bodyH;
        }
        if (n > 0) {
            by += 24;
            for (int i = 0; i < n; i++) {
                final Phone p = phones.get(i);
                int ry = by + i * 88;
                text(p.name, 28, WHITE, true, x + pad + 24, ry + 20, 600, 40);
                pill("Remove", x + w - pad - 24 - 200, ry, 200, 80, CRITICAL_WASH, CRITICAL, new View.OnClickListener() {
                    public void onClick(View v) {
                        dismissError();
                        remove(p);
                    }
                });
            }
        }
        pill("OK", x + w - pad - 240, y + h - pad - btnH, 240, btnH, ACCENT, CANVAS, new View.OnClickListener() {
            public void onClick(View v) {
                dismissError();
            }
        });
    }

    /** the error's icon in a 72 px rounded square: P, a phone, a clock, or ! */
    private void icon(int kind, int x, int y) {
        box(x, y, 72, 72, WARNING_WASH, 20);
        if (kind == KIND_PARK) {
            textCenter("P", 44, WARNING, true, x, y, 72, 72);
        } else if (kind == KIND_FULL) {
            outline(x + 21, y + 14, 30, 44, WARNING, 4, 7);
        } else if (kind == KIND_PAUSED) {
            outline(x + 14, y + 14, 44, 44, WARNING, 4, 22);
            box(x + 34, y + 24, 4, 16, WARNING, 2);
            box(x + 34, y + 34, 14, 4, WARNING, 2);
        } else {
            textCenter("!", 44, WARNING, true, x, y, 72, 72);
        }
    }

    // ---- text ----------------------------------------------------------------------------------------------------

    /** the conditioning line: state (unknown on an error), source, minutes left (null when not known), seconds left */
    private String[] parseCond() {
        if (cond.startsWith("ERR")) return new String[]{"unknown", "-", null, "0"};
        String[] f = cond.split(" ");
        String state = f.length == 4 ? f[1] : "off";
        String source = f.length == 4 ? f[2] : "-";
        String left = null, secs = "0";
        if (f.length == 4 && !f[3].equals("-1")) {
            try {
                long s = Long.parseLong(f[3]);
                left = String.valueOf(Math.max(1, (s + 59) / 60));
                secs = String.valueOf(s);
            } catch (NumberFormatException e) {
                left = null;
            }
        }
        return new String[]{state, source, left, secs};
    }

    private long pairLeft() {
        if (preview != null && pairStarted == 0) return PAIR_MS;
        return Math.max(0, pairStarted + PAIR_MS - System.currentTimeMillis());
    }

    private long pausedLeft() {
        return Math.max(0, pausedUntil - System.currentTimeMillis());
    }

    static String clock(long ms) {
        long s = (ms + 999) / 1000;
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    static String ago(long then) {
        long m = Math.max(0, (System.currentTimeMillis() - then) / 60000);
        if (m < 1) return "just now";
        if (m < 60) return m + " min ago";
        if (m < 48 * 60) return (m / 60) + " h ago";
        return (m / (24 * 60)) + " days ago";
    }
}
