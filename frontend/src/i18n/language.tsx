import { createContext, ReactNode, useContext, useEffect, useMemo, useState } from 'react';
import { ApiError, ValidationError } from '../models/api';
import { Payment } from '../models/payment';
import { ReconciliationObservation } from '../models/reconciliation';
import { formatDate, formatTime } from '../utils/formatters';
import { en, Messages } from './en';
import { serverZhCN } from './server-zh-CN';
import { zhCN } from './zh-CN';

/**
 * To add a language: write its two files, then add it here and to `locales` in formatters.ts. The compiler and the
 * tests name everything that is still missing.
 */
const languages = {
  en: { name: 'English', messages: en, server: null },
  'zh-CN': { name: '简体中文', messages: zhCN, server: serverZhCN },
} satisfies Record<string, { name: string; messages: Messages; server: ServerTexts | null }>;
export type Language = keyof typeof languages;
export const languageNames = Object.entries(languages).map(([language, { name }]) => ({ language: language as Language, name }));

/** Translations of what the server writes in English, by the stable code beside it. */
export type ServerTexts = typeof serverZhCN;

/** The choice belongs to this device, not to a user: it is kept at sign-out and tells nothing about the session. */
export const languageKey = 'kaipay-language';
const isLanguage = (value: unknown): value is Language => languageNames.some((item) => item.language === value);
function storedLanguage(): Language {
  try {
    const value = localStorage.getItem(languageKey);
    return isLanguage(value) ? value : 'en';
  } catch { return 'en'; }
}

function texts(language: Language) {
  const { messages, server } = languages[language];
  // The server's English text is right in English, and better than nothing for a code without a translation.
  const translate = (section: Record<string, string> | undefined, code: string | null | undefined) =>
    section && code && Object.keys(section).includes(code) ? section[code] : undefined;
  return {
    language,
    t: messages,
    formatDate: (iso: string) => formatDate(iso, language),
    formatTime: (date: Date) => formatTime(date, language),
    errorText: (failure: unknown, otherwise = ''): string =>
      (failure instanceof ApiError ? translate(server?.errors, failure.code) : undefined) ??
      ((failure instanceof Error && failure.message) || otherwise),
    fieldText: (error: ValidationError) => translate(server?.fields, error.code) ?? error.message,
    failureText: (payment: Pick<Payment, 'failureCode' | 'failureMessage'>) =>
      translate(server?.failures, payment.failureCode) ?? payment.failureMessage,
    explanationText: (observation: Pick<ReconciliationObservation, 'primaryClass' | 'explanation'>) =>
      translate(server?.reconciliation, observation.primaryClass) ?? observation.explanation,
  };
}
interface LanguageState extends ReturnType<typeof texts> {
  /** Null where the language is fixed, so there is nothing to switch. */
  setLanguage: ((language: Language) => void) | null;
}
export type TextLookup = Pick<LanguageState, 't' | 'errorText'>;

const LanguageContext = createContext<LanguageState>({ ...texts('en'), setLanguage: null });

/**
 * @param onlyEnglish for administrators, whose pages are not translated
 * @param payer for the payer's page, which has its own title
 */
export function LanguageProvider({ onlyEnglish = false, payer = false, children }: { onlyEnglish?: boolean; payer?: boolean; children: ReactNode }) {
  const [chosen, setChosen] = useState(storedLanguage);
  const language = onlyEnglish ? 'en' : chosen;
  const state = useMemo((): LanguageState => ({ ...texts(language), setLanguage: onlyEnglish ? null : (next) => {
    setChosen(next);
    // Storage can be refused or full. The choice then lasts until the page is reloaded.
    try { localStorage.setItem(languageKey, next); } catch { /* see above */ }
  } }), [language, onlyEnglish]);
  useEffect(() => {
    document.documentElement.lang = language;
    const { messages } = languages[language];
    document.title = payer ? messages.pay.documentTitle : messages.documentTitle;
  }, [language, payer]);
  return <LanguageContext.Provider value={state}>{children}</LanguageContext.Provider>;
}
export const useLanguage = () => useContext(LanguageContext);
