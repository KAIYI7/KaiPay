// node --test deploy/offline/worker.test.mjs
// Runs the Worker in front of a pretend demo on this computer. Cloudflare itself isn't part of it.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { afterEach, beforeEach, mock, test } from 'node:test';
import worker from './worker.mjs';

const site = 'https://demo.example.com';
const realFetch = globalThis.fetch;
let server, answer, seen, started;

beforeEach(async () => {
  seen = [];
  answer = (request, response) => response.end('the demo');
  server = createServer(async (request, response) => {
    let body = '';
    for await (const part of request) body += part;
    seen.push({ method: request.method, url: request.url, headers: request.headers, body });
    started?.();
    answer(request, response);
  });
  await new Promise((ready) => server.listen(0, '127.0.0.1', ready));
  // At Cloudflare, fetch() with the visitor's request goes to the demo. Here it goes to the pretend one.
  const { port } = server.address();
  mock.method(globalThis, 'fetch', (request, options) => {
    assert.ok(request.url.startsWith(`${site}/`), 'the Worker must only ask the demo');
    return realFetch(new Request(request.url.replace(site, `http://127.0.0.1:${port}`), request), options);
  });
});
afterEach(() => {
  mock.timers.reset();
  mock.restoreAll();
  started = undefined;
  server.closeAllConnections();
  server.close();
});

// As Cloudflare hands it to the Worker: redirects are not followed, and the visitor's address is in CF-Connecting-IP.
const visit = (path, { headers, ...options } = {}) => worker.fetch(new Request(site + path, {
  redirect: 'manual', headers: { 'CF-Connecting-IP': '192.0.2.1', ...headers }, ...options,
}));
async function assertOffline(response) {
  assert.equal(response.status, 503);
  assert.match(response.headers.get('content-type'), /^text\/html/);
  assert.equal(response.headers.get('cache-control'), 'no-store, no-transform');
  assert.equal(response.headers.get('x-robots-tag'), 'noindex');
  assert.equal(response.headers.get('x-content-type-options'), 'nosniff');
  assert.ok(response.headers.get('retry-after'));
  assert.match(await response.text(), /offline right now/);
}

test('up: a page passes through unchanged, with every cookie', async () => {
  answer = (request, response) => {
    response.writeHead(200, { 'Set-Cookie': ['a=1; Secure', 'b=2; HttpOnly'], 'Cache-Control': 'no-store, no-transform', 'X-Own': 'yes' });
    response.end('the demo');
  };
  const response = await visit('/payments?page=2', { headers: { Cookie: 'SESSION=abc' } });
  assert.equal(response.status, 200);
  assert.equal(await response.text(), 'the demo');
  assert.deepEqual(response.headers.getSetCookie(), ['a=1; Secure', 'b=2; HttpOnly']);
  assert.equal(response.headers.get('cache-control'), 'no-store, no-transform');
  assert.equal(response.headers.get('x-own'), 'yes');
  assert.equal(seen[0].url, '/payments?page=2');
  assert.equal(seen[0].headers.cookie, 'SESSION=abc');
});

test("up: nginx's own answers pass through, also the page during a reset", async () => {
  for (const status of [301, 403, 404, 429, 500, 503]) {
    answer = (request, response) => response.writeHead(status, { Location: '/elsewhere' }).end(`own ${status}`);
    const response = await visit('/');
    assert.equal(response.status, status);
    assert.equal(response.headers.get('location'), '/elsewhere');
    assert.equal(await response.text(), `own ${status}`);
  }
});

test('up: an answer that comes in parts is passed on at once, and may take longer than the limit', async () => {
  mock.timers.enable({ apis: ['setTimeout'] });
  let finish;
  answer = (request, response) => {
    response.write('first ');
    finish = () => response.end('last');
  };
  const response = await visit('/');
  const parts = response.body.pipeThrough(new TextDecoderStream()).getReader();
  assert.equal((await parts.read()).value, 'first ');
  mock.timers.tick(60_000);
  finish();
  assert.equal((await parts.read()).value, 'last');
});

