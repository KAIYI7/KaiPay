import { readFileSync } from 'node:fs';
import { isValidElement, ReactNode } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { App } from '../App';
import { resetSessionTransport } from '../api/fetchClient';
import { SessionUser } from '../context/AuthContext';
import { ApiError } from '../models/api';
import { formatDate, formatTime } from '../utils/formatters';
import { en } from './en';
import { languageKey, LanguageProvider, useLanguage } from './language';
import { LanguageSwitch } from './LanguageSwitch';
import { serverZhCN } from './server-zh-CN';
import { zhCN } from './zh-CN';

const backend = (path: string) => readFileSync(`../backend/src/main/java/com/lky/kaipay/${path}`, 'utf8');
const enumNames = (source: string, ending: string) => Array.from(source.matchAll(new RegExp(`^ {4}([A-Z][A-Z_]+)${ending}`, 'gm')), (match) => match[1]);

afterEach(() => {
  cleanup(); resetSessionTransport(); vi.unstubAllGlobals(); vi.restoreAllMocks();
  localStorage.clear(); document.documentElement.lang = ''; document.title = '';
});

describe('the dictionaries', () => {
  /** Every text by its path. A text with values is written out with a marker for each, so that a dropped one shows. */
  function texts(value: unknown, path = ''): [string, string][] {
    if (typeof value === 'string') return [[path, value]];
    if (typeof value === 'function') {
      const written = value(...Array.from({ length: value.length }, (_, index) => `⟦${index}⟧`)) as ReactNode;
      return [[`${path}(${value.length})`, isValidElement(written) ? renderToStaticMarkup(written) : String(written)]];
    }
    return Object.entries(value as object).flatMap(([key, inner]) => texts(inner, path ? `${path}.${key}` : key));
  }
  const english = texts(en);
  const chinese = new Map(texts(zhCN));
  const markers = (text: string) => [...new Set(text.match(/⟦\d⟧/g))].sort();

  it('have the same texts with the same values in them', () => {
    expect(english.length).toBeGreaterThan(500);
    expect([...chinese.keys()].sort()).toEqual(english.map(([path]) => path).sort());
    for (const [path, text] of english) {
      expect(chinese.get(path)?.trim(), path).toBeTruthy();
      expect(markers(chinese.get(path)!), path).toEqual(markers(text));
    }
  });
  it('keep every number, amount, code and address of the English text', () => {
    // Written-out numbers are left to a reader; what is written in digits or capitals must not change.
    const facts = (text: string) => text.match(/RM ?[\d,.]*\d|\b\d[\d,.]*\d\b|\b[A-Z]{3,}(?:_[A-Z]+)*\b|https?:\/\/[^\s。，]+|[\w.]+@[\w.]+\w|SIM-\d*/g) ?? [];
    // The banner of the checkout is all in capitals.
    for (const [path, text] of english) if (path !== 'checkout.banner') for (const fact of facts(text)) expect(chinese.get(path), path).toContain(fact.replace(/[.,]$/, ''));
  });
  it('say in both languages that nothing is real', () => {
    const says = (path: string, words: string) => expect(chinese.get(path), path).toContain(words);
    says('signIn.simulated', '仅限模拟支付');
    says('setup.intro', '仅限模拟支付');
    says('layout.simulatedPayments', '模拟支付');
    says('layout.noRealMoney', '没有真实资金流动');
    says('dashboard.noRealMoney', '仅限模拟支付和模拟出款；没有真实资金流动');
    says('checkout.intro', '不会有真实资金流动');
    says('checkout.banner', '不会有真实资金流动');
    says('checkout.states.capturedHelp', '没有真实资金流动');
    says('integration.intro(1)', '不会有真实资金流动');
    says('payouts.subtitle', '没有银行转账，也没有真实资金');
    says('stepper.subtitle', '不涉及银行结算');
    says('payment.mechanicsHelp', '不涉及银行结算');
    // A text that says "simulated" in English says it in Chinese too.
    for (const [path, text] of english) if (/simulat/i.test(text)) says(path, '模拟');
  });
  it('translate every error code a merchant user can get', () => {
    const source = backend('common/exception/ErrorCode.java');
    const [merchants, administrators] = source.split('// Administrators only');
    expect(administrators).toBeTruthy();
    const client = ['NETWORK_ERROR', 'SESSION_NOT_READY', 'REQUEST_FAILED'];
    expect(Object.keys(serverZhCN.errors).sort()).toEqual([...enumNames(merchants, '\\('), ...client].sort());
    expect(Object.keys(serverZhCN.fields).sort()).toEqual(enumNames(backend('common/api/FieldErrorCode.java'), '[,;]').sort());
  });
  it('explain a reconciliation result as the server does, and say each time that nothing was changed', () => {
    const source = backend('reconciliation/service/ReconciliationQueryService.java');
    const explanations = new Map(Array.from(source.matchAll(/Map\.entry\("([A-Z_]+)", "([^"]+)"\)/g), (match) => [match[1], match[2]]));
    expect(source).toContain('EXPLANATIONS.get(type) + " Reconciliation made no financial changes."');
    expect(Object.keys(serverZhCN.reconciliation).sort()).toEqual([...explanations.keys()].sort());
    for (const [type, text] of Object.entries(serverZhCN.reconciliation)) {
      expect(text, type).toMatch(/。对账没有更改任何财务数据。$/);
      expect(text.match(/[A-Z]{3,}/g), type).toEqual(explanations.get(type)!.match(/\b[A-Z]{3,}\b/g));
    }
  });
});

function Probe({ failure }: { failure?: unknown }) {
  const { language, t, errorText } = useLanguage();
  return <><p>Language {language}</p><p>{t.common.refresh}</p><p data-testid="error">{failure ? errorText(failure, 'nothing said') : ''}</p></>;
}
const choose = (value: string) => fireEvent.change(screen.getByRole('combobox', { name: /^(Language|语言)$/ }), { target: { value } });

describe('the language choice', () => {
  const show = (failure?: unknown) => render(<LanguageProvider><LanguageSwitch /><Probe failure={failure} /></LanguageProvider>);

  it('starts in English, stores nothing by itself, then switches and is remembered', () => {
    const { unmount } = show();
    expect(screen.getByText('Refresh')).toBeTruthy();
    expect(document.documentElement.lang).toBe('en');
    expect(document.title).toBe('KaiPay | Event-Driven Payment Platform');
    expect(localStorage.length).toBe(0);
    expect(screen.getAllByRole('option').map((option) => [option.textContent, option.getAttribute('lang')])).toEqual([['English', 'en'], ['简体中文', 'zh-CN']]);

    choose('zh-CN');
    expect(screen.getByText('刷新')).toBeTruthy();
    expect(document.documentElement.lang).toBe('zh-CN');
    expect(document.title).toBe('KaiPay | 事件驱动的支付平台');
    expect({ ...localStorage }).toEqual({ [languageKey]: 'zh-CN' });
    unmount(); show();
    expect(screen.getByText('刷新')).toBeTruthy();
    choose('en');
    expect(screen.getByText('Refresh')).toBeTruthy();
    expect(document.documentElement.lang).toBe('en');
  });
  it.each(['', 'zh', 'ms', 'toString', '__proto__'])('falls back to English for the stored value %j', (value) => {
    localStorage.setItem(languageKey, value);
    show();
    expect(screen.getByText('Language en')).toBeTruthy();
  });
  it('still switches when the browser refuses storage', () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => { throw new Error('refused'); });
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('refused'); });
    show();
    choose('zh-CN');
    expect(screen.getByText('刷新')).toBeTruthy();
  });
  it('translates an error by its code, and shows the English message of a code it does not know', () => {
    const error = (code?: string) => new ApiError({ status: 409, error: 'Conflict', code, message: 'The merchant is not active', path: '', timestamp: '' });
    localStorage.setItem(languageKey, 'zh-CN');
    const text = (failure: unknown) => { cleanup(); show(failure); return screen.getByTestId('error').textContent; };
    expect(text(error('MERCHANT_NOT_ACTIVE'))).toBe('商户不是有效状态。');
    expect(text(error('SOMETHING_NEW'))).toBe('The merchant is not active');
    expect(text(error('toString'))).toBe('The merchant is not active');
    expect(text(error())).toBe('The merchant is not active');
    expect(text(new Error(''))).toBe('nothing said');
    localStorage.clear();
    expect(text(error('MERCHANT_NOT_ACTIVE'))).toBe('The merchant is not active');
  });
  it('writes dates and times in the language', () => {
    const at = new Date(2026, 11, 3, 13, 5, 9);
    expect(formatDate(at.toISOString())).toBe('Dec 3, 2026, 13:05:09');
    expect(formatDate(at.toISOString(), 'zh-CN')).toBe('2026年12月3日 13:05:09');
    expect([formatTime(at), formatTime(at, 'zh-CN')]).toEqual([at.toLocaleTimeString(), '13:05:09']);
    expect(formatTime(new Date(2026, 11, 3, 0, 5, 9), 'zh-CN')).toBe('00:05:09');
  });
});

