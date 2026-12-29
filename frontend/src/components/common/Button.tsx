import React from 'react';
import { Link, LinkProps } from 'react-router-dom';
import { clsx } from 'clsx';
import { twMerge } from 'tailwind-merge';

interface ButtonLook {
  variant?: 'primary' | 'secondary' | 'outline' | 'danger' | 'ghost';
  size?: 'sm' | 'md' | 'lg';
}

interface ButtonProps extends React.ButtonHTMLAttributes<HTMLButtonElement>, ButtonLook {
  isLoading?: boolean;
}

// In a table on one line: Chinese text would otherwise stand upright in a narrow column.
const baseStyles =
  '[td_&]:whitespace-nowrap inline-flex items-center justify-center font-medium rounded-lg transition-colors focus:outline-none focus:ring-2 focus:ring-offset-2 focus:ring-offset-slate-900 disabled:opacity-50 disabled:cursor-not-allowed';

const sizeStyles = {
  sm: 'px-3 py-2 text-sm min-h-9',
  md: 'px-4 py-2 text-sm',
  lg: 'px-5 py-2.5 text-base',
};

const variantStyles = {
  primary: 'bg-emerald-700 hover:bg-emerald-800 text-white focus:ring-emerald-400',
  secondary: 'bg-slate-700 hover:bg-slate-600 text-slate-100 focus:ring-slate-400',
  outline: 'border border-slate-700 hover:bg-slate-800 text-slate-200 focus:ring-slate-400',
  danger: 'bg-rose-600 hover:bg-rose-500 text-white focus:ring-rose-500',
  ghost: 'hover:bg-slate-800 text-slate-300 hover:text-white focus:ring-slate-400',
};

const look = ({ variant = 'primary', size = 'md' }: ButtonLook, className?: string) =>
  twMerge(clsx(baseStyles, sizeStyles[size], variantStyles[variant], className));

/** A link that looks like a button. A button inside a link would be two stops for the keyboard. */
export const ButtonLink = ({ variant, size, className, ...props }: LinkProps & ButtonLook & { className?: string }) =>
  <Link className={look({ variant, size }, className)} {...props} />;

export const Button: React.FC<ButtonProps> = ({
  children,
  variant,
  size,
  isLoading = false,
  className,
  disabled,
  ...props
}) => {
  return (
    <button
      className={look({ variant, size }, className)}
      disabled={disabled || isLoading}
      {...props}
    >
      {isLoading && (
        <svg
          className="animate-spin -ml-1 mr-2 h-4 w-4 text-current"
          xmlns="http://www.w3.org/2000/svg"
          fill="none"
          viewBox="0 0 24 24"
        >
          <circle className="opacity-25" cx="12" cy="12" r="10" stroke="currentColor" strokeWidth="4" />
          <path
            className="opacity-75"
            fill="currentColor"
            d="M4 12a8 8 0 018-8V0C5.373 0 0 5.373 0 12h4zm2 5.291A7.962 7.962 0 014 12H0c0 3.042 1.135 5.824 3 7.938l3-2.647z"
          />
        </svg>
      )}
      {children}
    </button>
  );
};
