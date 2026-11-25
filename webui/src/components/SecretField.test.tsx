import type {Dispatch, ReactElement, ReactNode, SetStateAction} from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {beforeEach, describe, expect, it, vi} from 'vitest';
import {REDACTED_SECRET_VALUE} from '../settings';
import SecretField from './SecretField';

const hooks = vi.hoisted(() => ({
    values: [] as unknown[],
    cursor: 0,
}));

vi.mock('react', async importOriginal => ({
    ...await importOriginal<typeof import('react')>(),
    useState: <T, >(initial: T): [T, Dispatch<SetStateAction<T>>] => {
        const index = hooks.cursor++;
        if (!(index in hooks.values)) hooks.values[index] = initial;
        return [hooks.values[index] as T, value => {
            hooks.values[index] = typeof value === 'function'
                ? (value as (previous: T) => T)(hooks.values[index] as T)
                : value;
        }];
    },
}));

interface ElementProps {
    children?: ReactNode;
    'aria-label'?: string;
    onClick?: () => void;
    slotProps?: {
        input?: {
            endAdornment?: ReactNode;
        };
    };
}

const collectElements = (node: ReactNode): ReactElement<ElementProps>[] => {
    if (Array.isArray(node)) return node.flatMap(collectElements);
    if (!node || typeof node !== 'object' || !('props' in node)) return [];
    const element = node as ReactElement<ElementProps>;
    const adornment = element.props.slotProps?.input?.endAdornment;
    return [element, ...collectElements(adornment), ...collectElements(element.props.children)];
};

describe('SecretField 脱敏态与普通态交互', () => {
    beforeEach(() => {
        hooks.values = [];
        hooks.cursor = 0;
    });

    it('处于服务端脱敏占位态时不向 DOM 输出占位符文本，隐藏显示按钮并提供一键清空', () => {
        const onChange = vi.fn();
        const markup = renderToStaticMarkup(
            <SecretField label="Telegram Bot 令牌" value={REDACTED_SECRET_VALUE} onChange={onChange}/>
        );

        expect(markup).not.toContain(REDACTED_SECRET_VALUE);
        expect(markup).toContain('placeholder="已保存密钥（不回显；直接输入新值可替换）"');
        expect(markup).toContain('aria-label="清空Telegram Bot 令牌"');
        expect(markup).not.toContain('aria-label="显示Telegram Bot 令牌"');

        hooks.cursor = 0;
        const tree = SecretField({label: 'Telegram Bot 令牌', value: REDACTED_SECRET_VALUE, onChange});
        const clearButton = collectElements(tree).find(
            element => element.props['aria-label'] === '清空Telegram Bot 令牌'
        );
        expect(clearButton).toBeDefined();
        clearButton?.props.onClick?.();
        expect(onChange).toHaveBeenCalledWith(expect.objectContaining({target: {value: ''}}));
    });

    it('为空或输入新密钥时正常回显输入值并提供显示切换按钮', () => {
        const markup = renderToStaticMarkup(
            <SecretField label="OpenAI API 密钥" value="sk-new-input" onChange={vi.fn()}/>
        );

        expect(markup).toContain('value="sk-new-input"');
        expect(markup).toContain('type="password"');
        expect(markup).toContain('aria-label="显示OpenAI API 密钥"');
        expect(markup).not.toContain('aria-label="清空OpenAI API 密钥"');

        hooks.cursor = 0;
        const toggle = collectElements(SecretField({label: 'OpenAI API 密钥', value: 'sk-new-input'})).find(
            element => element.props['aria-label'] === '显示OpenAI API 密钥'
        );
        toggle?.props.onClick?.();

        hooks.cursor = 0;
        const visibleTree = SecretField({label: 'OpenAI API 密钥', value: 'sk-new-input'});
        expect((visibleTree as ReactElement<{ type?: string }>).props.type).toBe('text');
    });
});
