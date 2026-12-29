// Runs at Cloudflare, in front of the demo's pages. While the computer with the demo is off, visitors get the page below
// instead of Cloudflare's error. Whatever the demo answers itself passes through unchanged. See "When it is off" in ../README.md.
const page = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>KaiPay demo: offline right now</title>
<style>
body { margin: 0; min-height: 100vh; display: grid; place-items: center; background: #020617; color: #f1f5f9; font: 16px/1.5 system-ui, sans-serif; }
main { max-width: 30rem; padding: 1.5rem; }
h1 { font-size: 1.5rem; }
a { color: #93c5fd; }
</style>
</head>
<body>
<main>
<h1>The KaiPay demo is offline right now</h1>
<p>It runs on a single computer, which doesn't answer at the moment. It may be switched off or being updated. Please try again later.</p>
<p>Until then, <a href="https://youtu.be/PY0rIkNpsR0">watch a video of KaiPay</a> (2:33) or <a href="https://github.com/KAIYI7/KaiPay">read the code on GitHub</a>.</p>
<p>KaiPay is a portfolio project that simulates payments. No real money moves.</p>
<p lang="zh-CN">KaiPay 演示目前离线，请稍后再试。您可以先<a href="https://youtu.be/PY0rIkNpsR0">观看视频</a>，或<a href="https://github.com/KAIYI7/KaiPay">在 GitHub 上查看代码</a>。</p>
</main>
</body>
</html>
`;

function offline() {
  return new Response(page, {
    status: 503,
    headers: {
      'Content-Type': 'text/html; charset=utf-8',
      'Retry-After': '3600',
      // As in ../nginx: "no-transform" keeps Cloudflare from adding a script.
      'Cache-Control': 'no-store, no-transform',
      'Content-Security-Policy': "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
      'Strict-Transport-Security': 'max-age=31536000',
      'X-Content-Type-Options': 'nosniff',
      'Referrer-Policy': 'no-referrer',
      'X-Robots-Tag': 'noindex',
    },
  });
}

// The tunnel answers 502 or 504 if it can't reach nginx, and Cloudflare 520 to 530 if it can't reach the tunnel. nginx
// gives none of them for a page. Its own 503, "back in a few minutes", passes through.
const nobodyThere = (status) => status === 502 || status === 504 || (status >= 520 && status <= 530);

export default {
  async fetch(request) {
    const url = new URL(request.url);
    // nginx does the same, but not while it is off.
    if (url.protocol === 'http:') {
      url.protocol = 'https:';
      url.port = '';
      return Response.redirect(url.href, 301);
    }

    // The demo limits each visitor by address. Cloudflare takes the address for the demo from this header, so a visitor
    // must not be able to choose it.
    const headers = new Headers(request.headers);
    headers.set('X-Real-IP', request.headers.get('CF-Connecting-IP'));
    const forwarded = new Request(request, { headers });

    // KaiPay's own requests should not come here at all, and the uptime check has to see the real answer.
    const forPage = ['GET', 'HEAD'].includes(request.method) && url.pathname !== '/up' && !url.pathname.startsWith('/v1/');
    if (!forPage) return fetch(forwarded);

    // nginx sends a page at once. A computer that has just gone to sleep doesn't answer at all.
    const waiting = new AbortController();
    const timer = setTimeout(() => waiting.abort(), 10_000);
    try {
      const answer = await fetch(forwarded, { signal: waiting.signal });
      return nobodyThere(answer.status) ? offline() : answer;
    } catch {
      return offline();
    } finally {
      // Only the wait for the first byte is limited, not the download on a slow phone.
      clearTimeout(timer);
    }
  },
};