test('up: a POST arrives with its body, cookie and CSRF token, and its answer passes through', async () => {
  answer = (request, response) => response.writeHead(201).end('{"id":"1"}');
  const response = await visit('/v1/payments', {
    method: 'POST', body: '{"amountCents":5000}', headers: { Cookie: 'SESSION=abc', 'X-CSRF-TOKEN': 'token', Origin: site },
  });
  assert.equal(response.status, 201);
  assert.equal(await response.text(), '{"id":"1"}');
  const { method, body, headers } = seen[0];
  assert.deepEqual([method, body, headers.cookie, headers['x-csrf-token'], headers.origin], ['POST', '{"amountCents":5000}', 'SESSION=abc', 'token', site]);
});

test("the demo gets the visitor's real address, whatever the visitor sends", async () => {
  await visit('/', { headers: { 'X-Real-IP': '203.0.113.9' } });
  await visit('/v1/auth/csrf', { headers: { 'X-Real-IP': '203.0.113.9' } });
  assert.deepEqual(seen.map(({ headers }) => headers['x-real-ip']), ['192.0.2.1', '192.0.2.1']);
});

test('down: the errors of Cloudflare and of the tunnel become the offline page', async () => {
  for (const status of [502, 504, 520, 521, 522, 523, 524, 525, 526, 530]) {
    answer = (request, response) => response.writeHead(status).end('error code: 1033');
    await assertOffline(await visit('/'));
  }
});

test('down: no connection at all', async () => {
  await new Promise((closed) => server.close(closed));
  await assertOffline(await visit('/ledger'));
  assert.equal((await visit('/', { method: 'HEAD' })).status, 503);
});

test('slow: no answer for ten seconds becomes the offline page, and not earlier', { timeout: 5_000 }, async () => {
  mock.timers.enable({ apis: ['setTimeout'] });
  answer = () => {};
  const arrived = new Promise((resolve) => { started = resolve; });
  let done = false;
  const response = visit('/').finally(() => { done = true; });
  await arrived;
  mock.timers.tick(9_999);
  await new Promise(setImmediate);
  assert.equal(done, false);
  mock.timers.tick(1);
  await assertOffline(await response);
});

test('down: KaiPay\'s requests, the uptime check and a POST keep the real error', async () => {
  answer = (request, response) => response.writeHead(530).end('error code: 1033');
  for (const [path, method] of [['/v1/auth/me', 'GET'], ['/up', 'GET'], ['/', 'POST']]) {
    const response = await visit(path, { method });
    assert.equal(response.status, 530);
    assert.equal(await response.text(), 'error code: 1033');
  }
});

test('http leads to https, also while the demo is off', async () => {
  for (const address of ['http://demo.example.com', 'http://demo.example.com:8080']) {
    const response = await worker.fetch(new Request(`${address}/ledger?page=2`));
    assert.equal(response.status, 301);
    assert.equal(response.headers.get('location'), `${site}/ledger?page=2`);
  }
  assert.equal(seen.length, 0);
});

test('the offline page loads nothing, fits a phone, and never says that all is well', async () => {
  await new Promise((closed) => server.close(closed));
  const response = await visit('/');
  assert.match(response.headers.get('content-security-policy'), /default-src 'none'/);
  const html = await response.text();
  assert.doesNotMatch(html, /<script|<img|<link|<iframe|src=|url\(|@import|http-equiv/i);
  assert.match(html, /name="viewport" content="width=device-width/);
  assert.match(html, /lang="zh-CN"/);
  assert.match(html, /https:\/\/youtu\.be\//);
  assert.match(html, /https:\/\/github\.com\/KAIYI7\/KaiPay"/);
  assert.doesNotMatch(html, /NO-ALARM/);
});
