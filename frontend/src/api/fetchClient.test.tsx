import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { apiRequest, resetSessionTransport } from './fetchClient';

beforeEach(() => resetSessionTransport());
afterEach(() => vi.unstubAllGlobals());

describe('no valid answer', () => {
  const said = 'KaiPay gave no valid answer, so the result of the request is not known.';

  it.each([
    ['the network fails', () => Promise.reject(new TypeError('Failed to fetch'))],
    ['a proxy answers with a page of its own', () => Promise.resolve(new Response('<!doctype html><p>Sign in to this Wi-Fi</p>', { status: 200 }))],
    ['the answer is empty', () => Promise.resolve(new Response('', { status: 200 }))],
  ])('says so in words for people when %s', async (_, fetched) => {
    vi.stubGlobal('fetch', vi.fn(fetched));
    await expect(apiRequest('/v1/payments')).rejects.toMatchObject({ status: 0, code: 'NETWORK_ERROR', message: said });
  });

  it('is not what an answer without content is', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(null, { status: 204 })));
    await expect(apiRequest('/v1/payments')).resolves.toBeUndefined();
  });
});
