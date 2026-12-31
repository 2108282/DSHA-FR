package com.deepseekharness.app;

import java.util.Locale;
import java.util.regex.Pattern;

/** HyperOS 超级岛左侧品牌图标、短名与配色解析（纯 Java，便于离线单测）。 */
final class ModelBrand {
    final String id;
    final String label;
    final String color;

    private ModelBrand(String id, String label, String color) {
        this.id = id;
        this.label = label;
        this.color = color;
    }

    static final ModelBrand DEFAULT  = new ModelBrand("default",  "大肥鱼", "#58A6FF");
    static final ModelBrand DEEPSEEK = new ModelBrand("deepseek", "Dpseek", "#4D6BFE");
    static final ModelBrand GEMINI   = new ModelBrand("gemini",   "Gemini", "#8AB4F8");
    static final ModelBrand CLAUDE   = new ModelBrand("claude",   "Claude", "#D97757");
    static final ModelBrand GPT      = new ModelBrand("gpt",      "GPT",    "#FFFFFF");
    static final ModelBrand GROK     = new ModelBrand("grok",     "Grok",   "#FFFFFF");
    static final ModelBrand QWEN     = new ModelBrand("qwen",     "Qwen",   "#8B7CFF");
    static final ModelBrand KIMI     = new ModelBrand("kimi",     "Kimi",   "#4DA6FF");
    static final ModelBrand GLM      = new ModelBrand("glm",      "GLM",    "#5B8CFF");

    private static final Pattern OPENAI_O_SERIES = Pattern.compile("(?:^|[^a-z0-9])o[134](?:[-_.]|$|[^a-z0-9])");
    private static final Pattern DS_PREFIX = Pattern.compile("(?:^|[^a-z0-9])ds[-_](?:r1|v\\d|chat|reasoner|coder)");
    private static final Pattern GPT_WORD = Pattern.compile("(?:^|[^a-z0-9])(?:gpt|chatgpt)(?:[-_\\d]|$)");
    private static final Pattern GLM_WORD = Pattern.compile("(?:^|[^a-z0-9])(?:chatglm|glm)(?:[-_\\d]|$)");

    private static String clean(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static ModelBrand matchVendor(String vendor) {
        if (vendor.isEmpty()) return null;
        if (vendor.equals("deepseek") || vendor.startsWith("deepseek-") || vendor.startsWith("deepseek_")) return DEEPSEEK;
        if (vendor.equals("google") || vendor.startsWith("google-") || vendor.contains("gemini")) return GEMINI;
        if (vendor.equals("anthropic") || vendor.startsWith("anthropic-") || vendor.contains("claude")) return CLAUDE;
        if (vendor.equals("openai") || vendor.startsWith("openai-") || vendor.equals("azure-openai")) return GPT;
        if (vendor.equals("xai") || vendor.equals("x-ai") || vendor.startsWith("xai-") || vendor.contains("grok")) return GROK;
        if (vendor.equals("qwen") || vendor.contains("dashscope") || vendor.contains("tongyi") || vendor.equals("alibaba")) return QWEN;
        if (vendor.equals("moonshot") || vendor.equals("moonshotai") || vendor.contains("kimi")) return KIMI;
        if (vendor.equals("zhipu") || vendor.equals("zhipuai") || vendor.equals("bigmodel") || vendor.equals("zai") || vendor.equals("z-ai") || vendor.equals("glm")) return GLM;
        return null;
    }

    private static ModelBrand matchModelId(String model) {
        if (model.isEmpty()) return null;
        int slash = model.indexOf('/');
        if (slash > 0) {
            ModelBrand fromPrefix = matchVendor(model.substring(0, slash));
            if (fromPrefix != null) return fromPrefix;
        }
        if (model.contains("deepseek") || DS_PREFIX.matcher(model).find()) return DEEPSEEK;
        if (model.contains("gemini") || model.contains("bard") || model.contains("learnlm")) return GEMINI;
        if (model.contains("claude") || model.contains("sonnet") || model.contains("opus") || model.contains("haiku")) return CLAUDE;
        if (GPT_WORD.matcher(model).find() || OPENAI_O_SERIES.matcher(model).find()) return GPT;
        if (model.contains("grok")) return GROK;
        if (model.contains("qwen") || model.contains("qwq") || model.contains("tongyi")) return QWEN;
        if (model.contains("kimi") || model.contains("moonshot")) return KIMI;
        if (GLM_WORD.matcher(model).find() || model.contains("zhipu")) return GLM;
        return null;
    }

    /** 先按 provider 匹配，再按 model 匹配（含中转 vendor/model 前缀），未命中一律回退大肥鱼。 */
    static ModelBrand resolve(String provider, String model) {
        ModelBrand byProvider = matchVendor(clean(provider));
        if (byProvider != null) return byProvider;
        ModelBrand byModel = matchModelId(clean(model));
        return byModel != null ? byModel : DEFAULT;
    }

    /** 是否属于需要右侧状态色提示的等待/异常态（黄/红）；平时与完成态均保持左品牌色、右纯白。 */
    static boolean isStatusHighlight(String capsuleText) {
        String statusColor = TaskCapsule.color(capsuleText);
        return "#FF453A".equals(statusColor)
                || "#FFB800".equals(statusColor);
    }

    /** 超级岛高亮色：平时与完成态用品牌色（左彩右白）；等待/异常切回黄/红状态色（左白右彩）。展开卡片仍始终用 TaskCapsule.color。 */
    static String islandHighlightColor(ModelBrand brand, String capsuleText) {
        if (isStatusHighlight(capsuleText)) {
            return TaskCapsule.color(capsuleText);
        }
        return (brand != null ? brand : DEFAULT).color;
    }

    /** 是否属于左侧较短的品牌组（Qwen/GLM/Grok/Kimi/GPT）：右侧不补 •，且完成/失败缩写为 4 字。 */
    static boolean isShortBrand(ModelBrand brand) {
        if (brand == null) return false;
        return switch (brand.id) {
            case "qwen", "glm", "grok", "kimi", "gpt" -> true;
            default -> false;
        };
    }

    /** 大岛右侧显示文案：按长短品牌组格式化，不污染 ticker、配色判定与 TaskCapsule。 */
    static String islandRightText(ModelBrand brand, String capsuleText) {
        String t = (capsuleText == null || capsuleText.trim().isEmpty()) ? "正在执行" : capsuleText.trim();
        if (isShortBrand(brand)) {
            if ("任务已完成".equals(t)) return "任务完成";
            if ("任务已失败".equals(t)) return "任务失败";
            return t;
        }
        if ("任务已失败".equals(t)) return "任务未完成";
        return t.length() <= 4 ? t + "•" : t;
    }
}
