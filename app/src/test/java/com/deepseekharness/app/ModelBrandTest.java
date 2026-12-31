package com.deepseekharness.app;

import org.junit.Test;

import static org.junit.Assert.*;

public class ModelBrandTest {
    @Test public void resolvesKnownFamiliesWithoutVersionNumbers() {
        assertBrand("deepseek", "Dpseek", "#4D6BFE", ModelBrand.resolve("deepseek", "deepseek-reasoner"));
        assertBrand("deepseek", "Dpseek", "#4D6BFE", ModelBrand.resolve("openrouter", "deepseek/deepseek-v3.1"));
        assertBrand("deepseek", "Dpseek", "#4D6BFE", ModelBrand.resolve("proxy", "ds-r1"));
        assertBrand("gemini", "Gemini", "#8AB4F8", ModelBrand.resolve("google", "gemini-2.5-pro"));
        assertBrand("gemini", "Gemini", "#8AB4F8", ModelBrand.resolve("antigravity-acp", "gemini-helium"));
        assertBrand("claude", "Claude", "#D97757", ModelBrand.resolve("anthropic", "claude-3-7-sonnet"));
        assertBrand("claude", "Claude", "#D97757", ModelBrand.resolve("pirten", "opus-4"));
        assertBrand("gpt", "GPT", "#FFFFFF", ModelBrand.resolve("openai", "gpt-5"));
        assertBrand("gpt", "GPT", "#FFFFFF", ModelBrand.resolve("custom", "openai/o3-mini"));
        assertBrand("gpt", "GPT", "#FFFFFF", ModelBrand.resolve("", "o3"));
        assertBrand("grok", "Grok", "#FFFFFF", ModelBrand.resolve("xai", "grok-3"));
        assertBrand("qwen", "Qwen", "#8B7CFF", ModelBrand.resolve("dashscope", "qwen-max-latest"));
        assertBrand("qwen", "Qwen", "#8B7CFF", ModelBrand.resolve("", "qwq-32b"));
        assertBrand("kimi", "Kimi", "#4DA6FF", ModelBrand.resolve("moonshot", "kimi-k2"));
        assertBrand("glm", "GLM", "#5B8CFF", ModelBrand.resolve("zhipu", "glm-4.5"));
        assertBrand("glm", "GLM", "#5B8CFF", ModelBrand.resolve("zai", "chatglm3"));
    }

    @Test public void fallsBackToWhaleOnUnknownOrEmptyOrHashLookalikes() {
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve(null, null));
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve("", ""));
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve("custom-relay", "my-private-model-foo3bar"));
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve("unknown", "local-llama-3"));
    }

    @Test public void switchesToStatusColorOnlyOnErrorOrWaitingStates() {
        assertEquals("#D97757", ModelBrand.islandHighlightColor(ModelBrand.CLAUDE, "读取文件"));
        assertEquals("#FFFFFF", ModelBrand.islandHighlightColor(ModelBrand.GPT, "分析任务"));
        assertFalse(ModelBrand.isStatusHighlight("读取文件"));
        assertFalse(ModelBrand.isStatusHighlight("分析任务"));
        assertEquals("#4D6BFE", ModelBrand.islandHighlightColor(ModelBrand.DEEPSEEK, "任务已完成"));
        assertFalse(ModelBrand.isStatusHighlight("任务已完成"));
        assertEquals("#FF453A", ModelBrand.islandHighlightColor(ModelBrand.CLAUDE, "任务已失败"));
        assertEquals("#FF453A", ModelBrand.islandHighlightColor(ModelBrand.GEMINI, "任务已停止"));
        assertEquals("#FF453A", ModelBrand.islandHighlightColor(ModelBrand.DEEPSEEK, "连接已断开"));
        assertEquals("#FFB800", ModelBrand.islandHighlightColor(ModelBrand.QWEN, "等待授权"));
        assertEquals("#FFB800", ModelBrand.islandHighlightColor(ModelBrand.KIMI, "等待回答"));
        assertEquals("#FFB800", ModelBrand.islandHighlightColor(ModelBrand.GLM, "单步失败"));
        assertEquals("#FFB800", ModelBrand.islandHighlightColor(ModelBrand.GROK, "长度已超限"));
        assertTrue(ModelBrand.isStatusHighlight("任务已失败"));
        assertTrue(ModelBrand.isStatusHighlight("等待授权"));
        assertEquals("#58A6FF", ModelBrand.islandHighlightColor(null, "执行命令"));
    }

    @Test public void prependsBulletOnlyToShortRightIslandLabels() {
        assertEquals("•读取文件", ModelBrand.islandRightText("读取文件"));
        assertEquals("•等待授权", ModelBrand.islandRightText("等待授权"));
        assertEquals("•并行2项", ModelBrand.islandRightText("并行2项"));
        assertEquals("任务已完成", ModelBrand.islandRightText("任务已完成"));
        assertEquals("任务已失败", ModelBrand.islandRightText("任务已失败"));
        assertEquals("并行12项", ModelBrand.islandRightText("并行12项"));
        assertEquals("•正在执行", ModelBrand.islandRightText(null));
        assertEquals("•正在执行", ModelBrand.islandRightText("   "));
    }

    private static void assertBrand(String id, String label, String color, ModelBrand actual) {
        assertEquals(id, actual.id);
        assertEquals(label, actual.label);
        assertEquals(color, actual.color);
    }
}
