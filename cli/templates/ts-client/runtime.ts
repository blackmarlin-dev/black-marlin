// The runtime of a client written by `marlin ts-client`: requests, errors, retries, idempotency
// keys, forms and paging. It's the same in every generated client; don't edit it.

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
  queryFn: (context: { signal: AbortSignal }) => Promise<R>;
  meta: { path: string; reads: readonly string[] };
}

/** The fields that failed a check, each with its message, as `ApiError.fields` has them. */
export type Validation = { ok: true } | { ok: false; fields: Record<string, string> };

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
  onError?: (error: ApiError, call: { method: string; path: string }) => void | Promise<void>;
  /**
   * Called once when the server's API differs from the one this client was generated for (its
   * `Marlin-Api` header). Calls still go ahead. Default: one console warning.
   */
  onStaleApi?: (api: { client: string; server: string }) => void;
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
export function bearer(token: string | (() => string | null | undefined | Promise<string | null | undefined>)): Auth {
  return {
    async apply(headers) {
      const value = typeof token === "function" ? await token() : token;
      if (value) headers.set("Authorization", `Bearer ${value}`);
    },
  };
}

/** An RFC 9457 problem document, as the server answers errors. */
export interface Problem {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  errors?: { field: string; message: string }[];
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
export class ApiError extends Error {
  readonly status: number;
  readonly title: string;
  readonly detail: string | undefined;
  readonly type: string | undefined;
  readonly problem: Problem;
  /** Each invalid field and its message, such as `fields.email`. */
  readonly fields: Record<string, string>;
  /** The response, when the server answered. */
  readonly response: Response | undefined;

  constructor(status: number, problem: Problem, response?: Response, cause?: unknown) {
    const title = problem.title ?? (status === 0 ? "The server couldn't be reached" : `HTTP ${status}`);
    super(problem.detail ? `${title}: ${problem.detail}` : title, cause === undefined ? undefined : { cause });
    this.name = "ApiError";
    this.status = status;
    this.title = title;
    this.detail = problem.detail;
    this.type = problem.type;
    this.problem = problem;
    this.response = response;
    const fields: Record<string, string> = {};
    for (const e of problem.errors ?? []) {
      if (!(e.field in fields)) fields[e.field] = e.message;
    }
    this.fields = fields;
  }

  /**
   * Whether `error` is an ApiError: with `status` when one is given, or matching a declared error,
   * such as `ApiError.is(error, errors.OrderNotFound)`, by status and its type or title.
   */
  static is(error: unknown, status?: number | DeclaredError): error is ApiError {
    if (!(error instanceof ApiError)) return false;
    if (status === undefined) return true;
    if (typeof status === "number") return error.status === status;
    return error.status === status.status
      && (status.type === undefined || error.type === status.type)
      && (status.title === undefined || error.title === status.title);
  }
}

/** How a call ended, from `.result()`: `data` when `ok`, `error` when not. */
export type Result<T> =
  | { ok: true; data: T; error: null; status: number; response: Response }
  | { ok: false; data: null; error: ApiError; status: number; response: Response | undefined };

/**
 * A call on its way: await it for the data, which throws an ApiError when the call fails, or
 * await `.result()` for `{ ok, data, error, status, response }`, which doesn't throw.
 */
export interface Pending<T> extends Promise<T> {
  result(): Promise<Result<T>>;
}

function pending<T>(exchange: Promise<{ data: T; response: Response | undefined }>): Pending<T> {
  const data = exchange.then((r) => r.data);
  // A call used only through result() shouldn't report its error as unhandled.
  data.catch(() => {});
  return Object.assign(data, {
    result: (): Promise<Result<T>> => exchange.then(
      (r) => ({ ok: true as const, data: r.data, error: null, status: r.response?.status ?? 200, response: r.response as Response }),
      (e) => {
        if (!(e instanceof ApiError)) throw e;
        return { ok: false as const, data: null, error: e, status: e.status, response: e.response };
      },
    ),
  });
}

/** A file for a form: a File or Blob in browsers, or `{ uri, name, type }` in React Native. */
export type Upload = Blob | { uri: string; name: string; type: string };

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

const RETRIED = new Set([429, 502, 503, 504]);

/** Sends calls for a generated client. */
export class Client {
  readonly options: ClientOptions;
  private readonly base: string;
  /** The fingerprint of the API this client was generated for, if it knows it. */
  readonly fingerprint: string | undefined;
  private staleSeen = false;
  // For an app with devices (ADR 0059): the device's key, and its details until they're sent.
  private readonly devices: boolean;
  private deviceKey: Promise<string> | null = null;
  private deviceInfo: Promise<string | null> | null = null;

