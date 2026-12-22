import { ReactNode, useEffect, useRef, useState } from 'react';
import { Button } from './Button';
import { CopyButton } from './CopyButton';

/** A value that the server never shows again. The caller keeps it in its own state and drops it on done. */
export function ShownOnce({ name, value, children, lost, done }:
  { name: string; value: string; children: ReactNode; lost: string; done: () => void }) {
  const [copy, setCopy] = useState<'copied' | 'failed' | null>(null);
  const heading = useRef<HTMLParagraphElement>(null);
  useEffect(() => { heading.current?.focus(); }, []);
  const label = `shown-once-${name.replace(/\s+/g, '-')}`;
  return <div className="rounded-lg border border-amber-500/40 bg-amber-950/30 p-4 space-y-3 text-sm text-slate-300 max-w-3xl">
    <p ref={heading} tabIndex={-1} className="font-semibold text-slate-100 focus:outline-none">Shown once. Copy it before you leave this window.</p>
    <p>{children}</p>
    <div><p id={label} className="text-xs text-slate-400 first-letter:uppercase">{name}</p>
      <div className="flex items-center gap-2"><code aria-describedby={label} className="font-mono text-slate-100 break-all select-all">{value}</code>
        <CopyButton text={value} label={`Copy the ${name}`} onResult={(copied) => setCopy(copied ? 'copied' : 'failed')} /></div></div>
    <p role="status">{copy === 'copied' ? 'Copied.' : copy === 'failed' ? `Copying failed. Select the ${name} and copy it yourself.` : ''}</p>
    <p>{lost}</p>
    <Button size="sm" variant="outline" onClick={done}>Done</Button>
  </div>;
}
