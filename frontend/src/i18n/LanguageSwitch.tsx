import { Languages } from 'lucide-react';
import { Language, languageNames, useLanguage } from './language';

/** Each language is written in itself, so that a reader who can't read the current one still finds it. */
export function LanguageSwitch({ className = '' }: { className?: string }) {
  const { language, setLanguage, t } = useLanguage();
  if (!setLanguage) return null;
  return <label className={`inline-flex items-center gap-1.5 text-slate-300 ${className}`}>
    <Languages aria-hidden="true" className="w-4 h-4 shrink-0 text-slate-400" />
    <select aria-label={t.language} value={language} onChange={(event) => setLanguage(event.target.value as Language)}
      className="min-h-10 bg-slate-800 border border-slate-700 rounded-lg px-2 text-sm text-slate-100">
      {languageNames.map((item) => <option key={item.language} value={item.language} lang={item.language}>{item.name}</option>)}
    </select>
  </label>;
}
