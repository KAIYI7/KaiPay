/**
 * True only in the build for the public demo server, made with VITE_PUBLIC_DEMO=true. That build shows the start page
 * instead of the sign-in page, and only the pages that the server's demo mode answers. It protects nothing: the server
 * refuses the rest by itself. A function, so that tests can switch it.
 */
export const isDemo = () => import.meta.env.VITE_PUBLIC_DEMO === 'true';

/** The testing sandbox has fields for free text, so the demo doesn't offer it. */
export const isDemoPath = (path: string) => /^\/(dashboard|payments|checkout-simulator|ledger)(\/|$)/.test(path);
export const newPaymentPath = () => isDemo() ? '/checkout-simulator' : '/sandbox';

/** A page that keeps asking would keep its sandbox in use, so it stops after this time. */
export const DEMO_POLLING_MS = 5 * 60 * 1000;
