import { ReactNode, useEffect, useId, useRef, useState } from 'react';
import { useLanguage } from '../../i18n/language';
import { Button } from './Button';
import { CopyButton } from './CopyButton';

/** A value that the server never shows again. The caller keeps it in its own state and drops it on done. */
export function ShownOnce({ value, texts, children, done }:
  { value: string; texts: { name: string; copy: string; copyFailed: string; lost: string }; children: ReactNode; done: () => void }) {
  const { t } = useLanguage();
  const [copy, setCopy] = useState<'copied' | 'failed' | null>(null);
  const heading = useRef<HTMLParagraphElement>(null);
  useEffect(() => { heading.current?.focus(); }, []);
  const label = useId();
  return <div className="rounded-lg border border-amber-500/40 bg-amber-950/30 p-4 space-y-3 text-sm text-slate-300 max-w-3xl">
    <p ref={heading} tabIndex={-1} className="font-semibold text-slate-100 focus:outline-none">{t.shownOnce.heading}</p>
    <p>{children}</p>
    <div><p id={label} className="text-xs text-slate-400 first-letter:uppercase">{texts.name}</p>
      <div className="flex items-center gap-2"><code aria-describedby={label} className="font-mono text-slate-100 break-all select-all">{value}</code>
        <CopyButton text={value} label={texts.copy} onResult={(copied) => setCopy(copied ? 'copied' : 'failed')} /></div></div>
    <p role="status">{copy === 'copied' ? t.shownOnce.copied : copy === 'failed' ? texts.copyFailed : ''}</p>
    <p>{texts.lost}</p>
    <Button size="sm" variant="outline" onClick={done}>{t.shownOnce.done}</Button>
  </div>;
}
