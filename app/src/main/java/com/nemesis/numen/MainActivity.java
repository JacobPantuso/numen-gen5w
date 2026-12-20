package com.nemesis.numen;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The Numen screen on the head unit: the phones, the conditioning card, pairing (the QR for Numen to scan), and the
 * daemon's log. Every position is in design pixels on a 1920 x 720 screen and scaled to the real one. It talks only to
 * numen.ctl. With intent extra preview=home|pair|error-park|error-full|error-paused|log it shows fake data and never
 * touches the socket (the emulator's way to show the screens).
 */
public final class MainActivity extends Activity {
    static final int DESIGN_W = 1920, DESIGN_H = 720;
    static final long PAIR_MS = 120000, POLL_MS = 2000, PAIR_GRACE_MS = 3000;

    // Numen's Midnight palette (ui tokens in myIONIQ/Design/Palettes.swift)
    static final int CANVAS = 0xFF0A0A0F, SURFACE = 0xFF1C1C22, SEPARATOR = 0xFF2C2C29, WHITE = 0xFFFFFFFF,
            SECONDARY = 0xFF8E8E93, ACCENT = 0xFFE8E4DA, ON_ACCENT = 0xFF0A0A0F, GREEN = 0xFFA5E464,
            POSITIVE = 0xFF56C07A, WARNING = 0xFFE0AA4C, CRITICAL = 0xFFE0655A, INFO = 0xFF8FB4D6;

    private float scale = 1f;
    private String preview;
    private String screen = "home";
    private FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // what the daemon last said
    private final List<Phone> phones = new ArrayList<Phone>();
    private boolean answered = true;
    private String cond = "STATE off - -1";
    private String sig = "";

    // errors shown over the home screen, and the pairing in progress
    private String error, errorBody;
    private String qr;
    private long pairStarted;
    private boolean pairingOpen;
    private TextView countdown;
    private String logText = "";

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
        root = new FrameLayout(this);
        root.setBackgroundColor(CANVAS);
        setContentView(root);
        preview = getIntent().getStringExtra("preview");
        if (preview != null) {
            usePreview(preview);
        } else {
            ui.post(poll);
        }
        ui.post(tick);
        render();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(poll);
        ui.removeCallbacks(tick);
        super.onDestroy();
    }

    /** fake data for the emulator: the screen named in the extra, with a list of phones and a conditioning card */
    private void usePreview(String name) {
        long now = System.currentTimeMillis();
        phones.add(new Phone("preview-1", "Jacob's iPhone", now, true));
        phones.add(new Phone("preview-2", "Sam's iPhone", now - 2 * 3600000L, false));
        cond = "STATE active numen 540";
        if (name.equals("pair")) {
            qr = "numen://pair?v=1&car=AQIDBAUGBwgJCgsMDQ4PEA&p=AAAAAAAAAAA&s=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&name=IONIQ%206";
            pairStarted = now;
            pairingOpen = true;
            screen = "pair";
        } else if (name.equals("log")) {
            screen = "log";
            logText = fakeLog();
        } else if (name.equals("error-park")) {
            error = "Shift to P to pair a phone";
        } else if (name.equals("error-full")) {
            error = "This car has 4 phones. Remove one first.";
        } else if (name.equals("error-paused")) {
            error = "Pairing paused for 10 minutes";
            errorBody = "Five pairings failed in a row.";
        }
    }

    private String fakeLog() {
        StringBuilder sb = new StringBuilder();
        String[] lines = {
                "12:00:01.102 I setup: package 1.0.0, model CEEV, can 250818, car IONIQ 6",
                "12:00:01.105 I setup: uid 1000",
                "12:00:01.210 I setup: wlan0 present",
                "12:00:01.214 I setup: arp wlan0 192.168.43.7 flags 0x2",
                "12:00:01.260 I setup: epp.precondition STATE -> STATE off - -1",
                "12:00:01.301 I setup: car ready EV_RDY=44: raw 1",
                "12:00:01.302 I setup: car setting EV_BATTERYCONDITIONING=94: raw 2",
                "12:00:01.303 I setup: car indicator getBattCondIndSta: raw 0",
                "12:00:01.304 I setup: car gear: not found (no call known yet)",
                "12:00:04.010 I discovery: address found: 192.168.43.7",
                "12:00:04.020 I link: connect 192.168.43.7: ok",
                "12:00:04.031 I link: hello to 192.168.43.7, pairing closed",
                "12:00:04.080 I link: auth ok: stored phone Jacob's iPhone (q3Xa9b)",
                "12:00:04.090 I link: connected: Jacob's iPhone (q3Xa9b)",
                "12:00:04.200 I link: subscribed: 7 groups, every 1000 ms",
                "12:00:06.500 I cond: REQ now q3Xa9b: 38 km, 20 min, lease 600 s: OK",
                "12:02:06.610 I cond: REL q3Xa9b (lease ran out): OK"};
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

    /** the countdown, once a second, and the end of pairing */
    private final Runnable tick = new Runnable() {
        public void run() {
            if (screen.equals("pair")) {
                long left = pairLeft();
                if (left <= 0 && preview == null) {
                    screen = "home";
                    qr = null;
                    render();
                } else if (countdown != null) {
                    countdown.setText(clock(left));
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
        final boolean answering = ok, pairing = open;
        final String condNow = c;
        ui.post(new Runnable() {
            public void run() {
                answered = answering;
                if (answering) {
                    phones.clear();
                    phones.addAll(got);
                    cond = condNow;
                    pairingOpen = pairing;
                    if (screen.equals("pair") && !pairingOpen && pairLeft() < PAIR_MS - PAIR_GRACE_MS) {
                        screen = "home";
                        qr = null;
                    }
                }
                renderIfChanged();
            }
        });
    }

    private void renderIfChanged() {
        StringBuilder s = new StringBuilder(screen).append('|').append(answered).append('|').append(cond).append('|');
        for (Phone p : phones) s.append(p.id).append(p.name).append(p.lastSeen / 60000).append(p.connected).append(';');
        s.append(error).append('|').append(qr != null);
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
        if (reply.equals("ERR not_park")) error = "Shift to P to pair a phone";
        else if (reply.equals("ERR full")) error = "This car has 4 phones. Remove one first.";
        else if (reply.equals("ERR paused")) {
            error = "Pairing paused for 10 minutes";
            errorBody = "Five pairings failed in a row.";
        } else error = "Numen couldn't open pairing";
        if (error != null && !reply.equals("ERR paused")) errorBody = null;
        screen = "home";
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
        if (screen.equals("pair")) renderPair();
        else if (screen.equals("log")) renderLog();
        else renderHome();
        if (error != null) renderError();
    }

    private int d(int v) {
        return Math.round(v * scale);
    }

    private void place(View v, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(d(w), d(h));
        lp.leftMargin = d(x);
        lp.topMargin = d(y);
        root.addView(v, lp);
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

    /** a pill-shaped button: its height is the radius; the whole pill is the touch target */
    private TextView pill(String label, int x, int y, int w, int h, int bg, int fg, View.OnClickListener click) {
        TextView t = text(label, 30, fg, true, x, y, w, h);
        t.setGravity(Gravity.CENTER);
        t.setBackground(rounded(bg, d(h) / 2f));
        t.setOnClickListener(click);
        return t;
    }

    private void renderHome() {
        text("Numen", 60, WHITE, true, 64, 48, 600, 96);
        if (!answered) text("Numen isn't answering", 26, SECONDARY, false, 260, 60, 600, 40);
        pill("Pair New Phone", 1496, 48, 360, 96, ACCENT, ON_ACCENT, new View.OnClickListener() {
            public void onClick(View v) {
                pairNew();
            }
        });

        text("PHONES", 24, SECONDARY, true, 64, 190, 600, 40);
        if (phones.isEmpty()) {
            text("No phones yet", 36, WHITE, false, 64, 250, 1040, 60);
        }
        for (int i = 0; i < phones.size() && i < 4; i++) {
            final Phone p = phones.get(i);
            int y = 250 + i * 110;
            box(64, y, 1040, 100, SURFACE, 24);
            text(p.name, 34, WHITE, true, 104, y + 14, 760, 44);
            if (p.connected) text("Connected now", 26, POSITIVE, false, 104, y + 54, 700, 32);
            else text("Last seen " + ago(p.lastSeen), 26, SECONDARY, false, 104, y + 54, 700, 32);
            pill("Remove", 912, y + 10, 168, 80, SEPARATOR, CRITICAL, new View.OnClickListener() {
                public void onClick(View v) {
                    remove(p);
                }
            });
        }

        text("CONDITIONING", 24, SECONDARY, true, 1136, 190, 600, 40);
        box(1136, 250, 720, 300, SURFACE, 28);
        String[] c = parseCond();
        text(stateTitle(c[0]), 46, WHITE, true, 1176, 282, 640, 64);
        text(sourceTitle(c[1]), 28, SECONDARY, false, 1176, 350, 640, 40);
        if (c[2] != null) text(leftTitle(c[2]), 60, GREEN, true, 1176, 402, 640, 72);
        if (preview != null) text("Pack 24 °C", 28, INFO, false, 1176, 490, 640, 40);
        pill("View Log", 1456, 572, 400, 88, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                openLog();
            }
        });
    }

    private void renderPair() {
        box(120, 120, 488, 488, WHITE, 28);
        if (qr != null) {
            QrView q = new QrView(this, qr);
            place(q, 144, 144, 440, 440);
        }
        text("Pair a phone", 60, WHITE, true, 760, 150, 1000, 80);
        text("Scan with Numen on your iPhone", 34, SECONDARY, false, 760, 240, 1000, 48);
        countdown = text(clock(pairLeft()), 128, WHITE, true, 760, 320, 600, 150);
        pill("Cancel", 760, 520, 320, 96, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                cancelPair();
            }
        });
    }

    private void renderLog() {
        text("Log", 60, WHITE, true, 64, 48, 600, 96);
        pill("Refresh", 1296, 48, 260, 96, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                if (preview == null) refreshLog();
                else render();
            }
        });
        pill("Back", 1576, 48, 280, 96, SEPARATOR, WHITE, new View.OnClickListener() {
            public void onClick(View v) {
                screen = "home";
                render();
            }
        });
        box(64, 176, 1792, 500, SURFACE, 24);
        ScrollView scroll = new ScrollView(this);
        TextView t = new TextView(this);
        t.setText(logText.length() == 0 ? "No lines yet" : logText);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, d(20));
        t.setTextColor(WHITE);
        t.setIncludeFontPadding(false);
        t.setPadding(d(28), d(24), d(28), d(24));
        scroll.addView(t);
        place(scroll, 64, 176, 1792, 500);
    }

    /** the error card over a dimmed screen: the message, one short line if there is one, and an OK; sized to its content */
    private void renderError() {
        int pad = 48, w = 1000, titleH = 60, bodyH = 44, gap = 12, btnH = 96, btnW = 240;
        int h = pad + titleH + (errorBody != null ? gap + bodyH : 0) + 32 + btnH + pad;
        int x = (DESIGN_W - w) / 2, y = (DESIGN_H - h) / 2;
        box(0, 0, DESIGN_W, DESIGN_H, 0xB3000000, 0);
        box(x, y, w, h, SURFACE, 28);
        text(error, 46, WHITE, true, x + pad, y + pad, w - 2 * pad, titleH);
        if (errorBody != null) text(errorBody, 30, SECONDARY, false, x + pad, y + pad + titleH + gap, w - 2 * pad, bodyH);
        pill("OK", x + w - pad - btnW, y + h - pad - btnH, btnW, btnH, ACCENT, ON_ACCENT, new View.OnClickListener() {
            public void onClick(View v) {
                error = null;
                errorBody = null;
                render();
            }
        });
    }

    // ---- text ----------------------------------------------------------------------------------------------------

    /** the conditioning line: state, source, minutes left (null when not known) */
    private String[] parseCond() {
        String[] f = cond.split(" ");
        String state = f.length == 4 ? f[1] : "off";
        String source = f.length == 4 ? f[2] : "-";
        String left = null;
        if (f.length == 4 && !f[3].equals("-1")) {
            try {
                long s = Long.parseLong(f[3]);
                left = String.valueOf(Math.max(1, (s + 59) / 60));
            } catch (NumberFormatException e) {
                left = null;
            }
        }
        return new String[]{state, source, left};
    }

    private static String stateTitle(String state) {
        if (state.equals("waiting")) return "Waiting for the car";
        if (state.equals("requested")) return "Starting";
        if (state.equals("active")) return "Warming the battery";
        if (state.equals("timed_out")) return "The car didn't start";
        if (state.equals("ended")) return "Stopped by the car";
        return "Not conditioning";
    }

    private static String sourceTitle(String source) {
        if (source.equals("carplay")) return "From Apple Maps";
        if (source.equals("aa")) return "From Android Auto";
        if (source.equals("numen")) return "From Numen";
        return "";
    }

    private static String leftTitle(String minutes) {
        return minutes + " min left";
    }

    private long pairLeft() {
        if (preview != null) return PAIR_MS;
        return Math.max(0, pairStarted + PAIR_MS - System.currentTimeMillis());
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
