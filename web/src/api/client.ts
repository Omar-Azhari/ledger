// Thin fetch wrapper. The session lives in an HttpOnly cookie; state-changing requests echo the
// XSRF-TOKEN cookie in the X-XSRF-TOKEN header (double-submit), which Spring Security checks.

export interface ApiProblem {
  status: number;
  code: string;
  message: string;
  requestId: string | null;
  fieldErrors: { field: string; message: string }[];
  details: Record<string, unknown> | null;
}

export class ApiError extends Error {
  readonly problem: ApiProblem;

  constructor(problem: ApiProblem) {
    super(problem.message);
    this.problem = problem;
  }

  get status() {
    return this.problem.status;
  }

  get code() {
    return this.problem.code;
  }
}

function readCookie(name: string): string | null {
  const match = document.cookie.split("; ").find((c) => c.startsWith(name + "="));
  return match ? decodeURIComponent(match.slice(name.length + 1)) : null;
}

let csrfPromise: Promise<void> | null = null;

async function ensureCsrf(): Promise<void> {
  if (readCookie("XSRF-TOKEN")) return;
  csrfPromise ??= fetch("/api/auth/csrf", { credentials: "same-origin" }).then(() => undefined);
  try {
    await csrfPromise;
  } finally {
    csrfPromise = null;
  }
}

type Listener = () => void;
const unauthorizedListeners = new Set<Listener>();

export function onUnauthorized(listener: Listener): () => void {
  unauthorizedListeners.add(listener);
  return () => unauthorizedListeners.delete(listener);
}

async function toProblem(response: Response): Promise<ApiProblem> {
  const requestId = response.headers.get("X-Request-Id");
  try {
    // RFC 9457 problem details with Ledger's stable `code`, `requestId` and optional `errors`.
    const body = (await response.json()) as {
      code?: string;
      detail?: string;
      title?: string;
      requestId?: string;
      errors?: { field: string; message: string }[];
    } & Record<string, unknown>;
    return {
      status: response.status,
      code: body.code ?? "HTTP_" + response.status,
      message: body.detail ?? body.title ?? response.statusText,
      requestId: body.requestId ?? requestId,
      fieldErrors: body.errors ?? [],
      details: body,
    };
  } catch {
    return {
      status: response.status,
      code: "HTTP_" + response.status,
      message:
        response.status === 502 || response.status === 503 || response.status === 504
          ? "The Ledger API is not reachable. Check that the API process is running."
          : response.statusText || "Request failed",
      requestId,
      fieldErrors: [],
      details: null,
    };
  }
}

export interface RequestOptions {
  method?: "GET" | "POST" | "PUT" | "DELETE";
  body?: unknown;
  form?: FormData;
  headers?: Record<string, string>;
  signal?: AbortSignal;
}

export async function api<T>(path: string, options: RequestOptions = {}): Promise<T> {
  return (await apiResponse<T>(path, options)).data;
}

/** Like api(), but also returns the response headers (for example Idempotent-Replayed). */
export async function apiResponse<T>(path: string, options: RequestOptions = {}): Promise<{ data: T; headers: Headers; status: number }> {
  const method = options.method ?? "GET";
  const headers: Record<string, string> = { Accept: "application/json", ...options.headers };
  let body: BodyInit | undefined;
  if (options.form) {
    body = options.form;
  } else if (options.body !== undefined) {
    headers["Content-Type"] = "application/json";
    body = JSON.stringify(options.body);
  }
  if (method !== "GET") {
    await ensureCsrf();
    const token = readCookie("XSRF-TOKEN");
    if (token) headers["X-XSRF-TOKEN"] = token;
  }
  let response: Response;
  try {
    response = await fetch(path, { method, headers, body, credentials: "same-origin", signal: options.signal });
  } catch (e) {
    if (e instanceof DOMException && e.name === "AbortError") throw e;
    throw new ApiError({
      status: 0,
      code: "NETWORK",
      message: "Could not reach the Ledger API. Check your connection and that the API is running.",
      requestId: null,
      fieldErrors: [],
      details: null,
    });
  }
  if (response.status === 401 && !path.startsWith("/api/auth/")) {
    unauthorizedListeners.forEach((l) => l());
  }
  if (!response.ok) {
    throw new ApiError(await toProblem(response));
  }
  const meta = { headers: response.headers, status: response.status };
  if (response.status === 204) return { data: undefined as T, ...meta };
  const type = response.headers.get("Content-Type") ?? "";
  if (type.includes("json")) return { data: (await response.json()) as T, ...meta };
  return { data: (await response.text()) as unknown as T, ...meta };
}

/** Builds a query string, skipping empty values. */
export function qs(params: Record<string, string | number | boolean | null | undefined>): string {
  const search = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null && v !== "") search.set(k, String(v));
  }
  const s = search.toString();
  return s ? "?" + s : "";
}

/** Generates an idempotency key per form submission; reused for retries of the same submission. */
export function newIdempotencyKey(prefix = "ui"): string {
  const bytes = crypto.getRandomValues(new Uint8Array(12));
  return prefix + "-" + Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}