  constructor(options: ClientOptions, api?: string, features: { devices?: boolean } = {}) {
    if (!options || !options.baseUrl) {
      throw new TypeError("createClient needs a baseUrl, such as createClient({ baseUrl: \"https://api.example.com\" }).");
    }
    this.options = options;
    this.base = options.baseUrl.replace(/\/+$/, "");
    this.fingerprint = api;
    this.devices = features.devices === true && options.device !== false;
    options.auth?.attach?.(this);
    options.cache?.attach?.(this);
  }

  /** Adds the device's key, and on the first request its details, for an app with devices. */
  private async deviceHeaders(h: Headers): Promise<void> {
    const device = this.options.device || {};
    this.deviceKey ??= deviceKey(device.storage);
    h.set("X-Device-Id", await this.deviceKey);
    if (!this.deviceInfo) {
      this.deviceInfo = (async () => {
        const info: DeviceInfo = { ...browserDevice(), ...(device.appVersion ? { appVersion: device.appVersion } : {}) };
        try {
          Object.assign(info, await device.info?.());
        } catch {
          // The app's own details failed: send what the client found.
        }
        return base64url(new TextEncoder().encode(JSON.stringify(info)));
      })();
      const details = await this.deviceInfo;
      if (details) h.set("X-Marlin-Device", details);
    }
  }

  /** Tells, once, when the server's API isn't the one this client was generated for. */
  private checkApi(response: Response): void {
    const server = response.headers.get("Marlin-Api");
    if (this.staleSeen || !this.fingerprint || !server || server === this.fingerprint) return;
    this.staleSeen = true;
    const api = { client: this.fingerprint, server };
    if (this.options.onStaleApi) {
      this.options.onStaleApi(api);
    } else {
      console.warn(`The API has changed since this client was generated (client ${api.client}, server ${api.server}). ` +
        "Generate it again with marlin ts-client, or update the package. Calls still go ahead.");
    }
  }

  call(route: RouteDef, args: Record<string, unknown> | undefined, options: CallOptions = {}): Pending<unknown> {
    if (route.returns === "events") {
      throw new TypeError(`${route.method} ${route.path} is an event stream: call it with handlers, such as ` +
        "api.group.name(args, { onEvent(event) { ... } }).");
    }
    const changes = route.method !== "GET" && route.method !== "HEAD";
    return pending(this.exchange(route, args, options).then((r) => {
      if (changes) this.tellCache(() => this.options.cache?.changed(route, args ?? {}, r.data));
      return r;
    }).catch(async (e) => {
      if (e instanceof ApiError) await this.options.onError?.(e, { method: route.method, path: route.path });
      throw e;
    }));
  }

  private async exchange(route: RouteDef, args: Record<string, unknown> | undefined,
                         options: CallOptions): Promise<{ data: unknown; response: Response | undefined }> {
    const values = args ?? {};
    const url = this.url(route, values);
    const headers = new Headers();
    for (const [name, where] of Object.entries(route.params)) {
      const value = values[name];
      if (where === "header" && value !== undefined && value !== null) headers.set(name, String(value));
    }
    let body: BodyInit | undefined;
    if (route.body) {
      const value = values.body;
      if ((options.validate ?? this.options.validate ?? true) && route.validate && value !== undefined) {
        const result = route.validate(value);
        if (!result.ok) {
          const errors = Object.entries(result.fields).map(([field, message]) => ({ field, message }));
          throw new ApiError(400, { title: "Invalid request", status: 400, detail: "Some fields aren't valid; nothing was sent.", errors });
        }
      }
      body = encode(route.body, value, headers);
    }
    if (route.idempotent) headers.set("Idempotency-Key", uuid());
    const retries = isSafe(route) ? options.retries ?? this.options.retries ?? 2 : 0;
    return this.send(route, url, headers, body, options, retries);
  }

