package com.deepseekharness.app.ui;

/** Shared, immutable colour data. Theme and sheet selections are stored independently. */
public final class FixedColorPresets {
    public static final String DEFAULT_ID = "cream_lavender";

    public static final class Preset {
        public final String id;
        public final String name;
        public final int startColor;
        public final int endColor;
        private final boolean accentAtEnd;
        private final Colors colors;
        private final Colors reversedColors;

        private Preset(String id, String name, int startColor, int endColor, boolean accentAtEnd) {
            this.id = id;
            this.name = name;
            this.startColor = startColor;
            this.endColor = endColor;
            this.accentAtEnd = accentAtEnd;
            // Immutable and computed once: resolve() is also called while toggles draw.
            this.colors = new Colors(accentAtEnd ? endColor : startColor, accentAtEnd ? startColor : endColor);
            this.reversedColors = new Colors(accentAtEnd ? startColor : endColor, accentAtEnd ? endColor : startColor);
        }
    }

    // The cyan/pink reference with mismatched hex labels is deliberately not included.
    private static final Preset[] PRESETS = {
            new Preset("lime_lilac", "青柠浅紫", 0xFFDDFFC2, 0xFFEEE1FF, false),
            new Preset("peach_ice", "蜜桃冰蓝", 0xFFFFEAE1, 0xFFB6FAFF, false),
            new Preset("spring_mist", "春绿雾蓝", 0xFFCFFFBD, 0xFFB9DFFF, true),
            new Preset("lilac_blush", "蓝紫樱粉", 0xFFDBDDFF, 0xFFFFD0D0, true),
            new Preset("mint_rose", "薄荷玫瑰", 0xFFACFFF1, 0xFFFFDCDC, false),
            new Preset("cream_sky", "奶油晴空", 0xFFFFFFD0, 0xFFD8EFFF, true),
            new Preset(DEFAULT_ID, "奶油薰衣草", 0xFFFFFFD0, 0xFFD2CDFF, true)
    };

    private FixedColorPresets() { }

    public static Preset[] all() {
        return PRESETS.clone();
    }

    public static Preset get(String id) {
        for (Preset preset : PRESETS) {
            if (preset.id.equals(id)) return preset;
        }
        return PRESETS[PRESETS.length - 1];
    }

    /** Same colour roles consumed by the existing renderers; no new painting regions. */
    public static final class Colors {
        public final int primaryColor;
        public final int containerColor;
        public final int cardColor;
        public final int textColor;
        public final int textSecondaryColor;
        public final int inputColor;
        public final int menuColor;
        public final int outlineColor;
        public final int handleColor;

        private Colors(int accent, int companion) {
            containerColor = blend(0xFFFFFFFF, companion, 0.72);
            cardColor = blend(0xFFFFFFFF, companion, 0.32);
            inputColor = blend(0xFFFFFFFF, companion, 0.10);
            menuColor = blend(0xFFFFFFFF, companion, 0.18);
            primaryColor = readable(accent, containerColor, 5.0);
            textColor = blend(primaryColor, 0xFF10141B, 0.65);
            textSecondaryColor = readable(blend(primaryColor, 0xFF64748B, 0.55), cardColor, 4.5);
            outlineColor = blend(0xFFFFFFFF, primaryColor, 0.22);
            handleColor = blend(0xFFFFFFFF, primaryColor, 0.40);
        }
    }

    public static Colors resolve(String id, boolean reversed) {
        Preset preset = get(id);
        return reversed ? preset.reversedColors : preset.colors;
    }

    private static int blend(int from, int to, double ratio) {
        int r = (int) Math.round(((from >>> 16) & 255) * (1 - ratio) + ((to >>> 16) & 255) * ratio);
        int g = (int) Math.round(((from >>> 8) & 255) * (1 - ratio) + ((to >>> 8) & 255) * ratio);
        int b = (int) Math.round((from & 255) * (1 - ratio) + (to & 255) * ratio);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    // Pure Java so the actual seven presets and both orientations can be tested on the JVM.
    private static int readable(int color, int background, double minimumContrast) {
        if (contrast(color, background) >= minimumContrast) return color;
        double low = 0, high = 1;
        for (int i = 0; i < 18; i++) {
            double middle = (low + high) / 2;
            if (contrast(blend(color, 0xFF000000, middle), background) >= minimumContrast) high = middle;
            else low = middle;
        }
        return blend(color, 0xFF000000, high);
    }

    private static double contrast(int a, int b) {
        double l1 = luminance(a), l2 = luminance(b);
        return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
    }

    private static double luminance(int color) {
        return channel((color >>> 16) & 255) * 0.2126
                + channel((color >>> 8) & 255) * 0.7152 + channel(color & 255) * 0.0722;
    }

    private static double channel(int value) {
        double c = value / 255.0;
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }
}
