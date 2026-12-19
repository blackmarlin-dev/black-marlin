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
  /** What comes back: JSON, nothing, a file, text, or JSON that's null on 404. */
  returns: "json" | "void" | "blob" | "text" | "optional";
  /** An @Idempotent route: each call gets an Idempotency-Key, which retries reuse. */
  idempotent?: boolean;
  /** Checks the body before it's sent. */
  validate?: (value: unknown) => Validation;
}

/** The fields that failed a check, each with its message, as `ApiError.fields` has them. */
export type Validation = { ok: true } | { ok: false; fields: Record<string, string> };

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
  /** The fetch to use. Default: the global one. */
  fetch?: typeof fetch;
}

export interface CallOptions {
  signal?: AbortSignal;
  timeout?: number;
  retries?: number;
  headers?: Record<string, string>;
  validate?: boolean;
}

/** Credentials for requests, such as `bearer(token)` or the generated `tokens()` and `session()`. */
export interface Auth {
  /** Adds credentials to a request about to be sent. */
  apply(headers: Headers, method: string): void | Promise<void>;
  /** Whether requests carry cookies. */
  credentials?: RequestCredentials;
  /**
   * Called with a refused response (401 or 403). Return true to send the request again, such as
   * after refreshing a token.
   */
  recover?(response: Response, problem: Problem): Promise<boolean>;
  /** Sees every response, such as to keep a CSRF token. */
  observe?(response: Response): void;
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

  /** Whether `error` is an ApiError, and with `status` when one is given. */
  static is(error: unknown, status?: number): error is ApiError {
    return error instanceof ApiError && (status === undefined || error.status === status);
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

  constructor(options: ClientOptions) {
    if (!options || !options.baseUrl) {
      throw new TypeError("createClient needs a baseUrl, such as createClient({ baseUrl: \"https://api.example.com\" }).");
    }
    this.options = options;
    this.base = options.baseUrl.replace(/\/+$/, "");
  }

  call(route: RouteDef, args: Record<string, unknown> | undefined, options: CallOptions = {}): Pending<unknown> {
    return pending(this.exchange(route, args, options).catch(async (e) => {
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
    let recovered = false;
    for (let attemptNo = 0; ; attemptNo++) {
      const h = new Headers(headers);
      const shared = typeof this.options.headers === "function" ? await this.options.headers() : this.options.headers;
      for (const [k, v] of Object.entries(shared ?? {})) if (!h.has(k)) h.set(k, v);
      for (const [k, v] of Object.entries(options.headers ?? {})) h.set(k, v);
      if (!h.has("Accept")) h.set("Accept", "application/json, application/problem+json");
      await this.options.auth?.apply(h, route.method);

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
      await this.options.onResponse?.(response, request);

      if (response.ok) return { data: await read(route, response), response };
      if (route.returns === "optional" && response.status === 404) return { data: null, response };
      if (RETRIED.has(response.status) && attemptNo < retries) {
        await sleep(response.status === 429 ? retryAfter(response) ?? backoff(attemptNo) : backoff(attemptNo));
        continue;
      }
      const problem = await readProblem(response);
      if ((response.status === 401 || response.status === 403) && !recovered && this.options.auth?.recover) {
        recovered = true;
        if (await this.options.auth.recover(response, problem)) {
          attemptNo--;
          continue;
        }
      }
      throw new ApiError(response.status, problem, response);
    }
  }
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