  /**
   * Opens a route's server-sent events with fetch, so the client's headers and credentials go
   * with it, and reconnects when the connection drops, sending Last-Event-ID.
   */
  events(route: RouteDef, args: Record<string, unknown> | undefined, handlers: EventHandlers,
         options: EventOptions = {}): EventSubscription {
    const stop = new AbortController();
    if (options.signal?.aborted) stop.abort();
    options.signal?.addEventListener("abort", () => stop.abort(), { once: true });
    let lastEventId = options.lastEventId;
    let retry = options.retry ?? 3_000;
    const run = async () => {
      for (let failures = 0; !stop.signal.aborted;) {
        let wait = retry;
        try {
          const headers: Record<string, string> = { ...options.headers, Accept: "text/event-stream" };
          if (lastEventId !== undefined) headers["Last-Event-ID"] = lastEventId;
          const { response } = await this.exchange(route, args,
            { headers, signal: stop.signal, timeout: options.timeout, retries: 0, validate: false });
          if (!response?.body) {
            throw new ApiError(0, { title: "This fetch can't stream responses",
              detail: "Server-sent events need a fetch whose Response has a body stream, such as a browser's, Node's or Bun's." });
          }
          failures = 0;
          handlers.onOpen?.();
          await readEvents(response.body, stop.signal, (event) => {
            if (event.id !== undefined) lastEventId = event.id;
            handlers.onEvent(event);
          }, (ms) => { retry = ms; });
          if (stop.signal.aborted) return;
          handlers.onError?.(new ApiError(0, { title: "The event stream ended", detail: `${route.method} ${route.path}` }), true);
        } catch (e) {
          if (stop.signal.aborted) return;
          const error = e instanceof ApiError ? e : new ApiError(0, { title: "The event stream failed", detail: String(e) }, undefined, e);
          const retrying = error.status === 0 || RETRIED.has(error.status);
          handlers.onError?.(error, retrying);
          if (!retrying) return;
          wait = (error.response && retryAfter(error.response)) ?? Math.max(retry, backoff(failures++));
        }
        await abortableSleep(wait, stop.signal);
      }
    };
    const closed = run();
    return {
      close: () => stop.abort(),
      get lastEventId() { return lastEventId; },
      closed,
    };
  }

  /**
   * The signed-in user changed: a cache forgets what it held, which was the last user's. The
   * generated tokens() and session() call it on signing in and out.
   */
  identityChanged(): void {
    this.tellCache(() => this.options.cache?.reset());
  }

  private tellCache(tell: () => void): void {
    try {
      tell();
    } catch (e) {
      // A cache's failure isn't the call's.
      console.error("The client's cache failed to update", e);
    }
  }

  /** Every page of a keyset-paged route, following `next` until there's none. */
  async *pages<T>(route: RouteDef, args: Record<string, unknown> | undefined, options?: CallOptions): AsyncGenerator<Slice<T>> {
    let cursor = (args?.cursor as string | undefined) ?? undefined;
    for (;;) {
      const page = (await this.call(route, { ...args, cursor }, options)) as Slice<T>;
      yield page;
      if (!page.next) return;
      cursor = page.next;
    }
  }

  /** The address of a route with these arguments, plus `query`, such as for a link to open. */
  href(route: RouteDef, args?: Record<string, unknown>, query?: Record<string, string>): string {
    const url = this.url(route, args ?? {});
    const extra = new URLSearchParams(query ?? {}).toString();
    return extra ? url + (url.includes("?") ? "&" : "?") + extra : url;
  }

  private url(route: RouteDef, values: Record<string, unknown>): string {
    let path = route.path;
    const query = new URLSearchParams();
    for (const [name, where] of Object.entries(route.params)) {
      const value = values[name];
      if (where === "path") {
        if (value === undefined || value === null || value === "") {
          throw new TypeError(`${route.method} ${route.path} needs ${name}.`);
        }
        path = path.replace(`{${name}}`, encodeURIComponent(String(value)));
      } else if (where === "query" && value !== undefined && value !== null) {
        for (const item of Array.isArray(value) ? value : [value]) query.append(name, String(item));
      }
    }
    const search = query.toString();
    return this.base + path + (search ? `?${search}` : "");
  }

