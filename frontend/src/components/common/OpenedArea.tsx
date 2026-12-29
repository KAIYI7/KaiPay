import { ReactNode, useEffect, useRef } from 'react';

/**
 * Details that open below a list. A long list leaves them out of sight, so they scroll into view and take the focus, and
 * give it back to the button that opened them.
 *
 * of: what was opened, as a new object for every press, so that pressing the button again shows the details again.
 * loads: the content comes later. The area is as high as the window from the start, or there would be nothing to scroll to.
 */
export function OpenedArea({ children, label, of, loads = false }: { children: ReactNode; label: string; of: object; loads?: boolean }) {
  const area = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const opened = area.current;
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    // Focus alone would show the middle of details that are taller than the window. Tests have no layout to scroll.
    opened?.focus({ preventScroll: true });
    opened?.scrollIntoView?.({ block: 'start' });
    return () => {
      // Somebody who went on to another control, such as the next page of the list, stays there.
      const left = document.activeElement !== document.body && !opened?.contains(document.activeElement);
      if (left || !opener?.isConnected) return;
      opener.focus();
      // Safari does not scroll to it by itself while the page is changing.
      opener.scrollIntoView?.({ block: 'nearest' });
    };
  }, [of]);
  return <div ref={area} role="region" aria-label={label} tabIndex={-1}
    // The window below the header, as scroll-padding-top in index.css
    className={`focus:outline-none [&:focus-visible>*]:ring-2 [&:focus-visible>*]:ring-emerald-400 ${loads ? 'min-h-[calc(100vh-11.5rem)] sm:min-h-[calc(100vh-8.5rem)]' : ''}`}>{children}</div>;
}
