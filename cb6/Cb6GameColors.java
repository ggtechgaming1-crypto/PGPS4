package com.ggtech.pgps4;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Output correction for the CB6 bitmap path. Never change the guest image or the overlays. */
final class Cb6GameColors {
    static final String DMC_DE = "CUSA01022";
    private static final Pattern TITLE = Pattern.compile(
        "(?:[A-Z]{2}[0-9]{4}-(CUSA[0-9]{5})_[0-9]{2}-[A-Z0-9]{16}|(CUSA[0-9]{5}))");

    static String titleKey(String id) {
        if (id == null) return "";
        Matcher match = TITLE.matcher(id.trim().toUpperCase(Locale.ROOT));
        if (!match.matches()) return "";
        return match.group(1) != null ? match.group(1) : match.group(2);
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("cb6_screen_colors", Context.MODE_PRIVATE);
    }

    static boolean swapEnabled(Context context, String key) {
        return !key.isEmpty() && preferences(context).getBoolean(key, DMC_DE.equals(key));
    }

    static void setSwap(Context context, String key, boolean enabled) {
        if (!key.isEmpty()) preferences(context).edit().putBoolean(key, enabled).apply();
    }

    // One paint per launch. Apply the matrix in the existing scaled draw, without a second bitmap.
    static Paint newPaint(boolean swap) {
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        if (swap) {
            paint.setColorFilter(new ColorMatrixColorFilter(new float[] {
                0, 0, 1, 0, 0,
                0, 1, 0, 0, 0,
                1, 0, 0, 0, 0,
                0, 0, 0, 1, 0
            }));
        }
        return paint;
    }
}