  private async send(route: RouteDef, url: string, headers: Headers, body: BodyInit | undefined,
                     options: CallOptions, retries: number): Promise<{ data: unknown; response: Response }> {
    const auth = options.auth === false ? undefined : this.options.auth;
    let recoveries = 0;
    for (let attemptNo = 0; ; attemptNo++) {
      const h = new Headers(headers);
      const shared = typeof this.options.headers === "function" ? await this.options.headers() : this.options.headers;
      for (const [k, v] of Object.entries(shared ?? {})) if (!h.has(k)) h.set(k, v);
      for (const [k, v] of Object.entries(options.headers ?? {})) h.set(k, v);
      if (!h.has("Accept")) h.set("Accept", "application/json, application/problem+json");
      await auth?.apply(h, route.method);
      if (this.devices) await this.deviceHeaders(h);

      const timeout = options.timeout ?? this.options.timeout ?? 30_000;
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(new DOMException("timed out", "TimeoutError")), timeout);
      const onAbort = () => controller.abort(options.signal?.reason);
      options.signal?.addEventListener("abort", onAbort, { once: true });

      let request = new Request(url, {
        method: route.method,
        headers: h,
        body,
        signal: controller.signal,
        credentials: this.options.auth?.credentials,
      });
      request = (await this.options.onRequest?.(request)) ?? request;

      let response: Response;
      try {
        response = await (this.options.fetch ?? fetch)(request);
      } catch (e) {
        clearTimeout(timer);
        options.signal?.removeEventListener("abort", onAbort);
        if (options.signal?.aborted) throw e;
        if (attemptNo < retries) {
          await sleep(backoff(attemptNo));
          continue;
        }
        const timedOut = controller.signal.aborted;
        throw new ApiError(0, {
          title: timedOut ? "The server didn't answer in time" : "The server couldn't be reached",
          detail: timedOut ? `No answer within ${timeout} ms.` : `${route.method} ${url}`,
        }, undefined, e);
      }
      clearTimeout(timer);
      options.signal?.removeEventListener("abort", onAbort);
      this.options.auth?.observe?.(response);
      this.checkApi(response);
      await this.options.onResponse?.(response, request);

      if (response.ok) {
        // An event stream's body is read as it arrives, by events().
        if (route.returns === "events") return { data: undefined, response };
        const data = await read(route, response);
        await this.options.auth?.received?.(data, route);
        return { data, response };
      }
      if (route.returns === "optional" && response.status === 404) return { data: null, response };
      // Asked with If-None-Match, as the query cache does: unchanged, so no data; `.result()` has the 304.
      if (response.status === 304 && request.headers.has("If-None-Match")) return { data: undefined, response };
      if (RETRIED.has(response.status) && attemptNo < retries) {
        await sleep(response.status === 429 ? retryAfter(response) ?? backoff(attemptNo) : backoff(attemptNo));
        continue;
      }
      const problem = await readProblem(response);
      // Twice at most: a refresh, then a step-up.
      if ((response.status === 401 || response.status === 403) && recoveries < 2 && options.recover !== false && auth?.recover) {
        recoveries++;
        if (await auth.recover(response, problem, request)) {
          attemptNo--;
          continue;
        }
      }
      throw new ApiError(response.status, problem, response);
    }
  }
}

// ---------------------------------------------------------------------------------------------
// Signing in: tokens() and session() in auth.ts call these with the app's routes.

/** Where tokens are kept: localStorage, sessionStorage, AsyncStorage, or memory (the default). */
export interface TokenStore {
  getItem(key: string): string | null | Promise<string | null>;
  setItem(key: string, value: string): void | Promise<void>;
  removeItem(key: string): void | Promise<void>;
}

/** Keeps tokens in memory only: signed out when the page or app reloads. */
export function memoryStore(): TokenStore {
  const items = new Map<string, string>();
  return {
    getItem: (k) => items.get(k) ?? null,
    setItem: (k, v) => void items.set(k, v),
    removeItem: (k) => void items.delete(k),
  };
}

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
}) => Promise<{ method: string; code: string } | null | undefined>;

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

interface Kept {
  accessToken: string;
  refreshToken: string;
  /** Milliseconds since 1970 when the access token expires. */
  expiresAt: number;
}

/** Refreshed this long before the access token expires, so a call doesn't race the expiry. */
const EARLY = 30_000;

/**
 * Bearer tokens from any call that returns them (sign-in, a second factor, refresh, step-up, an
 * OAuth2 exchange), refreshed before they expire and after a 401. Concurrent calls wait for one
 * refresh; in browsers, so do other tabs (Web Locks), because refresh tokens are single-use.
 */
