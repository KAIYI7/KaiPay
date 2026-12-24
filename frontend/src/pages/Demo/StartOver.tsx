import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Button } from '../../components/common/Button';
import { Modal } from '../../components/common/Modal';
import { newPaymentPath } from '../../config/demo';
import { useAuth } from '../../context/AuthContext';
import { useLanguage } from '../../i18n/language';
import { useDemoFailure } from './useDemoFailure';

/** A new sandbox instead of this one. If the server refuses, the visitor stays in the one they have. */
export function StartOver({ className }: { className: string }) {
  const { startDemo } = useAuth();
  const { t } = useLanguage();
  const navigate = useNavigate();
  const failureText = useDemoFailure();
  const [open, setOpen] = useState(false);
  const [pending, setPending] = useState(false);
  const [failure, setFailure] = useState<unknown>(null);
  const startOver = async () => {
    setPending(true); setFailure(null);
    // After a success this component is gone with the old sandbox.
    try { await startDemo(); navigate(newPaymentPath(), { replace: true }); }
    catch (error) { setFailure(error); setPending(false); }
  };
  return <>
    <button type="button" className={className} onClick={() => { setFailure(null); setOpen(true); }}>{t.demo.startOver}</button>
    {open && <Modal label={t.demo.startOver} className="max-w-md" onClose={() => { if (!pending) setOpen(false); }}>
      <div className="space-y-4 p-6 text-sm text-slate-300">
        <h2 className="text-base font-bold text-slate-100">{t.demo.startOver}</h2>
        <p>{t.demo.startOverHelp}</p>
        {!!failure && <p role="alert" className="text-rose-300">{failureText(failure)}</p>}
        <div className="flex justify-end gap-3">
          <Button variant="secondary" size="sm" disabled={pending} onClick={() => setOpen(false)}>{t.common.cancel}</Button>
          <Button variant="primary" size="sm" isLoading={pending} onClick={() => void startOver()}>{t.demo.startOver}</Button>
        </div>
      </div>
    </Modal>}
  </>;
}
