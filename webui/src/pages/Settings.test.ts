import {describe, expect, it} from 'vitest';
import {type MCPServerConfig, parseMcpHeaders, validateMcpServers} from './mcpSettingsValidation';
import {isValidProxyAuthentication, withProxyType} from './proxySettings';

const safeServer = (overrides: Partial<MCPServerConfig> = {}): MCPServerConfig => ({
    name: 'main_server',
    url: 'https://mcp.example.com/v1?tenant=demo',
    headers: {Authorization: 'Bearer token'},
    ...overrides,
});

describe('MCP settings validation', () => {
    it('accepts a safe MCP server with an Authorization header', () => {
        expect(validateMcpServers([safeServer()])).toBe(true);
    });

    it('mirrors the server name and URL constraints', () => {
        expect(validateMcpServers([safeServer({name: '服务'})])).toBe(false);
        expect(validateMcpServers([safeServer({name: 'main server'})])).toBe(false);
        expect(validateMcpServers([safeServer({url: 'HTTPS://mcp.example.com'})])).toBe(false);
        expect(validateMcpServers([safeServer({url: 'https://user:secret@mcp.example.com'})])).toBe(false);
        expect(validateMcpServers([safeServer(), safeServer({name: 'main_server'})])).toBe(false);
    });

    it('rejects route-control headers and non-visible header values', () => {
        expect(validateMcpServers([safeServer({headers: {Host: 'mcp.example.com'}})])).toBe(false);
        expect(validateMcpServers([safeServer({headers: {'X-Test': 'line\r\nbreak'}})])).toBe(false);
        expect(validateMcpServers([safeServer({headers: {'X-Test': '值'}})])).toBe(false);
        expect(validateMcpServers([safeServer({headers: {'X-Test': 'one', 'x-test': 'two'}})])).toBe(false);
    });

    it('requires a JSON object with string values and enforces line-format header bytes', () => {
        expect(parseMcpHeaders('{"Authorization":"Bearer token"}')).toEqual({Authorization: 'Bearer token'});
        expect(parseMcpHeaders('{"Authorization":1}')).toBeNull();
        expect(parseMcpHeaders('[]')).toBeNull();

        const headers = Object.fromEntries(['A', 'B', 'C', 'D'].map(name => [name, 'a'.repeat(4093)]));
        expect(validateMcpServers([safeServer({headers})])).toBe(false);
    });

    it('仅允许已保存同名服务器复用脱敏请求头占位符，新建或改名时拒绝占位符', () => {
        const redactedHeaders = {Authorization: '__TGP_REDACTED__'};
        const savedNames = new Set(['main_server']);

        expect(validateMcpServers([safeServer({headers: redactedHeaders})], savedNames)).toBe(true);
        expect(validateMcpServers([safeServer({name: 'new_server', headers: redactedHeaders})], savedNames)).toBe(false);
        expect(validateMcpServers([safeServer({
            name: 'renamed_server',
            headers: {},
            _headerString: JSON.stringify(redactedHeaders),
        })], savedNames)).toBe(false);
    });
});

describe('proxy settings transitions', () => {
    it('keeps HTTP credentials when switching to SOCKS', () => {
        expect(withProxyType({
            host: 'proxy.example.com',
            port: 1080,
            type: 'HTTP',
            username: 'user',
            password: 'password',
        }, 'SOCKS')).toEqual({
            host: 'proxy.example.com',
            port: 1080,
            type: 'SOCKS',
            username: 'user',
            password: 'password',
        });
    });

    it('keeps SOCKS credentials when switching to HTTP', () => {
        expect(withProxyType({
            host: 'proxy.example.com',
            port: 8080,
            type: 'SOCKS',
            username: 'user',
            password: 'password',
        }, 'HTTP').username).toBe('user');
    });

    it('mirrors backend authentication pairing before saving', () => {
        const proxy = {
            host: 'proxy.example.com',
            port: 8080,
            type: 'HTTP' as const,
            username: 'user',
            password: 'password',
        };
        expect(isValidProxyAuthentication(proxy)).toBe(true);
        expect(isValidProxyAuthentication({...proxy, password: null})).toBe(false);
        expect(isValidProxyAuthentication({...proxy, username: ' ', password: 'password'})).toBe(false);
        expect(isValidProxyAuthentication({...proxy, type: 'SOCKS'})).toBe(true);
        expect(isValidProxyAuthentication(withProxyType(proxy, 'SOCKS'))).toBe(true);
    });

    it('enforces SOCKS credential pairing and Latin-1 byte limits', () => {
        const proxy = {
            host: 'proxy.example.com', port: 1080, type: 'SOCKS' as const,
            username: 'u', password: 'p',
        };
        expect(isValidProxyAuthentication({...proxy, username: null, password: null})).toBe(true);
        expect(isValidProxyAuthentication({...proxy, username: null})).toBe(false);
        expect(isValidProxyAuthentication({...proxy, password: null})).toBe(false);
        expect(isValidProxyAuthentication({...proxy, username: ' '})).toBe(false);
        expect(isValidProxyAuthentication({...proxy, password: ''})).toBe(false);
        expect(isValidProxyAuthentication({...proxy, username: 'é'.repeat(255), password: 'ÿ'.repeat(255)})).toBe(true);
        for (const invalid of ['u'.repeat(256), '中文', '\u0100', '🔑']) {
            expect(isValidProxyAuthentication({...proxy, username: invalid})).toBe(false);
            expect(isValidProxyAuthentication({...proxy, password: invalid})).toBe(false);
        }
        expect(isValidProxyAuthentication({...proxy, type: 'HTTP', username: 'u'.repeat(512), password: '中文'})).toBe(true);
    });
});