export function tokenAuth(routes: AuthRoutes, options: TokensOptions = {}): TokenAuth {
  const store = options.store ?? memoryStore();
  const key = options.key ?? "marlin.tokens";
  let client: Client | undefined;
  let refreshing: Promise<boolean> | null = null;

  // Read from the store each time: another tab may have refreshed.
  const load = async (): Promise<Kept | null> => {
    const text = await store.getItem(key);
    if (!text) return null;
    try {
      return JSON.parse(text) as Kept;
    } catch {
      return null;
    }
  };
  const forget = async () => {
    await store.removeItem(key);
    client?.identityChanged();
    options.onSignedOut?.();
  };
  const fresh = (t: Kept) => t.expiresAt - EARLY > Date.now();

  const refresh = (stale: string | undefined): Promise<boolean> => {
    refreshing ??= locked(key, async () => {
      const now = await load();
      if (!now) return false;
      if (now.accessToken !== stale && fresh(now)) return true;   // refreshed meanwhile
      if (!routes.refresh || !client) return false;
      try {
        // received() keeps the new tokens.
        await client.call(routes.refresh, { body: { refreshToken: now.refreshToken } }, { auth: false, retries: 0 });
        return true;
      } catch (e) {
        // Refused: the refresh token expired, was used already, or the account was signed out.
        if (ApiError.is(e) && e.status >= 400 && e.status < 500) await forget();
        return false;
      }
    }).finally(() => {
      refreshing = null;
    });
    return refreshing;
  };

  return {
    attach(c) {
      client = c;
    },
    async apply(headers) {
      let t = await load();
      if (t && !fresh(t)) {
        await refresh(t.accessToken);
        t = await load();
      }
      if (t) headers.set("Authorization", `Bearer ${t.accessToken}`);
    },
    async received(data, route) {
      if (isTokens(data)) {
        const kept: Kept = { accessToken: data.accessToken, refreshToken: data.refreshToken, expiresAt: Date.now() + data.expiresIn * 1000 };
        await store.setItem(key, JSON.stringify(kept));
        // Signing in, not refreshing or stepping up: cached data was someone else's, or nobody's.
        if (route !== routes.refresh && route !== routes.stepUp) client?.identityChanged();
      } else if (route === routes.signOut) {
        await store.removeItem(key);
        client?.identityChanged();
      }
    },
    async recover(response, problem, request) {
      if (response.status !== 401) return false;
      if (stepUpNeeded(response)) return stepUp(client, routes, options.onStepUp, response, problem);
      const sent = request.headers.get("Authorization")?.replace(/^Bearer /, "");
      return sent ? refresh(sent) : false;
    },
    async signedIn() {
      return (await load()) !== null;
    },
    async signOut() {
      const t = await load();
      if (t && routes.signOut && client) {
        await client.call(routes.signOut, { body: { refreshToken: t.refreshToken } }, { auth: false, retries: 0 }).result();
      }
      await forget();
    },
  };
}

/**
 * A session cookie, for a browser on the API's site (or with CORS credentials): cookies are sent,
 * and the CSRF token from the session routes goes with each request that changes things. After a
 * reload it's read again from the session route.
 */
export function sessionAuth(routes: AuthRoutes, options: SessionOptions = {}): SessionAuth {
  let client: Client | undefined;
  let csrf: string | null = null;
  let signedIn = false;
  let fetching: Promise<string | null> | null = null;

  const load = (): Promise<string | null> => {
    if (!routes.csrf || !client) return Promise.resolve(null);
    // received() keeps the token; not signed in leaves it null.
    fetching ??= client.call(routes.csrf, {}, { recover: false, retries: 0 }).result()
      .then(() => csrf)
      .finally(() => {
        fetching = null;
      });
    return fetching;
  };

  return {
    credentials: "include",
    attach(c) {
      client = c;
    },
    async apply(headers, method) {
      if (method === "GET" || method === "HEAD") return;
      if (csrf === null) await load();
      if (csrf) headers.set("X-CSRF-Token", csrf);
    },
    received(data, route) {
      if (data !== null && typeof data === "object" && typeof (data as { csrfToken?: unknown }).csrfToken === "string") {
        csrf = (data as { csrfToken: string }).csrfToken;
        // Signing in, not reading the session again after a reload.
        if (!signedIn && route !== routes.csrf) client?.identityChanged();
        signedIn = true;
      } else if (route === routes.endSession) {
        csrf = null;
        if (signedIn) client?.identityChanged();
        signedIn = false;
      }
    },
    async recover(response, problem, request) {
      if (response.status === 401) {
        if (stepUpNeeded(response)) return stepUp(client, routes, options.onStepUp, response, problem);
        if (signedIn) {
          csrf = null;
          signedIn = false;
          client?.identityChanged();
          options.onSignedOut?.();
        }
        return false;
      }
      // A 403 on a change may be a CSRF token that went stale: read it again, and repeat if it changed.
      if (response.status === 403 && request.method !== "GET" && request.method !== "HEAD") {
        const sent = request.headers.get("X-CSRF-Token");
        csrf = null;
        const now = await load();
        return now !== null && now !== sent;
      }
      return false;
    },
    async signOut() {
      if (routes.endSession && client) await client.call(routes.endSession, {}, { recover: false }).result();
      csrf = null;
      if (signedIn) client?.identityChanged();
      signedIn = false;
      options.onSignedOut?.();
    },
  };
}

