/**
 * 随行 · 意见反馈中转（Cloudflare Worker，单文件，无需依赖）
 *
 * 作用：让应用内反馈在「不登录 GitHub」的前提下落成仓库 Issue。
 * 客户端只把标题和正文发到这里，仓库凭据只保存在 Worker 的环境变量里，不进 APK。
 *
 * 需要在 Worker 里配置的环境变量：
 *   GH_TOKEN  细粒度令牌，仅授权目标仓库的 Issues: Read and write
 *   REPO      owner/repo，例如 Sunchilly/Suixing-Key
 *   LABELS    可选，逗号分隔的标签，默认 feedback（标签不存在时 GitHub 会忽略）
 *
 * 防护：正文长度上限、同一来源 IP 每小时最多 5 条、只接受 POST。
 */

const MAX_TITLE = 80;
const MAX_BODY = 6000;
const LIMIT = 5;         // 每个 IP 每小时最多提交条数
const WINDOW = 3600;     // 秒

export default {
  async fetch(request, env) {
    const cors = {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Headers': 'Content-Type',
      'Access-Control-Allow-Methods': 'POST, OPTIONS'
    };

    if (request.method === 'OPTIONS') return new Response(null, { status: 204, headers: cors });
    if (request.method === 'GET') return json({ ok: true, msg: '反馈中转在线' }, 200, cors);
    if (request.method !== 'POST') return json({ ok: false, msg: '只接受 POST' }, 405, cors);

    let data;
    try {
      data = await request.json();
    } catch (e) {
      return json({ ok: false, msg: '请求体不是 JSON' }, 400, cors);
    }

    const title = String(data.title || '').trim().slice(0, MAX_TITLE);
    const body = String(data.body || '').trim().slice(0, MAX_BODY);
    if (!body) return json({ ok: false, msg: '内容为空' }, 400, cors);

    // 轻量限流：把计数写进 Cache API，不额外依赖 KV
    const ip = request.headers.get('CF-Connecting-IP') || 'unknown';
    const cache = caches.default;
    const key = new Request(`https://rate.local/${encodeURIComponent(ip)}`);
    const hit = await cache.match(key);
    const used = hit ? (parseInt(await hit.text(), 10) || 0) : 0;
    if (used >= LIMIT) return json({ ok: false, msg: '提交过于频繁，请稍后再试' }, 429, cors);
    await cache.put(
      key,
      new Response(String(used + 1), { headers: { 'Cache-Control': `max-age=${WINDOW}` } })
    ).catch(() => {});

    const repo = (env.REPO || '').trim();
    if (!repo || !env.GH_TOKEN) return json({ ok: false, msg: '中转未配置仓库凭据' }, 500, cors);

    const labels = (env.LABELS || 'feedback').split(',').map(s => s.trim()).filter(Boolean);
    const resp = await fetch(`https://api.github.com/repos/${repo}/issues`, {
      method: 'POST',
      headers: {
        'Authorization': `Bearer ${env.GH_TOKEN}`,
        'Accept': 'application/vnd.github+json',
        'X-GitHub-Api-Version': '2022-11-28',
        'User-Agent': 'suixing-feedback-relay',
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({
        title: `[反馈] ${title || '应用反馈'}`,
        body,
        labels
      })
    });

    const j = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      return json({ ok: false, msg: j.message || `仓库接口返回 ${resp.status}` }, 502, cors);
    }
    return json({ ok: true, number: j.number, url: j.html_url }, 200, cors);
  }
};

function json(o, status, cors) {
  return new Response(JSON.stringify(o), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8', ...cors }
  });
}
