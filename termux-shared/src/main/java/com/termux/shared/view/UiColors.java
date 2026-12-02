package com.termux.shared.view;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.widget.Toolbar;

import com.termux.shared.termux.settings.config.ConfigKeys;
import com.termux.shared.termux.settings.config.TermuxConfig;

/** Colors for application controls, independent of the active terminal palette. */
public final class UiColors {

    public final int background;
    public final int foreground;
    public final int accent;

    private UiColors(int background, int foreground, int accent) {
        this.background = background;
        this.foreground = foreground;
        this.accent = accent;
    }

    public static UiColors resolve(Context context, TermuxConfig.Snapshot config) {
        int bg = color(config.get(ConfigKeys.UI_BACKGROUND),
            themeColor(context, android.R.attr.colorBackground, Color.BLACK)) | 0xff000000;
        int preferred = color(config.get(ConfigKeys.UI_FOREGROUND),
            themeColor(context, android.R.attr.textColorPrimary, Color.WHITE));
        int fg = preferred;
        if (contrast(fg, bg) < 4.5) {
            fg = contrast(Color.BLACK, bg) >= 4.5 ? Color.BLACK : Color.WHITE;
        }
        int accent = color(config.get(ConfigKeys.UI_ACCENT),
            themeColor(context, android.R.attr.colorAccent, fg));
        if (contrast(accent, bg) < 4.5) accent = fg;
        return new UiColors(bg, fg, accent);
    }

    public void style(Toolbar toolbar) {
        toolbar.setBackgroundColor(background);
        toolbar.setTitleTextColor(foreground);
        Drawable navigation = toolbar.getNavigationIcon();
        if (navigation != null) navigation.mutate().setTint(foreground);
        Drawable overflow = toolbar.getOverflowIcon();
        if (overflow != null) overflow.mutate().setTint(foreground);
    }

    public int extraKeyPressedBackground() {
        return blend(background, foreground, 0.12f);
    }

    private static double contrast(int foreground, int background) {
        int alpha = Color.alpha(foreground);
        if (alpha < 255) {
            foreground = Color.rgb(
                compositeChannel(Color.red(background), Color.red(foreground), alpha),
                compositeChannel(Color.green(background), Color.green(foreground), alpha),
                compositeChannel(Color.blue(background), Color.blue(foreground), alpha));
        }
        double light1 = Color.luminance(foreground) + 0.05;
        double light2 = Color.luminance(background) + 0.05;
        return Math.max(light1, light2) / Math.min(light1, light2);
    }

    private static int blend(int background, int foreground, float fraction) {
        return Color.argb(
            mixChannel(Color.alpha(background), Color.alpha(foreground), fraction),
            mixChannel(Color.red(background), Color.red(foreground), fraction),
            mixChannel(Color.green(background), Color.green(foreground), fraction),
            mixChannel(Color.blue(background), Color.blue(foreground), fraction));
    }

    private static int mixChannel(int first, int second, float fraction) {
        return (int) (first * (1f - fraction) + second * fraction);
    }

    private static int compositeChannel(int background, int foreground, int alpha) {
        return (background * (255 - alpha) + foreground * alpha) / 255;
    }

    private static int themeColor(Context context, int attribute, int fallback) {
        TypedArray values = context.getTheme().obtainStyledAttributes(new int[]{attribute});
        try {
            return values.getColor(0, fallback);
        } finally {
            values.recycle();
        }
    }

    private static int color(String value, int fallback) {
        return value.isEmpty() ? fallback : Color.parseColor(value);
    }
}
