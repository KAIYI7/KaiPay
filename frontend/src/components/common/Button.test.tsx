import { afterEach, expect, it } from 'vitest';
import { cleanup, render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { ButtonLink } from './Button';

afterEach(cleanup);

it('makes a link that looks like a button one stop for the keyboard, not two', () => {
  const { container } = render(<MemoryRouter><ButtonLink to="/payments" size="sm" className="gap-1">Payments</ButtonLink></MemoryRouter>);
  expect(screen.getByRole('link', { name: 'Payments' }).getAttribute('href')).toBe('/payments');
  expect(container.querySelectorAll('a, button')).toHaveLength(1);
});
