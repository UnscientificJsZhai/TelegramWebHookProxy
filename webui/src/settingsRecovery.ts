import {type AISettings, DEFAULT_AI_SETTINGS, type SettingsPatch, type AccessControlSettings} from './settings';
import type {SettingsRecoveryField} from './settingsClient';
import {isValidProxyAuthentication, type ProxySettings} from './pages/proxySettings';

export const buildSettingsRecoveryPatch = (
    fields: readonly SettingsRecoveryField[],
    proxy: ProxySettings | null,
    openAiBaseUrl: string,
    accessControl: AccessControlSettings = {enabled: true, rules: []},
    openAiApiKey?: string,
): SettingsPatch => {
    const patch: SettingsPatch = {};
    if (fields.includes('accessControl')) patch.accessControl = accessControl;
    const ai: Partial<AISettings> = {};
    if (fields.includes('proxy')) patch.proxy = proxy ? {...proxy, host: proxy.host.trim()} : null;
    if (fields.includes('openAiBaseUrl')) {
        ai.openAiBaseUrl = openAiBaseUrl.trim();
        if (openAiApiKey !== undefined) ai.openAiApiKey = openAiApiKey;
    }
    if (fields.includes('mcpServers')) ai.mcpServers = [];
    if (fields.includes('httpToolSettings')) {
        ai.httpToolSettings = {...DEFAULT_AI_SETTINGS.httpToolSettings, targets: []};
    }
    if (Object.keys(ai).length) patch.ai = ai;
    return patch;
};

export const isValidRecoveryProxy = (proxy: ProxySettings | null): boolean =>
    proxy === null || (
        !!proxy.host.trim() && Number.isInteger(proxy.port) && proxy.port > 0 && proxy.port <= 65535 &&
        isValidProxyAuthentication(proxy)
    );
