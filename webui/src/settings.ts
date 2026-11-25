import type {MCPServerConfig} from './pages/mcpSettingsValidation';
import type {ProxySettings} from './pages/proxySettings';

export interface AISettings {
    provider: 'GEMINI' | 'OPENAI';
    geminiApiKey: string;
    openAiApiKey: string;
    openAiBaseUrl: string;
    openAiFastMode: boolean;
    openAiTranscriptionModel: string;
    openAiReasoningEffort: string;
    selectedModel: string;
    agentEnabled: boolean;
    agentChatId: string;
    globalContext: string;
    autoCleanContextIntervalMinutes: number;
    silentContextCleanup: boolean;
    mcpServers: MCPServerConfig[];
    httpToolSettings: {
        enabled: boolean;
        targets: unknown[];
        requestTimeoutMillis: number;
        maxConcurrentRequests: number;
    };
}

export interface AccessControlSettings {
    enabled: boolean;
    rules: string[];
}

export interface AppSettings {
    telegramToken: string;
    chatId: string;
    proxy: ProxySettings | null;
    ai: AISettings | null;
    accessControl?: AccessControlSettings;
}

export type SettingsPatch = Partial<Omit<AppSettings, 'ai'>> & { ai?: Partial<AISettings> | null };

export const REDACTED_SECRET_VALUE = '__TGP_REDACTED__';

export const isRedactedSecret = (value: string | null | undefined): boolean =>
    value === REDACTED_SECRET_VALUE;

export const DEFAULT_AI_SETTINGS: AISettings = {
    provider: 'GEMINI', geminiApiKey: '', openAiApiKey: '', openAiBaseUrl: '', openAiFastMode: false,
    openAiTranscriptionModel: 'gpt-transcribe', openAiReasoningEffort: 'none', selectedModel: '',
    agentEnabled: false, agentChatId: '', globalContext: '', autoCleanContextIntervalMinutes: 0,
    silentContextCleanup: false, mcpServers: [],
    httpToolSettings: {enabled: false, targets: [], requestTimeoutMillis: 10000, maxConcurrentRequests: 2},
};

export const normalizeSettings = (settings: AppSettings): AppSettings => ({
    ...settings,
    accessControl: settings.accessControl ?? {enabled: false, rules: []},
    proxy: settings.proxy ? {
        ...settings.proxy,
        username: settings.proxy.username ?? null,
        password: settings.proxy.password ?? null
    } : null,
    ai: settings.ai ? {
        ...DEFAULT_AI_SETTINGS, ...settings.ai,
        mcpServers: settings.ai.mcpServers || [],
        httpToolSettings: {...DEFAULT_AI_SETTINGS.httpToolSettings, ...settings.ai.httpToolSettings},
    } : null,
});

// 首次创建 AI 配置时提交完整默认值，之后只更新当前分区，保留其余服务端字段。
export const buildAiPatch = (saved: AISettings | null, patch: Partial<AISettings>): SettingsPatch => ({
    ai: saved ? patch : {...DEFAULT_AI_SETTINGS, ...patch},
});

export const utf8Length = (value: string): number => new TextEncoder().encode(value).length;

export interface ExternalAgentSnapshotSyncState {
    hasNewInitial: boolean;
    dirty: boolean;
    saving: string | null;
    conflict: boolean;
    mcpEditing: boolean;
    skillEditing: boolean;
}

// 仅当页面存在新外部配置快照且无本地未保存改动、无保存中/冲突弹窗与子编辑器打开时同步草稿基线。
export const shouldAcceptExternalAgentSnapshot = (state: ExternalAgentSnapshotSyncState): boolean =>
    state.hasNewInitial &&
    !state.dirty &&
    state.saving === null &&
    !state.conflict &&
    !state.mcpEditing &&
    !state.skillEditing;

