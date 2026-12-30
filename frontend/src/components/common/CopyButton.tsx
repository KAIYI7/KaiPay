import React, { useState } from 'react';
import { Copy, Check, X } from 'lucide-react';
import { useLanguage } from '../../i18n/language';

interface CopyButtonProps {
  text: string;
  className?: string;
  /** Names the button when several are shown together. */
  label?: string;
  /** Called once copying has succeeded or failed. */
  onResult?: (copied: boolean) => void;
}

/** Shows success only after the browser confirms the copy; copying can be refused. */
export const CopyButton: React.FC<CopyButtonProps> = ({ text, className = '', label: name, onResult }) => {
  const { t } = useLanguage();
  const label = name ?? t.common.copy;
  const [result, setResult] = useState<'copied' | 'failed' | null>(null);

  const handleCopy = async (e: React.MouseEvent) => {
    e.stopPropagation();
    let copied = false;
    try {
      await navigator.clipboard.writeText(text);
      copied = true;
    } catch {
      copied = false;
    }
    setResult(copied ? 'copied' : 'failed');
    onResult?.(copied);
    setTimeout(() => setResult(null), 2000);
  };

  return (
    <button
      type="button"
      onClick={(e) => void handleCopy(e)}
      title={result === 'copied' ? t.common.copied : result === 'failed' ? t.common.copyFailed : label}
      aria-label={label}
      className={`touch-target inline-flex items-center text-slate-400 hover:text-slate-200 transition-colors p-1 rounded hover:bg-slate-700/50 ${className}`}
    >
      {result === 'copied' ? <Check className="w-3.5 h-3.5 text-emerald-400" /> :
        result === 'failed' ? <X className="w-3.5 h-3.5 text-rose-400" /> : <Copy className="w-3.5 h-3.5" />}
    </button>
  );
};
