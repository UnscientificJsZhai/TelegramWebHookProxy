import type {Dispatch, ReactElement, ReactNode, SetStateAction} from 'react';
import {beforeEach, describe, expect, it, vi} from 'vitest';
import McpServers from '../components/McpServers';
import SettingsGate from '../components/SettingsGate';
import {type AISettings, type AppSettings, DEFAULT_AI_SETTINGS, REDACTED_SECRET_VALUE} from '../settings';
import type {VersionedSettings} from '../settingsClient';
import Agent from './Agent';
import SkillCatalog from './Skill';

const hooks = vi.hoisted(() => ({
    values: [] as unknown[],
    cursor: 0,
    update: vi.fn(),
    reload: vi.fn(),
}));

vi.mock('react', async importOriginal => ({
    ...await importOriginal<typeof import('react')>(),
    useState: <T, >(initial: T): [T, Dispatch<SetStateAction<T>>] => {
        const index = hooks.cursor++;
        const values = hooks.values;
        if (!(index in values)) values[index] = initial;
        return [values[index] as T, value => {
            values[index] = typeof value === 'function'
                ? (value as (previous: T) => T)(values[index] as T) : value;
        }];
    },
    useRef: <T, >(initial: T) => {
        const index = hooks.cursor++;
        if (!(index in hooks.values)) hooks.values[index] = {current: initial};
        return hooks.values[index];
    },
    useEffect: () => undefined,
    useCallback: <T, >(callback: T) => callback,
}));

vi.mock('../settingsContext', () => ({
    useSettings: () => ({update: hooks.update, reload: hooks.reload, loading: false}),
}));
vi.mock('../useModels', () => ({
    useModels: () => ({
        currentModel: 'runtime-model',
        availableModels: ['runtime-model', 'model-b'],
        configured: true,
        loading: false,
        error: null,
        refresh: vi.fn(),
    }),
}));
vi.mock('../components/UnsavedChangesGuard', () => ({default: () => null}));

interface Props {
    children?: ReactNode;
    label?: string;
    value?: unknown;
    changed?: boolean;
    notice?: { message: string; severity: string } | null;
    onChange?: (event: { target: { value: string; checked?: boolean } }) => void;
    onSave?: () => void;
    onReset?: () => void;
    onClick?: () => void;
    onEditingChange?: (editing: boolean) => void;
}

const makeSnapshot = (etag: string, overrides: Partial<AISettings>): VersionedSettings<AppSettings> => ({
    etag,
    settings: {
        telegramToken: '100:test',
        chatId: '42',
        proxy: null,
        ai: {
            ...DEFAULT_AI_SETTINGS,
            provider: 'OPENAI',
            openAiApiKey: 'test-key',
            ...overrides,
        },
    },
});

const frames = new Map<unknown, unknown[]>();
let elements: ReactElement<Props>[] = [];
let currentSnapshot = makeSnapshot('"rev-1"', {
    openAiReasoningEffort: 'low',
    autoCleanContextIntervalMinutes: 15,
});

const walk = (node: ReactNode): void => {
    if (Array.isArray(node)) return node.forEach(walk);
    if (!node || typeof node !== 'object' || !('props' in node)) return;
    const element = node as ReactElement<Props>;
    elements.push(element);
    if (typeof element.type === 'function' && ['AgentSettings', 'SaveButton'].includes(element.type.name)) {
        const frameKey = element.type.name === 'AgentSettings' ? element.type : `${element.type.name}:${element.props.label}`;
        hooks.values = frames.get(frameKey) ?? [];
        frames.set(frameKey, hooks.values);
        hooks.cursor = 0;
        walk((element.type as (props: Props) => ReactNode)(element.props));
    } else {
        walk(element.props.children);
    }
};

const render = () => {
    // 执行两遍以反映渲染期同步 setState 后的最新视图状态。
    for (let pass = 0; pass < 2; pass++) {
        elements = [];
        walk(Agent());
        const gate = elements.find(element => element.type === SettingsGate)!;
        walk((gate.props.children as unknown as (snapshot: VersionedSettings<AppSettings>) => ReactNode)(currentSnapshot));
    }
};

const fieldValue = (label: string) => elements.find(element => element.props.label === label)?.props.value;

