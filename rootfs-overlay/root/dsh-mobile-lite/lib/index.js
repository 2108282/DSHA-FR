export const name = 'dsh-mobile-lite';
import { applyForHost, restoreForHost, statusForHost } from '../patches/command-menu-focus.mjs';
const CONVERSATION = '@deepseek-ai/dsh-client-ui-conversation';
const PATCH_STATUS_PATH = '/plugins/dsh-mobile-lite/command-menu-focus-status';
const PATCH_ACTION_PATH = '/plugins/dsh-mobile-lite/command-menu-focus';
const headers = {
    'content-type': 'application/json; charset=utf-8',
    'cache-control': 'no-store',
    'x-content-type-options': 'nosniff',
};
export function apply(ctx) {
    // Preserve the existing reconnect-display cache publication; it writes no files.
    ctx.inject(['clientModules'], (scope) => {
        for (const id of [
            '@deepseek-ai/dsh-api-session-controller',
            '@deepseek-ai/dsh-client-ui-session',
            '@deepseek-ai/dsh-client-ui-model-selection',
            '@deepseek-ai/dsh-client-ui-permission-presets',
        ])
            scope.clientModules.rebuilt(id);
    });
    // Focus protection activation only exposes settings endpoints. Never inject on
    // startup, settings reads, module registration or bundle rebuild notifications.
    ctx.inject(['clientModules', 'profileContext', 'webServer'], (scope) => {
        scope.effect(() => {
            let pendingPublication;
            const options = () => {
                const bundlePath = scope.clientModules.clientPath(CONVERSATION);
                if (bundlePath === undefined)
                    throw new Error('会话客户端尚未就绪，请稍后重试。');
                return {
                    installAnchor: scope.profileContext.installAnchor, bundlePath,
                    profileDir: scope.profileContext.dir, home: scope.profileContext.home,
                };
            };
            const status = () => {
                try {
                    const result = statusForHost(options());
                    return pendingPublication === result.enabled
                        ? { ...result, retryEnabled: pendingPublication, message: `${result.message} 资源尚未更新，请点击“重试生效”。` }
                        : result;
                }
                catch (error) {
                    return { state: 'failed', enabled: null, message: error instanceof Error ? error.message : String(error) };
                }
            };
            const removeStatus = scope.webServer.register({
                kind: 'exact', path: PATCH_STATUS_PATH, auth: 'required',
                resource: async () => new Response(JSON.stringify(status()), { headers }),
            });
            let removeAction;
            try {
                removeAction = scope.webServer.register({
                    kind: 'exact', path: PATCH_ACTION_PATH, auth: 'required',
                    handler: async (request, response) => {
                        const send = (code, value) => {
                            response.writeHead(code, headers);
                            response.end(JSON.stringify(value));
                        };
                        if (request.method !== 'POST') {
                            response.writeHead(405, { ...headers, allow: 'POST' });
                            response.end();
                            return;
                        }
                        // A custom header and JSON reject form/navigation CSRF. Also reject
                        // a mismatched browser Origin before consuming the request body.
                        const origin = request.headers.origin;
                        let sameOrigin = origin === undefined;
                        try {
                            if (typeof origin === 'string')
                                sameOrigin = new URL(origin).host === request.headers.host;
                        }
                        catch {
                            sameOrigin = false;
                        }
                        if (!sameOrigin || request.headers['sec-fetch-site'] === 'cross-site'
                            || request.headers['x-dsh-mobile-lite-action'] !== 'focus-protection'
                            || request.headers['content-type']?.toString().split(';')[0].trim() !== 'application/json') {
                            send(403, { message: '请求来源或格式不正确，请从 Mobile Lite 设置操作。' });
                            return;
                        }
                        let enabled;
                        try {
                            const decoder = new TextDecoder();
                            let body = '';
                            let size = 0;
                            for await (const chunk of request) {
                                size += chunk.byteLength;
                                if (size > 128)
                                    throw new Error('Request body too large');
                                body += decoder.decode(chunk, { stream: true });
                            }
                            const value = JSON.parse(body + decoder.decode());
                            if (value === null || typeof value.enabled !== 'boolean'
                                || Object.keys(value).some(key => key !== 'enabled'))
                                throw new Error('Expected enabled boolean');
                            enabled = value.enabled;
                        }
                        catch {
                            send(400, { message: '无法读取开关状态，请重试。' });
                            return;
                        }
                        try {
                            const live = options();
                            if (enabled)
                                applyForHost(live);
                            else
                                restoreForHost(live);
                            const result = statusForHost(live);
                            let message = enabled ? '已注入输入法保护，请刷新页面后使用。' : '已恢复原始文件，请刷新页面后使用。';
                            let retryEnabled;
                            // Every explicit action republishes this Host's cache, including
                            // when another profile already wrote the identical disk bytes.
                            try {
                                if (scope.clientModules.rebuilt(CONVERSATION) === undefined) {
                                    message += ' 客户端尚未就绪，请点击“重试生效”。';
                                    retryEnabled = enabled;
                                }
                            }
                            catch {
                                message += ' 资源发布失败，请点击“重试生效”。';
                                retryEnabled = enabled;
                            }
                            pendingPublication = retryEnabled;
                            send(200, { ...result, message, retryEnabled });
                        }
                        catch (error) {
                            send(409, { ...status(), message: `操作未完成：${error instanceof Error ? error.message : String(error)}` });
                        }
                    },
                });
            }
            catch (error) {
                removeStatus();
                throw error;
            }
            return () => { removeAction(); removeStatus(); };
        }, 'dsh-mobile-lite: manual focus protection settings');
    });
}
