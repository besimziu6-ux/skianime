interface Env {
  PROXY_TOKEN?: string;
  EXTRA_ALLOWED_HOSTS?: string;
}

interface Context {
  request: Request;
  env: Env;
}

const BASE_ALLOWED_HOSTS = [
  "anihq.cc",
  "anizone.to",
  "vid-cdn.xyz",
  "anilight.live",
  "anikoto.cz",
  "anikototv.to",
  "anikototv.bz",
  "anicrush.su",
  "megaplay.buzz",
  "kaa.lt",
  "krussdomi.com",
  "anv.to",
  "123animehub.cc",
  "echovideo.ru",
  "voe.sx",
  "vidmoly.to",
  "vidmoly.net",
  "byse.sx",
];

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, HEAD, OPTIONS",
  "Access-Control-Allow-Headers": "Authorization, Accept, Range, If-Range, If-None-Match, If-Modified-Since",
  "Access-Control-Expose-Headers": "Accept-Ranges, Content-Length, Content-Range, Content-Type, ETag, Last-Modified",
  "Access-Control-Max-Age": "86400",
  "X-Content-Type-Options": "nosniff",
};

const MAX_URL_LENGTH = 12_000;
const MAX_PLAYLIST_BYTES = 1_500_000;
const MAX_REDIRECTS = 5;
const USER_AGENT =
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
  "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36";

export async function onRequest({ request, env }: Context): Promise<Response> {
  if (request.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS_HEADERS });
  if (request.method !== "GET" && request.method !== "HEAD") {
    return json({ error: "Method not allowed" }, 405, { Allow: "GET, HEAD, OPTIONS" });
  }

  if (!env.PROXY_TOKEN) return json({ error: "Relay is not configured" }, 503);
  if (!authorized(request, env.PROXY_TOKEN)) return json({ error: "Unauthorized" }, 401);

  const incoming = new URL(request.url);
  const allowedHosts = getAllowedHosts(env.EXTRA_ALLOWED_HOSTS);
  const target = parseAllowedUrl(incoming.searchParams.get("url"), allowedHosts);
  if (!target) return json({ error: "URL is missing or not allowed" }, 400);

  const referer = parseReferer(incoming.searchParams.get("referer"), target, allowedHosts);
  if (!referer) return json({ error: "Referer is not allowed" }, 400);

  try {
    const headers = upstreamHeaders(request, referer);
    const upstream = await fetchFollowingRedirects(target, request.method, headers, allowedHosts);
    if (isPlaylist(upstream.url, upstream.response) && upstream.response.status === 200) {
      const contentLength = Number(upstream.response.headers.get("Content-Length"));
      if (contentLength > MAX_PLAYLIST_BYTES) {
        await upstream.response.body?.cancel();
        return json({ error: "Playlist is too large" }, 502);
      }
      const body = await upstream.response.text();
      if (new TextEncoder().encode(body).byteLength > MAX_PLAYLIST_BYTES) {
        return json({ error: "Playlist is too large" }, 502);
      }
      const playlist = rewritePlaylist(body, upstream.url, referer, incoming, allowedHosts);
      const responseHeaders = new Headers(CORS_HEADERS);
      responseHeaders.set("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8");
      responseHeaders.set("Cache-Control", "no-store");
      return new Response(playlist, { status: 200, headers: responseHeaders });
    }

    return passthrough(upstream.response, request.method === "HEAD");
  } catch (error) {
    return json({ error: safeMessage(error) }, 502);
  }
}

function authorized(request: Request, secret: string): boolean {
  const authorization = request.headers.get("Authorization");
  return authorization === `Bearer ${secret}`;
}

function getAllowedHosts(extra = ""): string[] {
  const additional = extra
    .split(",")
    .map((host) => host.trim().toLowerCase().replace(/^\.+|\.+$/g, ""))
    .filter(isAllowedHostConfig);
  return [...BASE_ALLOWED_HOSTS, ...additional];
}

function isAllowedHostConfig(host: string): boolean {
  if (host.length > 253 || !host.includes(".") || /^(?:\d{1,3}\.){3}\d{1,3}$/.test(host)) return false;
  return host.split(".").every((label) =>
    label.length > 0 && label.length <= 63 &&
    /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/.test(label)
  );
}

function parseAllowedUrl(raw: string | null, allowedHosts: string[]): URL | null {
  if (!raw || raw.length > MAX_URL_LENGTH) return null;
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    return null;
  }
  if (
    url.protocol !== "https:" ||
    url.username ||
    url.password ||
    url.port ||
    !hostAllowed(url.hostname, allowedHosts)
  ) {
    return null;
  }
  return url;
}

