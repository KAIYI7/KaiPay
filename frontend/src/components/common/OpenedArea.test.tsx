import { useState } from 'react';
import { afterEach, describe, expect, it } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { OpenedArea } from './OpenedArea';

afterEach(cleanup);

function List() {
  const [selected, setSelected] = useState<{ name: string } | null>(null);
  return <>
    {['one', 'two'].map((name) => <button key={name} onClick={() => setSelected({ name })}>View {name}</button>)}
    <button onClick={() => setSelected(null)}>Next page</button>
    {selected && <OpenedArea key={selected.name} of={selected} label={`Details of ${selected.name}`}>
      <button onClick={() => setSelected(null)}>Close</button>
    </OpenedArea>}
  </>;
}
/** As a person does: the pressed button has the focus. */
function press(name: string) {
  const button = screen.getByRole('button', { name });
  button.focus(); fireEvent.click(button);
}
const focused = () => document.activeElement;

describe('details that open below a list', () => {
  it('take the focus, and give it back when they close', () => {
    render(<List />);
    press('View one');
    expect(focused()).toBe(screen.getByRole('region', { name: 'Details of one' }));
    press('View two');
    expect(focused()).toBe(screen.getByRole('region', { name: 'Details of two' }));
    press('Close');
    expect(focused()).toBe(screen.getByRole('button', { name: 'View two' }));
  });

  it('take the focus again when the same button is pressed again', () => {
    render(<List />);
    press('View one');
    press('View one');
    expect(focused()).toBe(screen.getByRole('region', { name: 'Details of one' }));
    press('Close');
    expect(focused()).toBe(screen.getByRole('button', { name: 'View one' }));
  });

  it('do not take the focus from somebody who went on to another control', () => {
    render(<List />);
    press('View one');
    press('Next page');
    expect(screen.queryByRole('region')).toBeNull();
    expect(focused()).toBe(screen.getByRole('button', { name: 'Next page' }));
  });
});
