package com.nemesis.numen;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

/** Draws a QR code's modules in black on white, with a four-module quiet zone, filling the view. */
final class QrView extends View {
    private final boolean[][] modules;
    private final Paint dark = new Paint(), light = new Paint();

    QrView(Context c, String text) {
        super(c);
        QrCode code = QrCode.encode(text.getBytes());
        modules = code.modules;
        dark.setColor(Color.BLACK);
        dark.setAntiAlias(false);
        light.setColor(Color.WHITE);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int n = modules.length, quiet = 4, total = n + 2 * quiet;
        float side = Math.min(getWidth(), getHeight());
        float cell = side / total;
        canvas.drawRect(0, 0, getWidth(), getHeight(), light);
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (!modules[y][x]) continue;
                float left = (x + quiet) * cell, top = (y + quiet) * cell;
                canvas.drawRect(left, top, left + cell, top + cell, dark);
            }
        }
    }
}