function parseReferer(raw: string | null, target: URL, allowedHosts: string[]): URL | null {
  if (!raw) return new URL(`${target.origin}/`);
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    return null;
  }
  if (
    url.protocol !== "https:" ||
    url.username ||
    url.password ||
    url.port ||
    !hostAllowed(url.hostname, allowedHosts)
  ) return null;
  return url;
}

function hostAllowed(hostname: string, allowedHosts: string[]): boolean {
  const host = hostname.toLowerCase().replace(/\.$/, "");
  return allowedHosts.some((allowed) => host === allowed || host.endsWith(`.${allowed}`));
}

function upstreamHeaders(request: Request, referer: URL): Headers {
  const headers = new Headers({
    "User-Agent": USER_AGENT,
    Accept: request.headers.get("Accept") || "*/*",
    Referer: referer.href,
    Origin: referer.origin,
  });
  for (const name of ["Range", "If-Range", "If-None-Match", "If-Modified-Since"]) {
    const value = request.headers.get(name);
    if (value) headers.set(name, value);
  }
  return headers;
}

async function fetchFollowingRedirects(
  initial: URL,
  method: string,
  headers: Headers,
  allowedHosts: string[]
): Promise<{ response: Response; url: URL }> {
  let current = initial;
  for (let redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
    const response = await fetch(current, { method, headers, redirect: "manual" });
    if (response.status < 300 || response.status > 399) return { response, url: current };
    const location = response.headers.get("Location");
    if (!location || redirects === MAX_REDIRECTS) {
      return { response, url: current };
    }
    const next = parseAllowedUrl(new URL(location, current).href, allowedHosts);
    if (!next) return { response: new Response("Blocked redirect", { status: 403 }), url: current };
    current = next;
  }
  throw new Error("Too many redirects");
}

function isPlaylist(url: URL, response: Response): boolean {
  const contentType = response.headers.get("Content-Type")?.toLowerCase() || "";
  return url.pathname.toLowerCase().endsWith(".m3u8") ||
    contentType.includes("mpegurl") ||
    contentType.includes("vnd.apple.mpegurl");
}

function rewritePlaylist(
  body: string,
  playlistUrl: URL,
  referer: URL,
  requestUrl: URL,
  allowedHosts: string[]
): string {
  return body.split(/\r?\n/).map((line) => {
    const trimmed = line.trim();
    if (!trimmed) return line;
    if (trimmed.startsWith("#")) {
      return line.replace(/(\bURI\s*=\s*)(["'])(.*?)\2/gi, (match, prefix: string, quote: string, value: string) => {
        const proxied = proxyUrl(value, playlistUrl, referer, requestUrl, allowedHosts);
        return proxied ? `${prefix}${quote}${proxied}${quote}` : match;
      });
    }
    return proxyUrl(trimmed, playlistUrl, referer, requestUrl, allowedHosts) || line;
  }).join("\n");
}

function proxyUrl(
  raw: string,
  playlistUrl: URL,
  referer: URL,
  requestUrl: URL,
  allowedHosts: string[]
): string | null {
  if (/^(?:data|skd):/i.test(raw)) return null;
  let target: URL;
  try {
    target = new URL(raw, playlistUrl);
  } catch {
    return null;
  }
  if (!parseAllowedUrl(target.href, allowedHosts)) return null;
  const proxy = new URL("/api/proxy", requestUrl.origin);
  proxy.searchParams.set("url", target.href);
  proxy.searchParams.set("referer", referer.href);
  return proxy.href;
}

function passthrough(upstream: Response, headOnly: boolean): Response {
  const headers = new Headers(CORS_HEADERS);
  for (const name of [
    "Accept-Ranges",
    "Content-Length",
    "Content-Range",
    "Content-Type",
    "ETag",
    "Last-Modified",
  ]) {
    const value = upstream.headers.get(name);
    if (value) headers.set(name, value);
  }
  headers.set("Cache-Control", "no-store");
  return new Response(headOnly ? null : upstream.body, {
    status: upstream.status,
    headers,
  });
}

function json(data: { error: string }, status: number, extraHeaders: Record<string, string> = {}): Response {
  const headers = new Headers(CORS_HEADERS);
  headers.set("Content-Type", "application/json; charset=utf-8");
  headers.set("Cache-Control", "no-store");
  for (const [name, value] of Object.entries(extraHeaders)) headers.set(name, value);
  return new Response(JSON.stringify(data), { status, headers });
}

function safeMessage(error: unknown): string {
  return error instanceof Error ? error.message : "Upstream request failed";
}
