import React from 'react';
import { clsx } from 'clsx';
import { twMerge } from 'tailwind-merge';

interface CardProps extends React.HTMLAttributes<HTMLDivElement> {
  title?: string;
  subtitle?: string;
  action?: React.ReactNode;
  /** The content, such as a table, reaches the edges of the card. The heading doesn't. */
  flush?: boolean;
}

export const Card: React.FC<CardProps> = ({
  children,
  title,
  subtitle,
  action,
  flush,
  className,
  ...props
}) => {
  return (
    <div
      className={twMerge(
        clsx('bg-slate-800/80 border border-slate-700/80 rounded-xl p-5 min-w-0', flush && 'p-0 overflow-hidden', className)
      )}
      {...props}
    >
      {(title || action) && (
        <div className={clsx('flex flex-wrap items-center justify-between gap-3 border-b border-slate-700/50 pb-3', flush ? 'px-5 pt-5' : 'mb-4')}>
          <div>
            {title && <h2 className="text-base font-semibold text-slate-100">{title}</h2>}
            {subtitle && <p className="text-xs text-slate-400 mt-0.5">{subtitle}</p>}
          </div>
          {action && <div>{action}</div>}
        </div>
      )}
      {children}
    </div>
  );
};