function isTokens(data: unknown): data is { accessToken: string; refreshToken: string; expiresIn: number } {
  if (data === null || typeof data !== "object") return false;
  const d = data as Record<string, unknown>;
  return typeof d.accessToken === "string" && typeof d.refreshToken === "string" && typeof d.expiresIn === "number";
}

/** RFC 9470: the route needs a more recent second factor, not other credentials. */
function stepUpNeeded(response: Response): boolean {
  return (response.headers.get("WWW-Authenticate") ?? "").includes("insufficient_user_authentication");
}

/** Asks the app for a code and posts it to the step-up route; the next sign-in comes back through received(). */
async function stepUp(client: Client | undefined, routes: AuthRoutes, ask: StepUp | undefined,
                      response: Response, problem: Problem): Promise<boolean> {
  if (!client || !routes.stepUp || !ask) return false;
  const age = /max_age=(\d+)/.exec(response.headers.get("WWW-Authenticate") ?? "")?.[1];
  let error: ApiError | undefined;
  for (let tries = 0; tries < 5; tries++) {
    const answer = await ask({ problem, maxAge: age === undefined ? undefined : Number(age), error });
    if (!answer) return false;
    const done = await client.call(routes.stepUp, { body: answer }, { recover: false, retries: 0 }).result();
    if (done.ok) return true;
    if (done.error.status !== 400 && done.error.status !== 401) throw done.error;
    error = done.error;
  }
  return false;
}

/** Runs `task` alone across this page's tabs when the browser has Web Locks, else alone in this client. */
function locked<T>(name: string, task: () => Promise<T>): Promise<T> {
  const locks = (globalThis as { navigator?: { locks?: { request(name: string, task: () => Promise<T>): Promise<T> } } }).navigator?.locks;
  return locks ? locks.request(name, task) : task();
}

function isSafe(route: RouteDef): boolean {
  return route.method === "GET" || route.method === "HEAD" || route.idempotent === true;
}

function encode(kind: "json" | "form" | "multipart", value: unknown, headers: Headers): BodyInit | undefined {
  if (value === undefined) return undefined;
  if (kind === "json") {
    headers.set("Content-Type", "application/json");
    return JSON.stringify(value);
  }
  const entries = Object.entries((value ?? {}) as Record<string, unknown>).filter(([, v]) => v !== undefined && v !== null);
  if (kind === "form") {
    const form = new URLSearchParams();
    for (const [k, v] of entries) for (const item of Array.isArray(v) ? v : [v]) form.append(k, String(item));
    return form;
  }
  const form = new FormData();
  for (const [k, v] of entries) {
    for (const item of Array.isArray(v) ? v : [v]) {
      if (typeof Blob !== "undefined" && item instanceof Blob) {
        form.append(k, item, (item as File).name ?? k);
      } else if (item && typeof item === "object" && "uri" in item) {
        // React Native's FormData takes { uri, name, type } for a file.
        form.append(k, item as unknown as Blob);
      } else {
        form.append(k, String(item));
      }
    }
  }
  return form;
}

async function read(route: RouteDef, response: Response): Promise<unknown> {
  if (route.returns === "void" || response.status === 204) return undefined;
  if (route.returns === "blob") return response.blob();
  if (route.returns === "text") return response.text();
  const text = await response.text();
  return text === "" ? undefined : JSON.parse(text);
}

