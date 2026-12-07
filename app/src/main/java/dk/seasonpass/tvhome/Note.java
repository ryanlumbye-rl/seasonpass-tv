package dk.seasonpass.tvhome;

import android.app.Activity;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Korte beskeder som en pille nederst i vores egen skærm (0.12.10), uden Androids ikon. Bruges som Toast:
 * Note.make(this, tekst, Toast.LENGTH_SHORT).show(). Uden en skærm (fx fra en baggrundstjeneste) bliver det en almindelig Toast.
 */
final class Note {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final String TAG = "seasonpass-note";

    private final Context ctx;
    private final String text;
    private final int length;

    private Note(Context c, String t, int l) { ctx = c; text = t; length = l; }

    static Note make(Context c, String text, int length) { return new Note(c, text, length); }

    void show() {
        MAIN.post(() -> {
            if (!(ctx instanceof Activity) || ((Activity) ctx).isFinishing() || ((Activity) ctx).isDestroyed()) {
                Toast.makeText(ctx.getApplicationContext(), text, length).show();
                return;
            }
            Activity a = (Activity) ctx;
            ViewGroup host = a.findViewById(android.R.id.content);
            if (host == null) { Toast.makeText(a, text, length).show(); return; }
            View old = host.findViewWithTag(TAG);
            if (old != null) host.removeView(old);
            float u = a.getResources().getDisplayMetrics().widthPixels / 960f;
            TextView t = new TextView(a);
            t.setTag(TAG);
            t.setText(text);
            t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 17 * u);
            t.setTypeface(a.getResources().getFont(R.font.urbanist_semibold));
            t.setTextColor(0xFFF2F1EC);
            t.setIncludeFontPadding(false);
            t.setGravity(Gravity.CENTER);
            t.setMaxWidth(Math.round(720 * u));
            t.setPadding(Math.round(26 * u), Math.round(13 * u), Math.round(26 * u), Math.round(13 * u));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(Math.round(24 * u));
            bg.setColor(0xF2202024);
            bg.setStroke(Math.max(1, Math.round(u)), 0x33F2F1EC);
            t.setBackground(bg);
            t.setElevation(12 * u);
            t.setFocusable(false);
            t.setClickable(false);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            lp.bottomMargin = Math.round(48 * u);
            t.setAlpha(0f);
            if (host instanceof FrameLayout) host.addView(t, lp); else host.addView(t);
            t.animate().alpha(1f).setDuration(150).start();
            long ms = length == Toast.LENGTH_LONG ? 6000 : 3000;
            MAIN.postDelayed(() -> t.animate().alpha(0f).setDuration(250).withEndAction(() -> {
                if (t.getParent() instanceof ViewGroup) ((ViewGroup) t.getParent()).removeView(t);
            }).start(), ms);
        });
    }
}
