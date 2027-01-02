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
        assertBrand("mimo", "MiMo", "#FF6900", ModelBrand.resolve("xiaomi", "mimo-v2-flash"));
        assertBrand("mimo", "MiMo", "#FF6900", ModelBrand.resolve("openrouter", "xiaomi/mimo-v2-pro"));
        assertBrand("mimo", "MiMo", "#FF6900", ModelBrand.resolve("custom", "mimo-7b-rl"));
        assertBrand("hunyuan", "混元", "#29B6F6", ModelBrand.resolve("tencent", "hunyuan-turbos-latest"));
        assertBrand("hunyuan", "混元", "#29B6F6", ModelBrand.resolve("proxy", "hunyuan-t1"));
        assertBrand("hunyuan", "混元", "#29B6F6", ModelBrand.resolve("", "hy-2.0"));
        assertBrand("meta", "Meta", "#1C8BFF", ModelBrand.resolve("meta", "llama-3.3-70b-instruct"));
        assertBrand("meta", "Meta", "#1C8BFF", ModelBrand.resolve("openrouter", "meta-llama/llama-4-scout"));
        assertBrand("meta", "Meta", "#1C8BFF", ModelBrand.resolve("unknown", "local-llama-3"));
        assertBrand("minimax", "Mnimax", "#F23F5D", ModelBrand.resolve("minimax", "MiniMax-M1"));
        assertBrand("minimax", "Mnimax", "#F23F5D", ModelBrand.resolve("proxy", "abab6.5s-chat"));
        assertBrand("minimax", "Mnimax", "#F23F5D", ModelBrand.resolve("openrouter", "minimax/minimax-m2"));
    }

    @Test public void fallsBackToWhaleOnUnknownOrEmptyOrHashLookalikes() {
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve(null, null));
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve("", ""));
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve("custom-relay", "my-private-model-foo3bar"));
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve("unknown", "local-custom-3"));
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve("custom", "metadata-router-v1"));
        assertBrand("default", "大肥鱼", "#58A6FF", ModelBrand.resolve("custom", "mimosa-7b"));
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
        assertEquals("#FF6900", ModelBrand.islandHighlightColor(ModelBrand.MIMO, "任务已完成"));
        assertEquals("#29B6F6", ModelBrand.islandHighlightColor(ModelBrand.HUNYUAN, "任务已完成"));
        assertEquals("#1C8BFF", ModelBrand.islandHighlightColor(ModelBrand.META, "读取文件"));
        assertEquals("#F23F5D", ModelBrand.islandHighlightColor(ModelBrand.MINIMAX, "任务已完成"));
        assertEquals("#FF453A", ModelBrand.islandHighlightColor(ModelBrand.MINIMAX, "任务已失败"));
        assertTrue(ModelBrand.isStatusHighlight("任务已失败"));
        assertTrue(ModelBrand.isStatusHighlight("等待授权"));
        assertEquals("#58A6FF", ModelBrand.islandHighlightColor(null, "执行命令"));
    }

    @Test public void formatsRightIslandLabelsByBrandWidthGroup() {
        assertFalse(ModelBrand.isShortBrand(null));
        assertFalse(ModelBrand.isShortBrand(ModelBrand.DEFAULT));
        assertFalse(ModelBrand.isShortBrand(ModelBrand.DEEPSEEK));
        assertFalse(ModelBrand.isShortBrand(ModelBrand.GEMINI));
        assertFalse(ModelBrand.isShortBrand(ModelBrand.CLAUDE));
        assertFalse(ModelBrand.isShortBrand(ModelBrand.MINIMAX));
        assertTrue(ModelBrand.isShortBrand(ModelBrand.QWEN));
        assertTrue(ModelBrand.isShortBrand(ModelBrand.GLM));
        assertTrue(ModelBrand.isShortBrand(ModelBrand.GROK));
        assertTrue(ModelBrand.isShortBrand(ModelBrand.KIMI));
        assertTrue(ModelBrand.isShortBrand(ModelBrand.GPT));
        assertTrue(ModelBrand.isShortBrand(ModelBrand.MIMO));
        assertTrue(ModelBrand.isShortBrand(ModelBrand.HUNYUAN));
        assertTrue(ModelBrand.isShortBrand(ModelBrand.META));

        // 长名组：短文案末尾补 •；任务已失败改为任务未完成；其余不变
        for (ModelBrand longBrand : new ModelBrand[] { null, ModelBrand.DEFAULT, ModelBrand.DEEPSEEK, ModelBrand.GEMINI, ModelBrand.CLAUDE, ModelBrand.MINIMAX }) {
            assertEquals("读取文件•", ModelBrand.islandRightText(longBrand, "读取文件"));
            assertEquals("等待授权•", ModelBrand.islandRightText(longBrand, "等待授权"));
            assertEquals("并行2项•", ModelBrand.islandRightText(longBrand, "并行2项"));
            assertEquals("任务已完成", ModelBrand.islandRightText(longBrand, "任务已完成"));
            assertEquals("任务未完成", ModelBrand.islandRightText(longBrand, "任务已失败"));
            assertEquals("任务已停止", ModelBrand.islandRightText(longBrand, "任务已停止"));
            assertEquals("并行12项", ModelBrand.islandRightText(longBrand, "并行12项"));
            assertEquals("正在执行•", ModelBrand.islandRightText(longBrand, null));
            assertEquals("正在执行•", ModelBrand.islandRightText(longBrand, "   "));
        }

        // 短名组：去掉 •；任务已完成/失败缩写为 4 字；其余不变
        for (ModelBrand shortBrand : new ModelBrand[] { ModelBrand.QWEN, ModelBrand.GLM, ModelBrand.GROK, ModelBrand.KIMI, ModelBrand.GPT, ModelBrand.MIMO, ModelBrand.HUNYUAN, ModelBrand.META }) {
            assertEquals("读取文件", ModelBrand.islandRightText(shortBrand, "读取文件"));
            assertEquals("等待授权", ModelBrand.islandRightText(shortBrand, "等待授权"));
            assertEquals("并行2项", ModelBrand.islandRightText(shortBrand, "并行2项"));
            assertEquals("任务完成", ModelBrand.islandRightText(shortBrand, "任务已完成"));
            assertEquals("任务失败", ModelBrand.islandRightText(shortBrand, "任务已失败"));
            assertEquals("任务已停止", ModelBrand.islandRightText(shortBrand, "任务已停止"));
            assertEquals("并行12项", ModelBrand.islandRightText(shortBrand, "并行12项"));
            assertEquals("正在执行", ModelBrand.islandRightText(shortBrand, null));
            assertEquals("正在执行", ModelBrand.islandRightText(shortBrand, "   "));
        }
    }

    private static void assertBrand(String id, String label, String color, ModelBrand actual) {
        assertEquals(id, actual.id);
        assertEquals(label, actual.label);
        assertEquals(color, actual.color);
    }
}
