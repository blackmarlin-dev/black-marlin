/** How a route is called, from the app's metadata. */
export interface RouteDef {
    method: "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE";
    path: string;
    /** Parameters by name, and where each goes. */
    params: Record<string, "path" | "query" | "header">;
    /** How the body is sent, if the route takes one. */
    body?: "json" | "form" | "multipart";
    /** What comes back: JSON, nothing, a file, text, JSON that's null on 404, or server-sent events. */
    returns: "json" | "void" | "blob" | "text" | "optional" | "events";
    /** An @Idempotent route: each call gets an Idempotency-Key, which retries reuse. */
    idempotent?: boolean;
    /** Checks the body before it's sent. */
    validate?: (value: unknown) => Validation;
    /** Cache tags this GET route reads, from `@Reads` (ADR 0043). */
    reads?: readonly string[];
    /** Cache tags this route changes, from `@Changes`. */
    changes?: readonly string[];
}
/**
 * What a cache needs to hear from the client: each change that succeeded, to refresh what it
 * affects, and when the signed-in user changed, to forget what belonged to the last one.
 * `createCache()` and `tanstack(queryClient)` are cache links.
 */
export interface CacheLink {
    changed(route: RouteDef, args: Record<string, unknown>, data: unknown): void;
    reset(): void;
    /** Called once by the client it's given to, so a cache can check its saved data's API and send saved changes. */
    attach?(client: Client): void;
}
/** A query's options in TanStack Query's shape, from `call.options(args)`. */
export interface TanstackOptions<R> {
    queryKey: readonly unknown[];
    queryFn: (context: {
        signal: AbortSignal;
    }) => Promise<R>;
    meta: {
        path: string;
        reads: readonly string[];
    };
}
/** The fields that failed a check, each with its message, as `ApiError.fields` has them. */
export type Validation = {
    ok: true;
} | {
    ok: false;
    fields: Record<string, string>;
};
/** What a device declares about itself, for an app with devices (ADR 0059). Each field is optional. */
export interface DeviceInfo {
    platform?: string;
    browser?: string;
    os?: string;
    osVersion?: string;
    appVersion?: string;
    model?: string;
    manufacturer?: string;
    screen?: string;
    timezone?: string;
    language?: string;
    biometrics?: boolean;
    emulator?: boolean;
    rooted?: boolean;
}
/** How the client identifies the device to an app with devices. */
export interface DeviceOptions {
    /** Where the device's key is kept: localStorage by default, memory where there's none. In React Native, AsyncStorage. */
    storage?: {
        getItem(key: string): string | null | undefined | Promise<string | null | undefined>;
        setItem(key: string, value: string): unknown;
    };
    /** The app's version, such as "2.4.0". */
    appVersion?: string;
    /** Details only native code knows, such as from react-native-device-info, over what the client finds itself. */
    info?: () => DeviceInfo | Promise<DeviceInfo>;
}
export interface ClientOptions {
    /** The API's address, such as `https://api.example.com`. */
    baseUrl: string;
    /** Adds credentials to requests, and recovers when they're refused. */
    auth?: Auth;
    /** Headers for every request, or a function that gives them. */
    headers?: Record<string, string> | (() => Record<string, string> | Promise<Record<string, string>>);
    /** Retries of a call that's safe to repeat, after a network error, 429, 502, 503 or 504. Default 2. */
    retries?: number;
    /** Milliseconds before a call is abandoned, per attempt. Default 30000. */
    timeout?: number;
    /** Check request bodies against the server's constraints before sending them. Default true. */
    validate?: boolean;
    /** Changes or replaces each request before it's sent. */
    onRequest?: (request: Request) => Request | void | Promise<Request | void>;
    /** Sees each response, for logging or metrics. */
    onResponse?: (response: Response, request: Request) => void | Promise<void>;
    /**
     * Sees each call that fails, once, after its retries: one place to show a message, sign out,
     * or report errors. The call still fails with the same error.
     */
    onError?: (error: ApiError, call: {
        method: string;
        path: string;
    }) => void | Promise<void>;
    /**
     * Called once when the server's API differs from the one this client was generated for (its
     * `Marlin-Api` header). Calls still go ahead. Default: one console warning.
     */
    onStaleApi?: (api: {
        client: string;
        server: string;
    }) => void;
    /** The fetch to use. Default: the global one. */
    fetch?: typeof fetch;
    /** A cache to keep current: `createCache()`, or `tanstack(queryClient)` for TanStack Query. */
    cache?: CacheLink;
    /**
     * How an app with devices (`marlin add devices`) knows this device: a random key kept in
     * `storage`, sent on every request, and what the device declares about itself, sent once per
     * page load or app start. `false` sends neither. Clients of apps without devices ignore it.
     */
    device?: DeviceOptions | false;
}
export interface CallOptions {
    signal?: AbortSignal;
    timeout?: number;
    retries?: number;
    headers?: Record<string, string>;
    validate?: boolean;
    /** false: don't add the client's credentials, such as when refreshing them. Default true. */
    auth?: boolean;
    /** false: a refused call fails at once, without the auth refreshing or stepping up. Default true. */
    recover?: boolean;
}
/** Credentials for requests, such as `bearer(token)` or the generated `tokens()` and `session()`. */
export interface Auth {
    /** Adds credentials to a request about to be sent. */
    apply(headers: Headers, method: string): void | Promise<void>;
    /** Whether requests carry cookies. */
    credentials?: RequestCredentials;
    /**
     * Called with a refused response (401 or 403) and the request that got it. Return true to send
     * the request again, such as after refreshing a token.
     */
    recover?(response: Response, problem: Problem, request: Request): Promise<boolean>;
    /** Sees every response. */
    observe?(response: Response): void;
    /** Sees what each call that succeeded returned, such as tokens or a CSRF token to keep. */
    received?(data: unknown, route: RouteDef): void | Promise<void>;
    /** Called once with the client that uses it, for calls of its own such as refreshing. */
    attach?(client: Client): void;
}
/** Sends `Authorization: Bearer <token>`, with a fixed token or one read on each request. */
export declare function bearer(token: string | (() => string | null | undefined | Promise<string | null | undefined>)): Auth;
/** An RFC 9457 problem document, as the server answers errors. */
export interface Problem {
    type?: string;
    title?: string;
    status?: number;
    detail?: string;
    errors?: {
        field: string;
        message: string;
    }[];
    [extension: string]: unknown;
}
/**
 * An error a route declares, from the generated `errors`: its status, and its problem type or
 * title when it has one.
 */
