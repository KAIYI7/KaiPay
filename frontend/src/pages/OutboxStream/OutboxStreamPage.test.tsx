import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { outboxApi } from '../../api/outboxApi';
import { OutboxEvent } from '../../models/outbox';
import { OutboxStreamPage } from './OutboxStreamPage';

const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
afterEach(() => { cleanup(); client.clear(); vi.restoreAllMocks(); });

it('leads back when the last page of waiting events has become empty', async () => {
  let waiting = 11;
  vi.spyOn(outboxApi, 'listOutboxEvents').mockImplementation(async ({ page = 0, size = 10 } = {}) => {
    const content = Array.from({ length: waiting }, (_, index) => ({ id: `event-${index + 1}`, aggregateType: 'PAYMENT', aggregateId: 'payment',
      eventType: `Event${index + 1}`, payload: '{}', status: 'PENDING', retryCount: 0, createdAt: '2026-10-18T00:00:00Z' } as unknown as OutboxEvent))
      .slice(page * size, (page + 1) * size);
    const totalPages = Math.ceil(waiting / size);
    return { content, totalElements: waiting, totalPages, size, number: page, first: !page, last: page >= totalPages - 1, empty: !content.length };
  });
  render(<QueryClientProvider client={client}><MemoryRouter><OutboxStreamPage /></MemoryRouter></QueryClientProvider>);
  await screen.findByText('Event1');
  fireEvent.click(screen.getByRole('button', { name: 'Next page' }));
  await screen.findByText('Event11');
  // The events are published while the page reads itself again.
  waiting = 10;
  await screen.findByText('Event1', {}, { timeout: 4000 });
  expect(screen.queryByText('No Outbox Events Found')).toBeNull();
});
