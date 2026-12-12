export declare const name = "dsh-mobile-lite";
interface ClientModules {
    clientPath(id: string): string | undefined;
    rebuilt(id: string): string | undefined;
}
interface ProfileContext {
    installAnchor: string;
    dir: string;
    home: string;
}
interface ActionRequest extends AsyncIterable<Uint8Array> {
    method?: string;
    headers: Record<string, string | string[] | undefined>;
}
interface ActionResponse {
    writeHead(status: number, headers: Record<string, string>): void;
    end(body?: string): void;
}
interface WebServer {
    register(route: {
        kind: 'exact';
        path: string;
        auth: 'required';
        resource: () => Response | Promise<Response>;
    } | {
        kind: 'exact';
        path: string;
        auth: 'required';
        handler: (request: ActionRequest, response: ActionResponse) => Promise<void>;
    }): () => void;
}
interface HostScope {
    clientModules: ClientModules;
    profileContext: ProfileContext;
    webServer: WebServer;
    effect(callback: () => void | (() => void), label?: string): unknown;
}
interface HostContext {
    inject(keys: string[], install: (scope: HostScope) => void): unknown;
}
export declare function apply(ctx: HostContext): void;
export {};