export interface DeclaredError {
    readonly status: number;
    readonly type?: string;
    readonly title?: string;
}
/**
 * A call that failed: the server answered an error (`status` and its problem document), the
 * body failed its checks before sending (400, with `fields`), or the server couldn't be reached
 * (status 0, with `cause`).
 */
export declare class ApiError extends Error {
    readonly status: number;
    readonly title: string;
    readonly detail: string | undefined;
    readonly type: string | undefined;
    readonly problem: Problem;
    /** Each invalid field and its message, such as `fields.email`. */
    readonly fields: Record<string, string>;
    /** The response, when the server answered. */
    readonly response: Response | undefined;
    constructor(status: number, problem: Problem, response?: Response, cause?: unknown);
    /**
     * Whether `error` is an ApiError: with `status` when one is given, or matching a declared error,
     * such as `ApiError.is(error, errors.OrderNotFound)`, by status and its type or title.
     */
    static is(error: unknown, status?: number | DeclaredError): error is ApiError;
}
/** How a call ended, from `.result()`: `data` when `ok`, `error` when not. */
export type Result<T> = {
    ok: true;
    data: T;
    error: null;
    status: number;
    response: Response;
} | {
    ok: false;
    data: null;
    error: ApiError;
    status: number;
    response: Response | undefined;
};
/**
 * A call on its way: await it for the data, which throws an ApiError when the call fails, or
 * await `.result()` for `{ ok, data, error, status, response }`, which doesn't throw.
 */
