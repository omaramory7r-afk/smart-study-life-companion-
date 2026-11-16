// Cloudflare Worker — وسيط آمن بين الموقع وواجهة Claude API (مفتاحك يبقى سرًّا هنا فقط)
// Secrets/Variables: ANTHROPIC_API_KEY (مطلوب) · APP_TOKEN (اختياري) · MODEL (اختياري) · ALLOWED_ORIGINS (اختياري)
const MAX_CHARS = 80000, hits = new Map();

export default {
  async fetch(req, env) {
    const origin = req.headers.get('Origin') || '';
    const allowed = (env.ALLOWED_ORIGINS || '*').split(',').map(s => s.trim());
    const cors = {
      'Access-Control-Allow-Origin': allowed.includes('*') ? '*' : (allowed.includes(origin) ? origin : allowed[0]),
      'Access-Control-Allow-Headers': 'Content-Type, x-app-key', 'Access-Control-Allow-Methods': 'POST, OPTIONS', 'Vary': 'Origin'
    };
    const json = (o, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { ...cors, 'Content-Type': 'application/json' } });
    if (req.method === 'OPTIONS') return new Response(null, { headers: cors });
    if (req.method !== 'POST') return json({ error: 'POST only' }, 405);
    if (env.APP_TOKEN && req.headers.get('x-app-key') !== env.APP_TOKEN) return json({ error: 'unauthorized' }, 401);
    if (!env.ANTHROPIC_API_KEY) return json({ error: 'server_not_configured' }, 500);

    const ip = req.headers.get('CF-Connecting-IP') || 'x', now = Date.now();
    const h = (hits.get(ip) || []).filter(t => now - t < 60000);
    if (h.length >= 30) return json({ error: 'rate_limited' }, 429);
    h.push(now); hits.set(ip, h);

    let b;
    try { b = await req.json(); } catch { return json({ error: 'bad json' }, 400); }
    let messages = b && b.messages;
    if (!Array.isArray(messages) && typeof (b && b.prompt) === 'string') messages = [{ role: 'user', content: b.prompt }];
    const okMsg = m => m && (m.role === 'user' || m.role === 'assistant') && typeof m.content === 'string' && m.content.trim();
    if (!Array.isArray(messages) || !messages.length || messages.length > 40 || !messages.every(okMsg) || messages[0].role !== 'user')
      return json({ error: 'bad messages' }, 400);
    if (messages.reduce((n, m) => n + m.content.length, 0) > MAX_CHARS) return json({ error: 'too_long' }, 413);
    const system = typeof b.system === 'string' ? b.system.slice(0, 4000) : undefined;
    const maxTokens = Math.min(8000, Math.max(256, parseInt(b.max_tokens) || 6000));
    const fallback = env.MODEL || 'claude-sonnet-5-5';
    const wanted = typeof b.model === 'string' && /^claude-[a-z0-9.-]+$/.test(b.model) ? b.model : null;

    const call = model => fetch('https://api.anthropic.com/v1/messages', {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'x-api-key': env.ANTHROPIC_API_KEY, 'anthropic-version': '2023-06-01' },
      body: JSON.stringify({ model, max_tokens: maxTokens, messages, ...(system ? { system } : {}) })
    });
    let used = wanted || fallback, r = await call(used);
    if (!r.ok && wanted && wanted !== fallback && [400, 403, 404].includes(r.status)) { used = fallback; r = await call(used); }
    if (!r.ok) return json({ error: 'upstream', status: r.status }, 502);
    const d = await r.json();
    return json({ text: (d.content || []).filter(x => x.type === 'text').map(x => x.text).join(''), model: used, truncated: d.stop_reason === 'max_tokens' });
  }
};
