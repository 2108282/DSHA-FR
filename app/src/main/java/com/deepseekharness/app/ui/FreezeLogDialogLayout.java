package com.deepseekharness.app.ui;

/**
 * 纯尺寸策略：按真实可用窗口宽高、密度与系统字号决定冻结日志弹窗的高度与紧凑模式，
 * 不依赖日志条数或首帧列表测量高度，避免少量日志时收缩卡片或误隐藏标题。
 */
public final class FreezeLogDialogLayout {
    static final float NORMAL_HEIGHT_RATIO = 0.84f;
    static final float COMPACT_HEIGHT_RATIO = 0.92f;
    static final int MIN_COMFORTABLE_BODY_DP = 170;
    static final int MAX_NORMAL_DIALOG_HEIGHT_DP = 760;

    public static final class Spec {
        public final int dialogHeightPx;
        public final boolean compact;
        public final boolean showHint;
        public final boolean singleRowFooter;
        public final int outerPaddingDp;
        public final int cardPaddingDp;
        public final int sectionGapDp;

        Spec(int dialogHeightPx, boolean compact, boolean showHint, boolean singleRowFooter,
             int outerPaddingDp, int cardPaddingDp, int sectionGapDp) {
            this.dialogHeightPx = dialogHeightPx;
            this.compact = compact;
            this.showHint = showHint;
            this.singleRowFooter = singleRowFooter;
            this.outerPaddingDp = outerPaddingDp;
            this.cardPaddingDp = cardPaddingDp;
            this.sectionGapDp = sectionGapDp;
        }
    }

    private FreezeLogDialogLayout() {}

    public static Spec resolve(int availableWidthPx, int availableHeightPx, float density, float fontScale) {
        float safeDensity = (Float.isFinite(density) && density > 0f) ? density : 1f;
        float safeFontScale = (Float.isFinite(fontScale) && fontScale > 1f) ? fontScale : 1f;
        int safeWidthPx = Math.max(0, availableWidthPx);
        int safeHeightPx = Math.max(0, availableHeightPx);
        float availWidthDp = safeWidthPx / safeDensity;
        float availHeightDp = safeHeightPx / safeDensity;

        int normalDialogDp = Math.min(Math.round(availHeightDp * NORMAL_HEIGHT_RATIO), MAX_NORMAL_DIALOG_HEIGHT_DP);
        float headerDp = Math.max(48f, 36f * safeFontScale);
        float hintDp = (availWidthDp < 360f ? 34f : 22f) * safeFontScale + 10f;
        float footerTwoRowDp = Math.max(48f, 36f * safeFontScale) * 2f + 10f + 14f;
        float normalChromeDp = 20f * 2 + 20f * 2 + headerDp + hintDp + 12f + footerTwoRowDp;
        float estimatedNormalBodyDp = normalDialogDp - normalChromeDp;

        boolean compact = estimatedNormalBodyDp < MIN_COMFORTABLE_BODY_DP;
        int outerPaddingDp = compact ? 10 : 20;
        int cardPaddingDp = compact ? 12 : 20;
        int sectionGapDp = compact ? 8 : 12;

        float ratio = compact ? COMPACT_HEIGHT_RATIO : NORMAL_HEIGHT_RATIO;
        int targetHeightDp = Math.round(availHeightDp * ratio);
        if (!compact) {
            targetHeightDp = Math.min(targetHeightDp, MAX_NORMAL_DIALOG_HEIGHT_DP);
        }
        int dialogHeightPx = Math.min(safeHeightPx, Math.max(0, Math.round(targetHeightDp * safeDensity)));

        // 标题行和切换按钮始终保留；紧凑窗口仅隐藏辅助提示并将底部三钮排为整齐单行。
        boolean showHint = !compact;
        boolean singleRowFooter = compact;
        return new Spec(dialogHeightPx, compact, showHint, singleRowFooter,
                outerPaddingDp, cardPaddingDp, sectionGapDp);
    }
}