export interface Pending<T> extends Promise<T> {
    result(): Promise<Result<T>>;
}
/** A file for a form: a File or Blob in browsers, or `{ uri, name, type }` in React Native. */
export type Upload = Blob | {
    uri: string;
    name: string;
    type: string;
};
/** One server-sent event: its name (`message` when the server gave none), id and data. */
export interface ServerEvent<T = unknown> {
    name: string;
    /** The event's id, which a reconnect sends back as Last-Event-ID so the server can resume. */
    id: string | undefined;
    /** The data, parsed as JSON when it is JSON, otherwise the text. */
    data: T;
    /** The data as the server sent it. */
    text: string;
}
/** What an event stream calls as it runs. */
export interface EventHandlers<T = unknown> {
    /** Each event, as it arrives. */
    onEvent(event: ServerEvent<T>): void;
    /** The stream is open, the first time and after each reconnect. */
    onOpen?(): void;
    /**
     * A connection failed or ended. `retrying` says whether the client will connect again; it
     * stops for good on a refusal, such as 401, 403 or 404, which reconnecting won't fix.
     */
    onError?(error: ApiError, retrying: boolean): void;
}
export interface EventOptions {
    signal?: AbortSignal;
    headers?: Record<string, string>;
    /** Resume after this event id, as if reconnecting. */
    lastEventId?: string;
    /** Milliseconds to wait before reconnecting, until the server sets its own. Default 3000. */
    retry?: number;
    /** Milliseconds to wait for the stream to open, per attempt. Default: the client's timeout. */
    timeout?: number;
}
/** A running event stream. */
export interface EventSubscription {
    /** Stops the stream; it doesn't reconnect. */
    close(): void;
    /** The id of the last event received. */
    readonly lastEventId: string | undefined;
    /** Settles when the stream has stopped, after close() or a refusal. */
    readonly closed: Promise<void>;
}
/** One page of a keyset-paged route. */
export interface Slice<T> {
    items: T[];
    next: string | null;
}
/** Sends calls for a generated client. */
export declare class Client {
    readonly options: ClientOptions;
    private readonly base;
    /** The fingerprint of the API this client was generated for, if it knows it. */
    readonly fingerprint: string | undefined;
    private staleSeen;
    private readonly devices;
    private deviceKey;
    private deviceInfo;
    constructor(options: ClientOptions, api?: string, features?: {
        devices?: boolean;
    });
    /** Adds the device's key, and on the first request its details, for an app with devices. */
    private deviceHeaders;
    /** Tells, once, when the server's API isn't the one this client was generated for. */
    private checkApi;
    call(route: RouteDef, args: Record<string, unknown> | undefined, options?: CallOptions): Pending<unknown>;
    private exchange;
    /**
     * Opens a route's server-sent events with fetch, so the client's headers and credentials go
     * with it, and reconnects when the connection drops, sending Last-Event-ID.
     */
    events(route: RouteDef, args: Record<string, unknown> | undefined, handlers: EventHandlers, options?: EventOptions): EventSubscription;
    private readonly live;
    /**
     * Opens a WebSocket (ADR 0069) with typed messages both ways. It reconnects when the
     * connection drops, getting a fresh ticket from POST /_marlin/socket-ticket each time when the
     * client signs in, since a browser can't send headers with a WebSocket.
     */
    socket(def: SocketDef, args?: Record<string, unknown>, options?: SocketOptions): Socket<any, any, string>;
    /** A socket's address, ws: or wss:, with its query values and a ticket. */
    socketUrl(def: SocketDef, args?: Record<string, unknown>, ticket?: string): string;
    /** A single-use ticket for the signed-in caller, or undefined when nobody is signed in. */
    socketTicket(): Promise<string | undefined>;
    /**
     * The signed-in user changed: a cache forgets what it held, which was the last user's. The
     * generated tokens() and session() call it on signing in and out.
     */
    identityChanged(): void;
    private tellCache;
    /** Every page of a keyset-paged route, following `next` until there's none. */
    pages<T>(route: RouteDef, args: Record<string, unknown> | undefined, options?: CallOptions): AsyncGenerator<Slice<T>>;
    /** The address of a route with these arguments, plus `query`, such as for a link to open. */
    href(route: RouteDef, args?: Record<string, unknown>, query?: Record<string, string>): string;
    private url;
    private send;
}
/** A socket as the generated table describes it. */
export interface SocketDef {
    path: string;
    /** The query values its @OnOpen reads: true when required. */
    query: Record<string, boolean>;
    /** A @Presence socket's statuses (empty for any); absent without presence. */
    presence?: readonly string[];
}
export type SocketState = "connecting" | "open" | "reconnecting" | "closed";
export interface SocketOptions {
    /** Connect again when the connection drops. Default true. */
    reconnect?: boolean;
    /** Closes the socket when aborted, as close() does. */
    signal?: AbortSignal;
    /** The WebSocket class to use where there's no global one. */
    WebSocket?: typeof WebSocket;
}
/** Sent when a message failed, such as invalid data; the connection stays open. */
export interface SocketError {
    replyTo: string | null;
    status: number;
    message: string;
    errors?: {
        field: string;
        message: string;
    }[];
}
/** What every socket can send. */
export interface SocketMessages {
    error: SocketError;
}
/** One account in a room of a @Presence socket. */
export interface PresenceMember {
    subject: string;
    status: string;
    since: string;
}
/** What a @Presence socket sends about its rooms. */
export interface PresenceMessages {
    "presence.state": {
        room: string;
        members: PresenceMember[];
    };
    "presence.joined": {
        room: string;
        subject: string;
        status: string;
        since: string;
    };
    "presence.left": {
        room: string;
        subject: string;
    };
    "presence.status": {
        room: string;
        subject: string;
        status: string;
    };
}
/** Who is in the socket's rooms, kept up to date from the presence messages. */
export interface SocketPresence<Status extends string = string> {
    /** A room's members, earliest first. Without a room: the only room's, or none. */
    members(room?: string): PresenceMember[];
    /** The rooms the socket has members for. */
    rooms(): string[];
    /** Runs `handler` when a room's members or their statuses change. */
    onChange(handler: (room: string, members: PresenceMember[]) => void): () => void;
    /** Sets the signed-in account's status, on every connection it has. */
    setStatus(status: Status): void;
}
/** An open socket. Messages sent while it (re)connects wait and go once it's open. */
export interface Socket<In, Out, Status extends string = string> {
    readonly state: SocketState;
    /** Sends `{"type": type, "data": data}`. */
    send<K extends keyof Out & string>(type: K, ...data: undefined extends Out[K] ? [data?: Out[K]] : [data: Out[K]]): void;
    /** Runs `handler` with each message of `type`; returns a function that stops it. */
    on<K extends keyof In & string>(type: K, handler: (data: In[K]) => void): () => void;
    /** Sends a frame as it is, for a socket with a protocol of its own. */
    sendRaw(data: string | ArrayBuffer | Blob): void;
    /** Runs `handler` with each frame that isn't a JSON envelope. */
    onRaw(handler: (data: string | ArrayBuffer) => void): () => void;
    onState(handler: (state: SocketState) => void): () => void;
    /** The socket stopped for good: close(), a refusal, or a close reconnecting won't fix. */
    onClose(handler: (code: number, reason: string) => void): () => void;
    close(code?: number, reason?: string): void;
    readonly presence: SocketPresence<Status>;
}
/** Options for `api.chat.live()`. */
export interface ChatLiveOptions {
    /** Where an earlier session's sync ended, as `onCursor` gave it; without it, the first sync gets every conversation. */
    cursor?: string;
    /** Runs with each new cursor, such as to keep it in localStorage for the next session. */
    onCursor?: (cursor: string) => void;
    /** Tells the server this device has each message as it arrives, which moves the sender's tick. Default true. */
    deliver?: boolean;
    /** Runs when a sync fails; it's tried again on the next reconnect or sync(). Default: console.error. */
    onError?: (error: unknown) => void;
    /** Options for the socket underneath. */
    socket?: SocketOptions;
}
/** What chatLive reads of a sync answer. */
interface ChatSyncShape {
    conversations: {
        id: string;
        lastSeq: number;
        deliveredUpTo: number;
        left: boolean;
    }[];
    messages: {
        conversationId: string;
        seq: number;
    }[];
    cursor: string;
    more: boolean;
}
/** The chat socket, with delivered receipts, joining new conversations and catching up after a reconnect done for you. */
export interface ChatLive<S, Sync> {
    /** The socket: `on("message.new", ...)`, `send("send", ...)`, `presence`. */
    readonly socket: S;
    /** Runs `handler` with each page of a sync: on connecting, after each reconnect, and from `sync()`. */
    onSync(handler: (sync: Sync) => void): () => void;
    /** Catches up now, page by page; resolves once every page is in. */
    sync(): Promise<void>;
    /** The account has read the conversation up to `seq`: call it while the conversation is on screen. */
    read(conversationId: string, seq: number): void;
    /** Where the last sync ended. */
    readonly cursor: string | undefined;
    /** Closes the socket. */
    close(): void;
}
/** Called by the generated `api.chat.live()` with the chat socket and the sync call. */
export declare function chatLive<S extends Socket<any, any, any>, Sync extends ChatSyncShape>(socket: S, syncCall: (args: {
    since?: string;
}) => PromiseLike<Sync>, options?: ChatLiveOptions): ChatLive<S, Sync>;
/** Where tokens are kept: localStorage, sessionStorage, AsyncStorage, or memory (the default). */
export interface TokenStore {
    getItem(key: string): string | null | Promise<string | null>;
    setItem(key: string, value: string): void | Promise<void>;
    removeItem(key: string): void | Promise<void>;
}
/** Keeps tokens in memory only: signed out when the page or app reloads. */
export declare function memoryStore(): TokenStore;
/**
 * Asked for a code when a route needs a recent second factor. Resolve with the method and the code
 * the user typed, or null to give up (the call then fails with its 401). After a wrong code it's
 * asked again with `error`.
 */