async function readProblem(response: Response): Promise<Problem> {
  const text = await response.text().catch(() => "");
  try {
    const parsed = JSON.parse(text);
    if (parsed && typeof parsed === "object") return parsed as Problem;
  } catch {
    // Not JSON: a proxy's error page, say.
  }
  return { status: response.status, title: response.statusText || `HTTP ${response.status}`, detail: text.slice(0, 200) || undefined };
}

function retryAfter(response: Response): number | undefined {
  const value = response.headers.get("Retry-After");
  if (!value) return undefined;
  const seconds = Number(value);
  const ms = Number.isFinite(seconds) ? seconds * 1000 : Date.parse(value) - Date.now();
  return Number.isFinite(ms) ? Math.min(Math.max(ms, 0), 30_000) : undefined;
}

function backoff(attemptNo: number): number {
  return Math.min(200 * 2 ** attemptNo, 5_000) * (0.5 + Math.random() / 2);
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function abortableSleep(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    const done = () => {
      clearTimeout(timer);
      signal.removeEventListener("abort", done);
      resolve();
    };
    const timer = setTimeout(done, ms);
    signal.addEventListener("abort", done, { once: true });
  });
}

/** Reads server-sent events from a body until it ends or `signal` aborts. */
async function readEvents(body: ReadableStream<Uint8Array>, signal: AbortSignal,
                          onEvent: (event: ServerEvent) => void, onRetry: (ms: number) => void): Promise<void> {
  const reader = body.getReader();
  const cancel = () => { reader.cancel().catch(() => {}); };
  signal.addEventListener("abort", cancel, { once: true });
  const decoder = new TextDecoder();
  let buffer = "";
  let data: string[] = [];
  let name = "";
  let id: string | undefined;
  const line = (text: string) => {
    if (text === "") {
      if (data.length > 0) {
        const raw = data.join("\n");
        let parsed: unknown = raw;
        try {
          parsed = JSON.parse(raw);
        } catch {
          // Text, not JSON.
        }
        onEvent({ name: name || "message", id, data: parsed, text: raw });
      }
      data = [];
      name = "";
      return;
    }
    if (text.startsWith(":")) return;
    const colon = text.indexOf(":");
    const field = colon < 0 ? text : text.slice(0, colon);
    let value = colon < 0 ? "" : text.slice(colon + 1);
    if (value.startsWith(" ")) value = value.slice(1);
    if (field === "data") data.push(value);
    else if (field === "event") name = value;
    else if (field === "id" && !value.includes("\0")) id = value;
    else if (field === "retry" && /^\d+$/.test(value)) onRetry(Number(value));
  };
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      for (let end = buffer.indexOf("\n"); end >= 0; end = buffer.indexOf("\n")) {
        line(buffer.slice(0, end).replace(/\r$/, ""));
        buffer = buffer.slice(end + 1);
      }
    }
  } catch (e) {
    if (!signal.aborted) throw e;
  } finally {
    signal.removeEventListener("abort", cancel);
  }
}

const DEVICE_KEY = "marlin-device-key";

/** The device's random key: read from storage, or made once and kept there. */
async function deviceKey(storage?: DeviceOptions["storage"]): Promise<string> {
  const store = storage ?? (globalThis as { localStorage?: DeviceOptions["storage"] }).localStorage;
  try {
    const kept = await store?.getItem(DEVICE_KEY);
    if (kept && /^[A-Za-z0-9_-]{22,128}$/.test(kept)) return kept;
  } catch {
    // Storage that can't be read, such as in a private window: a key for this page.
  }
  const bytes = new Uint8Array(16);
  crypto.getRandomValues(bytes);
  const key = base64url(bytes);
  try {
    await store?.setItem(DEVICE_KEY, key);
  } catch {
    // Kept for this page only.
  }
  return key;
}

