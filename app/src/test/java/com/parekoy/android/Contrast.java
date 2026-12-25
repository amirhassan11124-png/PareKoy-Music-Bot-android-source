package com.parekoy.android;

import android.view.View;
import android.view.ViewParent;
import android.widget.TextView;

/**
 * 2.16: what a piece of text is actually drawn on, so contrast is measured against the screen's
 * own colour instead of assuming a white one.
 */
final class Contrast {
    private Contrast() { }

    static int backgroundOf(View v) {
        ViewParent p = v.getParent();
        View x = v;
        ViewParent q = v.getParent();
        while (q instanceof View) {
            String n = q.getClass().getName();
            if (n.contains("ActionBarView") || n.endsWith("ActionBarContainer")) return Ui.HEADER;
            q = ((View) q).getParent();
        }
        while (true) {
            Integer c = colorOf(x.getBackground());
            if (c != null) return c;
            if (!(p instanceof View)) break;
            x = (View) p;
            p = x.getParent();
        }
        return Ui.PAGE;
    }

    static Integer colorOf(android.graphics.drawable.Drawable d) {
        if (d instanceof android.graphics.drawable.ColorDrawable)
            return ((android.graphics.drawable.ColorDrawable) d).getColor();
        if (d instanceof android.graphics.drawable.GradientDrawable) {
            android.content.res.ColorStateList c = ((android.graphics.drawable.GradientDrawable) d).getColor();
            if (c != null) return c.getDefaultColor();
        }
        if (d instanceof android.graphics.drawable.RippleDrawable) {
            android.graphics.drawable.RippleDrawable r = (android.graphics.drawable.RippleDrawable) d;
            if (r.getNumberOfLayers() > 0) return colorOf(r.getDrawable(0));
        }
        if (d instanceof android.graphics.drawable.LayerDrawable) {
            android.graphics.drawable.LayerDrawable l = (android.graphics.drawable.LayerDrawable) d;
            for (int i = l.getNumberOfLayers() - 1; i >= 0; i--) {
                Integer c = colorOf(l.getDrawable(i));
                if (c != null) return c;
            }
        }
        return null;
    }

    /** Contrast of this view's writing against what is behind it. */
    static double ratio(TextView t) {
        return Ui.contrast(t.getCurrentTextColor(), backgroundOf(t));
    }
}
