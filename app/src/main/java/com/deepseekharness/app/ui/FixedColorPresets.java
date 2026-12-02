package com.deepseekharness.app.ui;

/** Immutable colour presets for the quick-chat sheet. */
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
        private final Colors glassColors;
        private final Colors reversedGlassColors;

        private Preset(String id, String name, int startColor, int endColor, boolean accentAtEnd) {
            this.id = id;
            this.name = name;
            this.startColor = startColor;
            this.endColor = endColor;
            this.accentAtEnd = accentAtEnd;
            // Immutable and computed once: resolve() is also called while toggles draw.
            int accent = accentAtEnd ? endColor : startColor;
            int companion = accentAtEnd ? startColor : endColor;
            this.colors = new Colors(accent, companion, startColor, endColor, false);
            this.reversedColors = new Colors(companion, accent, endColor, startColor, false);
            this.glassColors = new Colors(accent, companion, startColor, endColor, true);
            this.reversedGlassColors = new Colors(companion, accent, endColor, startColor, true);
        }
    }

    private static final Preset DEFAULT_PRESET =
            new Preset(DEFAULT_ID, "奶油薰衣草", 0xFFFFFFD0, 0xFFD2CDFF, true);

    // The cyan/pink reference with mismatched hex labels is deliberately not included.
    private static final Preset[] PRESETS = {
            new Preset("lime_lilac", "青柠浅紫", 0xFFDDFFC2, 0xFFEEE1FF, false),
            new Preset("peach_ice", "蜜桃冰蓝", 0xFFFFEAE1, 0xFFB6FAFF, false),
            new Preset("spring_mist", "春绿雾蓝", 0xFFCFFFBD, 0xFFB9DFFF, true),
            new Preset("lilac_blush", "蓝紫樱粉", 0xFFDBDDFF, 0xFFFFD0D0, true),
            new Preset("mint_rose", "薄荷玫瑰", 0xFFACFFF1, 0xFFFFDCDC, false),
            new Preset("cream_sky", "奶油晴空", 0xFFFFFFD0, 0xFFD8EFFF, true),
            DEFAULT_PRESET,
            // The orange/navy reference repeats the orange label; navy is sampled from its swatch.
            new Preset("orange_navy", "橙蓝撞色", 0xFFFF770F, 0xFF01013E, false),
            new Preset("mars_rose", "马尔斯玫瑰", 0xFF01847F, 0xFFF9D2E4, false),
            new Preset("tuoyan_ivory", "酡颜牙色", 0xFFED9874, 0xFFE9EEB9, false),
            new Preset("forest_spring", "幽绿春辰", 0xFF56765E, 0xFFCBDA99, false),
            new Preset("royal_sky", "皇家碧落", 0xFF28517F, 0xFFC7E1FA, false),
            new Preset("slate_lotus", "黛蓝藕粉", 0xFF425066, 0xFFE4C6D0, false),
            new Preset("indigo_apricot", "靛蓝赤香", 0xFF0C567D, 0xFFEDB79C, false),
            new Preset("verdigris_cream", "铜绿蒸栗", 0xFF549688, 0xFFF4EAC5, false)
    };

    private FixedColorPresets() { }

    public static Preset[] all() {
        return PRESETS.clone();
    }

    public static Preset get(String id) {
        for (Preset preset : PRESETS) {
            if (preset.id.equals(id)) return preset;
        }
        return DEFAULT_PRESET;
    }

    /** Same colour roles consumed by the existing renderers; no new painting regions. */
    public static final class Colors {
        public final int primaryColor;
        public final int containerColor;
        public final int cardColor;
        public final int highlightColor;
        public final int textColor;
        public final int textSecondaryColor;
        public final int inputColor;
        public final int menuColor;
        public final int outlineColor;
        public final int handleColor;

        private Colors(int accent, int companion, int first, int second, boolean liquidGlass) {
            containerColor = lightBackground(blend(0xFFFFFFFF, companion, 0.72), 0xFF000000, 5.0);
            // Material endpoints follow preview order, independently of the accent role.
            // Classic surfaces retain their existing companion-based colour.
            cardColor = blend(0xFFFFFFFF, liquidGlass ? first : companion, 0.32);
            inputColor = blend(0xFFFFFFFF, companion, 0.10);
            menuColor = blend(0xFFFFFFFF, companion, 0.18);
            int primary = readable(accent, containerColor, 5.0);
            textColor = blend(primary, 0xFF10141B, 0.65);
            // Native headings and transparent Web content share dark foregrounds.
            // Keep the original endpoint unless it needs a minimal white lift for legibility.
            highlightColor = liquidGlass ? lightBackground(second, textColor, 5.0) : second;
            int secondary = readable(blend(primary, 0xFF64748B, 0.55), cardColor, 4.5);
            if (liquidGlass) {
                int bottom = 0xFF000000 | (Math.max(0, ((cardColor >>> 16) & 255) - 8) << 16)
                        | (Math.max(0, ((cardColor >>> 8) & 255) - 8) << 8)
                        | Math.max(0, (cardColor & 255) - 6);
                // Leave contrast headroom for the intermediate RGB gradient blends.
                primary = readable(readable(primary, highlightColor, 4.7), bottom, 4.7);
                secondary = readable(readable(secondary, highlightColor, 4.7), bottom, 4.7);
            }
            primaryColor = primary;
            textSecondaryColor = secondary;
            outlineColor = blend(0xFFFFFFFF, primaryColor, 0.22);
            int handle = blend(0xFFFFFFFF, primaryColor, 0.40);
            handleColor = liquidGlass ? readable(handle, highlightColor, 3.0) : handle;
        }
    }

    public static Colors resolve(String id, boolean reversed) {
        return resolve(id, reversed, false);
    }

    public static Colors resolve(String id, boolean reversed, boolean liquidGlass) {
        Preset preset = get(id);
        if (liquidGlass) return reversed ? preset.reversedGlassColors : preset.glassColors;
        return reversed ? preset.reversedColors : preset.colors;
    }

    private static int blend(int from, int to, double ratio) {
        int r = (int) Math.round(((from >>> 16) & 255) * (1 - ratio) + ((to >>> 16) & 255) * ratio);
        int g = (int) Math.round(((from >>> 8) & 255) * (1 - ratio) + ((to >>> 8) & 255) * ratio);
        int b = (int) Math.round((from & 255) * (1 - ratio) + (to & 255) * ratio);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static int lightBackground(int color, int foreground, double minimumContrast) {
        if (contrast(foreground, color) >= minimumContrast) return color;
        double low = 0, high = 1;
        for (int i = 0; i < 18; i++) {
            double middle = (low + high) / 2;
            if (contrast(foreground, blend(color, 0xFFFFFFFF, middle)) >= minimumContrast) high = middle;
            else low = middle;
        }
        return blend(color, 0xFFFFFFFF, high);
    }

    // Pure Java so every preset and both orientations can be tested on the JVM.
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
