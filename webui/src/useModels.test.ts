import type {Dispatch, SetStateAction} from 'react';
import {beforeEach, describe, expect, it, vi} from 'vitest';
import {type AppSettings, DEFAULT_AI_SETTINGS, REDACTED_SECRET_VALUE} from './settings';
import {type ModelList, useModels} from './useModels';

const hooks = vi.hoisted(() => ({
    values: [] as unknown[],
    cursor: 0,
    effectDeps: undefined as readonly unknown[] | undefined,
    cleanup: undefined as (() => void) | undefined,
    get: vi.fn(),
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
    useEffect: (effect: () => void | (() => void), deps?: readonly unknown[]) => {
        const changed = !hooks.effectDeps || !deps || deps.length !== hooks.effectDeps.length
            || deps.some((dep, index) => !Object.is(dep, hooks.effectDeps![index]));
        if (changed) {
            hooks.cleanup?.();
            hooks.effectDeps = deps;
            hooks.cleanup = effect() ?? undefined;
        }
    },
}));

vi.mock('./api', () => ({
    default: {
        get: hooks.get,
    },
}));

const makeSettings = (overrides?: Partial<NonNullable<AppSettings['ai']>>): AppSettings => ({
    telegramToken: REDACTED_SECRET_VALUE,
    chatId: '42',
    proxy: null,
    ai: {
        ...DEFAULT_AI_SETTINGS,
        provider: 'OPENAI',
        openAiApiKey: REDACTED_SECRET_VALUE,
        selectedModel: '',
        ...overrides,
    },
});

function ModelHarness(props: { settings: AppSettings; reloadEpoch: number }) {
    return useModels(props.settings, props.reloadEpoch);
}

const renderModels = (settings: AppSettings, reloadEpoch: number) => {
    hooks.cursor = 0;
    return ModelHarness({settings, reloadEpoch});
};

describe('useModels 脱敏凭据轮换与模型刷新', () => {
    beforeEach(() => {
        hooks.values = [];
        hooks.cursor = 0;
        hooks.effectDeps = undefined;
        hooks.cleanup = undefined;
        vi.resetAllMocks();
    });

    it('轮换同为脱敏回显的密钥使 reloadEpoch 递增时立即清空旧连接的 currentModel，而手动 refresh 保留当前模型', async () => {
        let resolveFirst!: (value: { data: ModelList }) => void;
        hooks.get.mockImplementationOnce(() => new Promise(resolve => {
            resolveFirst = resolve;
        }));

        const settings = makeSettings();
        const initial = renderModels(settings, 0);
        expect(initial.configured).toBe(true);
        expect(initial.loading).toBe(true);
        expect(hooks.get).toHaveBeenCalledTimes(1);

        resolveFirst({
            data: {
                provider: 'OPENAI',
                availableModels: ['gpt-4.1', 'gpt-4o-mini'],
                currentModel: 'gpt-4.1',
            },
        });
        await Promise.resolve();

        const loaded = renderModels(settings, 0);
        expect(loaded.loading).toBe(false);
        expect(loaded.currentModel).toBe('gpt-4.1');

        // 手动 refresh 期间连接未变，仍保留同连接的 currentModel。
        let rejectRefresh!: (reason?: unknown) => void;
        hooks.get.mockImplementationOnce(() => new Promise((_, reject) => {
            rejectRefresh = reject;
        }));
        loaded.refresh();
        const refreshing = renderModels(settings, 0);
        expect(refreshing.loading).toBe(true);
        expect(refreshing.currentModel).toBe('gpt-4.1');

        rejectRefresh({response: {status: 504}});
        await Promise.resolve();
        await Promise.resolve();
        const afterRefreshTimeout = renderModels(settings, 0);
        expect(afterRefreshTimeout.currentModel).toBe('gpt-4.1');

        // 保存新密钥后回显仍为 REDACTED_SECRET_VALUE，reloadEpoch 递增表示连接已变更，不应沿用旧账号的 currentModel。
        hooks.get.mockImplementationOnce(() => new Promise(() => undefined));
        const afterKeyRotation = renderModels(settings, 1);
        expect(afterKeyRotation.loading).toBe(true);
        expect(afterKeyRotation.currentModel).toBeNull();
    });
});