export type StepUp = (challenge: {
    problem: Problem;
    /** Seconds since the last second factor that the route accepts, from WWW-Authenticate. */
    maxAge?: number;
    /** Why the last code didn't work. */
    error?: ApiError;
}) => Promise<{
    method: string;
    code: string;
} | null | undefined>;
export interface TokensOptions {
    /** Where to keep the tokens. Default: memory. */
    store?: TokenStore;
    /** The key in the store. Default "marlin.tokens". */
    key?: string;
    /** Called when the client signs out: by signOut(), or because the refresh token stopped working. */
    onSignedOut?: () => void;
    /** Called for a code when a route needs a recent second factor. */
    onStepUp?: StepUp;
}
export interface SessionOptions {
    /** Called when the session ends: by signOut(), or a 401 after being signed in. */
    onSignedOut?: () => void;
    /** Called for a code when a route needs a recent second factor. */
    onStepUp?: StepUp;
}
export interface TokenAuth extends Auth {
    /** Whether tokens are kept. */
    signedIn(): Promise<boolean>;
    /** Ends the refresh token on the server, then forgets the tokens. */
    signOut(): Promise<void>;
}
export interface SessionAuth extends Auth {
    /** Ends the session on the server, which deletes the cookie. */
    signOut(): Promise<void>;
}
/** The app's sign-in routes, found in its metadata. */
export interface AuthRoutes {
    refresh?: RouteDef;
    signOut?: RouteDef;
    stepUp?: RouteDef;
    csrf?: RouteDef;
    endSession?: RouteDef;
}
/**
 * Bearer tokens from any call that returns them (sign-in, a second factor, refresh, step-up, an
 * OAuth2 exchange), refreshed before they expire and after a 401. Concurrent calls wait for one
 * refresh; in browsers, so do other tabs (Web Locks), because refresh tokens are single-use.
 */
export declare function tokenAuth(routes: AuthRoutes, options?: TokensOptions): TokenAuth;
/**
 * A session cookie, for a browser on the API's site (or with CORS credentials): cookies are sent,
 * and the CSRF token from the session routes goes with each request that changes things. After a
 * reload it's read again from the session route.
 */
export declare function sessionAuth(routes: AuthRoutes, options?: SessionOptions): SessionAuth;
/** One constraint of a field, as the metadata records it. */
export type Check = {
    check: "NotNull" | "NotBlank" | "NotEmpty" | "Email" | "Positive" | "PositiveOrZero";
    message?: string;
} | {
    check: "Size";
    min?: number;
    max?: number;
    message?: string;
} | {
    check: "Min" | "Max";
    value: number;
    message?: string;
} | {
    check: "Pattern";
    regexp: string;
    message?: string;
};
/** Adds a message to `out` for each check `value` fails, under `field`, as the server's validator does. */
export declare function check(out: Record<string, string>, field: string, value: unknown, checks: Check[]): void;
/** Joins a path and a field the way the server names nested fields: `items[0].name`. */
export declare function at(path: string, field: string | number): string;
export {};
