import {describe, expect, it} from 'vitest';
import {
    type AppSettings,
    buildAiPatch,
    DEFAULT_AI_SETTINGS,
    isRedactedSecret,
    normalizeSettings,
    REDACTED_SECRET_VALUE,
    shouldAcceptExternalAgentSnapshot,
} from './settings';

describe('分区配置保存', () => {
    it('首次创建 AI 配置时补齐默认值', () => {
        const patch = buildAiPatch(null, {geminiApiKey: 'fictional-key'});
        expect(patch.ai).toEqual({...DEFAULT_AI_SETTINGS, geminiApiKey: 'fictional-key'});
    });

    it('更新现有 AI 配置时仅提交该分区 patch', () => {
        const saved = {
            ...DEFAULT_AI_SETTINGS,
            httpToolSettings: {...DEFAULT_AI_SETTINGS.httpToolSettings, enabled: true, targets: [{id: 'internal-test'}]}
        };
        expect(buildAiPatch(saved, {selectedModel: 'example-model'})).toEqual({ai: {selectedModel: 'example-model'}});
    });

    it('显式清空推理强度时保留空字符串并仅更新此字段', () => {
        const settings = normalizeSettings({telegramToken: '', chatId: '', proxy: null,
            ai: {...DEFAULT_AI_SETTINGS, openAiReasoningEffort: ''}});
        expect(settings.ai?.openAiReasoningEffort).toBe('');
        expect(buildAiPatch(DEFAULT_AI_SETTINGS, {openAiReasoningEffort: ''})).toEqual({ai: {openAiReasoningEffort: ''}});
    });

    it('读取配置时补齐 AI 缺省属性并规范化代理凭据', () => {
        const partialAi = {
            provider: 'OPENAI',
            selectedModel: 'example-model',
        } as const;
        const rawProxy = {
            host: '127.0.0.1',
            port: 1080,
            type: 'HTTP' as const,
        };
        const settings = normalizeSettings({
            telegramToken: '',
            chatId: '',
            proxy: rawProxy as AppSettings['proxy'],
            ai: partialAi as AppSettings['ai'],
        });
        expect(settings.ai).toEqual({
            ...DEFAULT_AI_SETTINGS,
            ...partialAi,
            openAiFastMode: false,
            openAiReasoningEffort: 'none',
            mcpServers: [],
            httpToolSettings: DEFAULT_AI_SETTINGS.httpToolSettings,
        });
        expect(settings.proxy).toEqual({
            ...rawProxy,
            username: null,
            password: null,
        });
    });
});

describe('Agent 外部配置快照同步条件', () => {
    const cleanState = {
        hasNewInitial: true,
        dirty: false,
        saving: null,
        conflict: false,
        mcpEditing: false,
        skillEditing: false,
    };

    it('仅在存在新快照且页面无未保存改动与子编辑态时允许同步', () => {
        expect(shouldAcceptExternalAgentSnapshot(cleanState)).toBe(true);
        expect(shouldAcceptExternalAgentSnapshot({...cleanState, hasNewInitial: false})).toBe(false);
        expect(shouldAcceptExternalAgentSnapshot({...cleanState, dirty: true})).toBe(false);
        expect(shouldAcceptExternalAgentSnapshot({...cleanState, saving: 'policy'})).toBe(false);
        expect(shouldAcceptExternalAgentSnapshot({...cleanState, conflict: true})).toBe(false);
        expect(shouldAcceptExternalAgentSnapshot({...cleanState, mcpEditing: true})).toBe(false);
        expect(shouldAcceptExternalAgentSnapshot({...cleanState, skillEditing: true})).toBe(false);
    });
});

describe('敏感凭据脱敏占位符判定', () => {
    it('仅对精确匹配服务端脱敏占位符的字符串返回 true', () => {
        expect(REDACTED_SECRET_VALUE).toBe('__TGP_REDACTED__');
        expect(isRedactedSecret(REDACTED_SECRET_VALUE)).toBe(true);
        expect(isRedactedSecret('')).toBe(false);
        expect(isRedactedSecret('real-secret')).toBe(false);
        expect(isRedactedSecret(null)).toBe(false);
        expect(isRedactedSecret(undefined)).toBe(false);
    });
});

