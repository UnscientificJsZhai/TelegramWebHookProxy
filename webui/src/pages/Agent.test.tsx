import {renderToStaticMarkup} from 'react-dom/server';
import {MemoryRouter} from 'react-router-dom';
import {describe, expect, it, vi} from 'vitest';
import {SettingsContext} from '../settingsContext';
import {type AISettings, DEFAULT_AI_SETTINGS} from '../settings';
import Agent from './Agent';

vi.mock('../useModels', () => ({
    useModels: () => ({
        currentModel: 'runtime-model', availableModels: ['runtime-model', 'model-b'],
        configured: true, loading: false, error: null, refresh: vi.fn(),
    })
}));
vi.mock('../components/UnsavedChangesGuard', () => ({default: () => null}));

function renderAgent(ai: AISettings) {
    const snapshot = {settings: {telegramToken: '', chatId: '', proxy: null, ai}, etag: '"revision-1"'};
    return renderToStaticMarkup(<MemoryRouter><SettingsContext.Provider value={{
        snapshot, loading: false, error: null, reload: vi.fn(), update: vi.fn(),
    }}><Agent/></SettingsContext.Provider></MemoryRouter>);
}

describe('Agent current model', () => {
    it('renders the API current model when saved settings have an empty selection without creating a draft', () => {
        const markup = renderAgent({...DEFAULT_AI_SETTINGS, provider: 'OPENAI', openAiApiKey: 'test-key'});
        expect(markup).toMatch(/role="combobox"[^>]*>runtime-model<\//);
        expect(markup).not.toContain('有未保存修改');
        expect(markup).toMatch(/<button[^>]*disabled=""[^>]*>保存模型名称<\//);
    });
});

describe('OpenAI Fast 模式', () => {
    it.each([false, true])('回显已保存的开关值 %s', openAiFastMode => {
        const markup = renderAgent({...DEFAULT_AI_SETTINGS, provider: 'OPENAI', openAiFastMode});
        const input = markup.match(/<input\b[^>]*aria-describedby="openai-fast-mode-hint"[^>]*>/)?.[0];
        expect(input).toBeDefined();
        expect(input?.includes('checked=""')).toBe(openAiFastMode);
        expect(markup).toMatch(/<button[^>]*disabled=""[^>]*>保存服务凭据<\/button>/);
    });

    it('切换到 Gemini 后隐藏 OpenAI 开关', () => {
        const markup = renderAgent({...DEFAULT_AI_SETTINGS, provider: 'GEMINI', openAiFastMode: true});
        expect(markup).not.toContain('Fast 模式（优先处理）');
        expect(markup).not.toContain('语音转写模型');
        expect(markup).not.toContain('推理强度（reasoning_effort）');
    });
});

describe('推理强度', () => {
    it.each(['none', '', 'provider-specific'])('在独立输入框中回显 %s，允许留空且不创建草稿', openAiReasoningEffort => {
        const markup = renderAgent({...DEFAULT_AI_SETTINGS, provider: 'OPENAI', openAiReasoningEffort});
        const id = markup.match(/<label\b[^>]*for="([^"]+)"[^>]*>推理强度（reasoning_effort）<\/label>/)?.[1];
        expect(id).toBeDefined();
        const input = markup.match(/<input\b[^>]*>/g)?.find(input => input.includes(`id="${id}"`));
        expect(input).toContain(`value="${openAiReasoningEffort}"`);
        expect(input).not.toMatch(/\brequired(?:=|\s|>)/);
        expect(markup).not.toContain('有未保存修改');
    });
});

describe('语音转写模型', () => {
    it('聊天模型列表没有转写别名时仍在独立文本框回显', () => {
        const markup = renderAgent({...DEFAULT_AI_SETTINGS, provider: 'OPENAI', openAiTranscriptionModel: 'gateway/asr'});
        expect(markup).toContain('语音转写模型');
        expect(markup).toMatch(/<input\b[^>]*value="gateway\/asr"/);
        expect(markup).toMatch(/role="combobox"[^>]*>runtime-model<\//);
        expect(markup).not.toContain('有未保存修改');
    });
});