describe('the app', () => {
  const shop = { id: '10000000-0000-0000-0000-000000000001', name: 'First shop' };
  const merchant: SessionUser = { id: 'user-merchant', username: 'shop.user', roles: ['MERCHANT'], merchants: [shop] };
  const admin: SessionUser = { id: 'user-admin', username: 'admin.user', roles: ['ADMIN'], merchants: [] };
  const credential = 'kp_int_m_00000000000000aa.' + 'S'.repeat(43);
  let current: SessionUser | null;
  let revoke: () => Response;
  let signIn: () => Response;
  const answer = (data: unknown, status = 200) => new Response(JSON.stringify(status < 400 ? { data } : data), { status });
  beforeEach(() => {
    vi.stubGlobal('BroadcastChannel', undefined);
    window.history.replaceState({}, '', '/');
    current = null;
    signIn = () => answer({ message: 'Authentication required', code: 'UNAUTHORIZED' }, 401);
    let keys: unknown[] = [];
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
      const path = String(input);
      if (path === '/v1/auth/csrf') return answer({ token: 'csrf', headerName: 'X-CSRF-TOKEN' });
      if (path === '/v1/auth/me') return current ? answer(current) : answer({ message: 'Authentication required', code: 'UNAUTHORIZED' }, 401);
      if (path === '/v1/auth/login') return signIn();
      if (path === '/v1/auth/logout') { current = null; return new Response(null, { status: 204 }); }
      if (path === '/v1/merchant-integration/callback') return answer({ enabled: false, operatorManaged: false, allowedOrigins: [], active: null, latest: null, rotatableUrl: null, tests: [] });
      if (path === '/v1/merchant-integration/return-url') return answer({ enabled: false, allowedOrigins: [], approved: null, shown: false, open: null, refused: null });
      if (path.endsWith('/revoke')) return revoke();
      if (path.startsWith('/v1/merchant-integration')) {
        if (init.method === 'POST') {
          keys = [{ keyId: 'm_00000000000000aa', createdBy: { userId: merchant.id, username: merchant.username }, createdAt: '2026-12-23T01:00:00Z', revokedAt: null, revokedBy: null }];
          return answer({ integrationId: 'integration', key: keys[0], credential }, 201);
        }
        return answer({ enabled: true, operatorManaged: false, merchantId: shop.id, integrationId: null, keys });
      }
      return answer({ content: [], totalElements: 0, totalPages: 0, last: true });
    }));
  });

  it('switches on the sign-in page, words an earlier failure again, and keeps the choice after sign-out', async () => {
    render(<App />);
    expect(await screen.findByRole('heading', { name: 'Sign in to KaiPay' })).toBeTruthy();
    fireEvent.change(screen.getByLabelText('Username'), { target: { value: 'shop.user' } });
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'wrong' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    expect((await screen.findByRole('alert')).textContent).toBe(en.signIn.failed);
    choose('zh-CN');
    expect(screen.getByRole('heading', { name: '登录 KaiPay' })).toBeTruthy();
    expect(screen.getByRole('alert').textContent).toBe(zhCN.signIn.failed);
    expect(screen.getByLabelText<HTMLInputElement>('用户名').value).toBe('shop.user');

    cleanup(); current = merchant;
    render(<App />);
    fireEvent.click(await screen.findByRole('button', { name: '退出登录' }));
    expect(await screen.findByRole('heading', { name: '登录 KaiPay' })).toBeTruthy();
    expect({ ...localStorage }).toEqual({ [languageKey]: 'zh-CN' });
  });
  it.each([['en', en], ['zh-CN', zhCN]] as const)('says that KaiPay is unavailable, not that the password is wrong, if a sign-in cannot be checked (%s)', async (language, t) => {
    localStorage.setItem(languageKey, language);
    signIn = () => answer({ message: 'KaiPay is temporarily unavailable; try again in a few seconds', code: 'TEMPORARILY_UNAVAILABLE' }, 503);
    render(<App />);
    fireEvent.change(await screen.findByLabelText(t.signIn.username), { target: { value: 'shop.user' } });
    fireEvent.change(screen.getByLabelText(t.signIn.password), { target: { value: 'right' } });
    fireEvent.click(screen.getByRole('button', { name: t.signIn.submit }));
    expect(await screen.findByRole('heading', { name: t.session.unavailable })).toBeTruthy();
    expect(screen.getByRole('status').textContent).toMatch({ en: /cannot check who you are .* or that your password is wrong/, 'zh-CN': /无法确认您的身份.*也不表示密码有误/ }[language]);
    expect(screen.queryByText(t.signIn.failed)).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: t.common.retry }));
    expect(await screen.findByRole('heading', { name: t.signIn.title })).toBeTruthy();
  });
  it('keeps a credential that is shown once, and words its page and an error in the new language', async () => {
    current = merchant;
    window.history.replaceState({}, '', '/integration');
    render(<App />);
    fireEvent.click(await screen.findByRole('button', { name: 'Create API key' }));
    expect(await screen.findByText(credential)).toBeTruthy();
    choose('zh-CN');
    expect(screen.getByText(credential)).toBeTruthy();
    expect(screen.getByText(zhCN.shownOnce.heading)).toBeTruthy();
    expect(within(screen.getByRole('navigation', { name: '支付工作区' })).getByRole('link', { name: '集成' })).toBeTruthy();

    revoke = () => answer({ message: 'The key is already revoked', code: 'API_KEY_ALREADY_REVOKED' }, 409);
    fireEvent.click(await screen.findByRole('button', { name: '吊销 m_00000000000000aa' }));
    fireEvent.click(screen.getByRole('button', { name: '立即吊销 m_00000000000000aa' }));
    expect(await screen.findByText('此密钥已经吊销。')).toBeTruthy();
    choose('en');
    expect(screen.getByText('The key is already revoked')).toBeTruthy();
  });
  it('stays in English for an administrator, whatever this device remembers', async () => {
    localStorage.setItem(languageKey, 'zh-CN');
    current = admin;
    render(<App />);
    expect(await screen.findByRole('link', { name: 'Outbox Stream' })).toBeTruthy();
    await waitFor(() => expect(document.documentElement.lang).toBe('en'));
    expect(screen.getByRole('button', { name: 'Sign out' })).toBeTruthy();
    expect(screen.queryByRole('combobox', { name: 'Language' })).toBeNull();
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'Sign out' })); });
    expect(await screen.findByRole('heading', { name: '登录 KaiPay' })).toBeTruthy();
  });
});
