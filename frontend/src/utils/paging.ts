import { useEffect } from 'react';

/**
 * Leads back to the last page that exists. A list can get shorter while its last page is open, for example because a
 * payment no longer has the chosen status.
 *
 * @param totalPages undefined while nobody knows it
 */
export function useExistingPage(page: number, totalPages: number | undefined, setPage: (page: number) => void) {
  const last = totalPages === undefined ? page : Math.max(0, totalPages - 1);
  useEffect(() => { if (page > last) setPage(last); }, [page, last, setPage]);
}