describe('Agent 页面外部配置快照同步', () => {
    beforeEach(() => {
        frames.clear();
        vi.resetAllMocks();
        currentSnapshot = makeSnapshot('"rev-1"', {
            openAiReasoningEffort: 'low',
            autoCleanContextIntervalMinutes: 15,
        });
        render();
    });

    it('页面未修改且无子编辑器打开时自动同步外部刷新的配置快照与 ETag', async () => {
        expect(fieldValue('推理强度（reasoning_effort）')).toBe('low');
        expect(fieldValue('无回复多久后清理（分钟）')).toBe('15');

        currentSnapshot = makeSnapshot('"rev-2"', {
            openAiReasoningEffort: 'high',
            autoCleanContextIntervalMinutes: 45,
        });
        render();

        expect(fieldValue('推理强度（reasoning_effort）')).toBe('high');
        expect(fieldValue('无回复多久后清理（分钟）')).toBe('45');

        // 同步后若用户继续修改并保存，应携带最新的 ETag '"rev-2"'。
        elements.find(element => element.props.label === '推理强度（reasoning_effort）')
            ?.props.onChange?.({target: {value: 'medium'}});
        render();
        hooks.update.mockResolvedValueOnce(makeSnapshot('"rev-3"', {
            openAiReasoningEffort: 'medium',
            autoCleanContextIntervalMinutes: 45,
        }));
        elements.find(element => element.props.label === '保存服务凭据')?.props.onSave?.();
        expect(hooks.update).toHaveBeenCalledWith({ai: {openAiReasoningEffort: 'medium'}}, '"rev-2"');
    });

    it('存在未保存草稿或正在编辑 MCP / Skill 时保留本地输入不被外部快照覆盖', () => {
        elements.find(element => element.props.label === '全局上下文')
            ?.props.onChange?.({target: {value: '本地正在编写的提示词'}});
        render();

        currentSnapshot = makeSnapshot('"rev-2"', {
            globalContext: '远端更新的提示词',
            openAiReasoningEffort: 'high',
        });
        render();

        expect(fieldValue('全局上下文')).toBe('本地正在编写的提示词');
        expect(fieldValue('推理强度（reasoning_effort）')).toBe('low');
    });

    it('MCP 或 Skill 处于编辑态时不覆盖当前快照基线', () => {
        elements.find(element => element.type === McpServers)?.props.onEditingChange?.(true);
        render();

        currentSnapshot = makeSnapshot('"rev-2"', {openAiReasoningEffort: 'high'});
        render();
        expect(fieldValue('推理强度（reasoning_effort）')).toBe('low');

        elements.find(element => element.type === McpServers)?.props.onEditingChange?.(false);
        elements.find(element => element.type === SkillCatalog)?.props.onEditingChange?.(true);
        render();

        currentSnapshot = makeSnapshot('"rev-3"', {openAiReasoningEffort: 'max'});
        render();
        expect(fieldValue('推理强度（reasoning_effort）')).toBe('low');
    });

    it('脱敏密钥被清空后可通过撤销修改恢复为脱敏占位符并清除未保存状态', () => {
        frames.clear();
        currentSnapshot = makeSnapshot('"rev-redacted"', {
            openAiApiKey: REDACTED_SECRET_VALUE,
            selectedModel: 'runtime-model',
        });
        render();

        expect(fieldValue('OpenAI API 密钥')).toBe(REDACTED_SECRET_VALUE);
        expect(elements.find(element => element.props.label === '保存服务凭据')?.props.changed).toBe(false);
        expect(elements.find(element => element.props.children === '撤销修改')).toBeUndefined();

        elements.find(element => element.props.label === 'OpenAI API 密钥')
            ?.props.onChange?.({target: {value: ''}});
        render();

        expect(fieldValue('OpenAI API 密钥')).toBe('');
        expect(elements.find(element => element.props.label === '保存服务凭据')?.props.changed).toBe(true);
        const resetButton = elements.find(element => element.props.children === '撤销修改');
        expect(resetButton).toBeDefined();

        resetButton?.props.onClick?.();
        render();

        expect(fieldValue('OpenAI API 密钥')).toBe(REDACTED_SECRET_VALUE);
        expect(elements.find(element => element.props.label === '保存服务凭据')?.props.changed).toBe(false);
        expect(elements.find(element => element.props.children === '撤销修改')).toBeUndefined();
    });

    it('保留脱敏密钥仅修改 Base URL 保存时根据返回是否仍有已选模型展示准确提示', async () => {
        frames.clear();
        currentSnapshot = makeSnapshot('"rev-1"', {
            openAiApiKey: REDACTED_SECRET_VALUE,
            selectedModel: 'runtime-model',
        });
        render();

        elements.find(element => element.props.label === '接口基准地址（Base URL）')
            ?.props.onChange?.({target: {value: 'https://api.example.com/v1'}});
        render();

        hooks.update.mockResolvedValueOnce(makeSnapshot('"rev-2"', {
            openAiApiKey: REDACTED_SECRET_VALUE,
            openAiBaseUrl: 'https://api.example.com/v1',
            selectedModel: 'runtime-model',
        }));
        elements.find(element => element.props.label === '保存服务凭据')?.props.onSave?.();
        await Promise.resolve();
        render();

        const preservedModelNotice = elements.find(element => 'notice' in element.props)?.props.notice;
        expect(preservedModelNotice?.message).toBe('配置已保存');

        elements.find(element => element.props.label === 'OpenAI API 密钥')
            ?.props.onChange?.({target: {value: 'sk-new-secret'}});
        render();

        hooks.update.mockResolvedValueOnce(makeSnapshot('"rev-3"', {
            openAiApiKey: REDACTED_SECRET_VALUE,
            openAiBaseUrl: 'https://api.example.com/v1',
            selectedModel: '',
        }));
        elements.find(element => element.props.label === '保存服务凭据')?.props.onSave?.();
        await Promise.resolve();
        render();

        const clearedModelNotice = elements.find(element => 'notice' in element.props)?.props.notice;
        expect(clearedModelNotice?.message).toBe('服务凭据已保存，请选择模型。');
    });
});
