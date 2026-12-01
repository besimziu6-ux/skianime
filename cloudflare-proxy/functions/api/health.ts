interface Env {
  PROXY_TOKEN?: string;
}

interface Context {
  request: Request;
  env: Env;
}

export function onRequest({ request, env }: Context): Response {
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new Response(null, { status: 405, headers: { Allow: "GET, HEAD" } });
  }
  const body = JSON.stringify({ ok: true, configured: Boolean(env.PROXY_TOKEN) });
  return new Response(request.method === "HEAD" ? null : body, {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
    },
  });
}