/** What a browser says about itself: the browser, the OS, the timezone, the language and the screen. */
function browserDevice(): DeviceInfo {
  const g = globalThis as {
    document?: unknown;
    screen?: { width?: number; height?: number };
    navigator?: { userAgent?: string; language?: string; userAgentData?: { platform?: string; brands?: { brand: string }[] } };
  };
  const ua = g.navigator?.userAgent ?? "";
  const data = g.navigator?.userAgentData;
  const info: DeviceInfo = {};
  if (g.document) info.platform = "web";
  const brand = data?.brands?.map((b) => b.brand).find((b) => !/Not.?A.?Brand|Chromium/i.test(b));
  const browser = brand ?? (/Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome"
    : /Safari\//.test(ua) ? "Safari" : undefined);
  const os = data?.platform || (/Windows/.test(ua) ? "Windows" : /iPhone|iPad/.test(ua) ? "iOS" : /Mac OS X/.test(ua) ? "macOS"
    : /Android/.test(ua) ? "Android" : /Linux/.test(ua) ? "Linux" : undefined);
  if (browser) info.browser = browser;
  if (os) info.os = os;
  try {
    info.timezone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  } catch {
    // No Intl time zones in this runtime.
  }
  if (g.navigator?.language) info.language = g.navigator.language;
  if (g.screen?.width && g.screen.height) info.screen = `${g.screen.width}x${g.screen.height}`;
  return info;
}

function base64url(bytes: Uint8Array): string {
  let text = "";
  for (const b of bytes) text += String.fromCharCode(b);
  return btoa(text).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function uuid(): string {
  const c = (globalThis as { crypto?: Crypto }).crypto;
  if (c?.randomUUID) return c.randomUUID();
  const bytes = new Uint8Array(16);
  if (c?.getRandomValues) c.getRandomValues(bytes);
  else for (let i = 0; i < 16; i++) bytes[i] = Math.floor(Math.random() * 256);
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

// ---------------------------------------------------------------------------------------------
// Checks: the server's constraints, with its messages

/** One constraint of a field, as the metadata records it. */
export type Check =
  | { check: "NotNull" | "NotBlank" | "NotEmpty" | "Email" | "Positive" | "PositiveOrZero"; message?: string }
  | { check: "Size"; min?: number; max?: number; message?: string }
  | { check: "Min" | "Max"; value: number; message?: string }
  | { check: "Pattern"; regexp: string; message?: string };

const EMAIL = /^[^@\s]+@[^@\s]+\.[^@\s.]+$/;

/** Adds a message to `out` for each check `value` fails, under `field`, as the server's validator does. */
export function check(out: Record<string, string>, field: string, value: unknown, checks: Check[]): void {
  const add = (message: string | undefined, fallback: string) => {
    if (!(field in out)) out[field] = message || fallback;
  };
  for (const c of checks) {
    switch (c.check) {
      case "NotNull":
        if (value === undefined || value === null) add(c.message, "is required");
        break;
      case "NotBlank":
        if (value === undefined || value === null) add(c.message, "is required");
        else if (typeof value === "string" && value.trim() === "") add(c.message, "must not be blank");
        break;
      case "NotEmpty":
        if (value === undefined || value === null) add(c.message, "is required");
        else if (size(value) === 0) add(c.message, "must not be empty");
        break;
      case "Size": {
        if (value === undefined || value === null) break;
        const n = size(value);
        const min = c.min ?? 0;
        const max = c.max ?? Number.MAX_SAFE_INTEGER;
        if (n === undefined || (n >= min && n <= max)) break;
        const unit = typeof value === "string" ? "characters" : "items";
        if (c.max === undefined) add(c.message, `must have at least ${min} ${unit}`);
        else if (min === 0) add(c.message, `must have at most ${max} ${unit}`);
        else add(c.message, `must have between ${min} and ${max} ${unit}`);
        break;
      }
      case "Min":
        if (typeof value === "number" && value < c.value) add(c.message, `must be at least ${c.value}`);
        break;
      case "Max":
        if (typeof value === "number" && value > c.value) add(c.message, `must be at most ${c.value}`);
        break;
      case "Positive":
        if (typeof value === "number" && !(value > 0)) add(c.message, "must be greater than 0");
        break;
      case "PositiveOrZero":
        if (typeof value === "number" && !(value >= 0)) add(c.message, "must be 0 or more");
        break;
      case "Email":
        if (typeof value === "string" && !EMAIL.test(value)) add(c.message, "must be a valid email address");
        break;
      case "Pattern":
        if (typeof value === "string" && !new RegExp(`^(?:${c.regexp})$`).test(value)) add(c.message, `must match ${c.regexp}`);
        break;
    }
  }
}

function size(value: unknown): number | undefined {
  if (typeof value === "string" || Array.isArray(value)) return value.length;
  if (value && typeof value === "object") return Object.keys(value).length;
  return undefined;
}

/** Joins a path and a field the way the server names nested fields: `items[0].name`. */
export function at(path: string, field: string | number): string {
  return typeof field === "number" ? `${path}[${field}]` : path ? `${path}.${field}` : field;
}
