import React from 'react';
import { clsx } from 'clsx';
import { twMerge } from 'tailwind-merge';

interface InputProps extends React.InputHTMLAttributes<HTMLInputElement> {
  label?: string;
  error?: string;
  helperText?: string;
}

export const Input: React.FC<InputProps> = ({
  label,
  error,
  helperText,
  className,
  id,
  ...props
}) => {
  const inputId = id || (label ? label.toLowerCase().replace(/\s+/g, '-') : undefined);
  const messageId = inputId && (error || helperText) ? `${inputId}-message` : undefined;

  return (
    <div className="w-full">
      {label && (
        <label htmlFor={inputId} className="block text-xs font-medium text-slate-300 mb-1.5">
          {label}
        </label>
      )}
      <input
        id={inputId}
        aria-invalid={!!error || undefined}
        aria-describedby={messageId}
        className={twMerge(
          clsx(
            'w-full bg-slate-900/90 border rounded-lg px-3.5 py-2 text-sm text-slate-100 placeholder-slate-400 transition-colors focus:outline-none focus:ring-2 focus:ring-emerald-500 focus:border-transparent',
            error ? 'border-rose-500 focus:ring-rose-500' : 'border-slate-700 hover:border-slate-600',
            className
          )
        )}
        {...props}
      />
      {error && <p id={messageId} className="text-xs text-rose-400 mt-1">{error}</p>}
      {helperText && !error && <p id={messageId} className="text-xs text-slate-400 mt-1">{helperText}</p>}
    </div>
  );
};
