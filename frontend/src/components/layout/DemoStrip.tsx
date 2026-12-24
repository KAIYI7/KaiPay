import { isDemo } from '../../config/demo';
import { useLanguage } from '../../i18n/language';

/** On every page of the public demo, so that no picture of a page looks like a real payment service. */
export function DemoStrip() {
  const { t } = useLanguage();
  return isDemo() ? <p className="bg-amber-300 px-4 py-1.5 text-center text-xs font-bold text-amber-950">{t.demo.strip}</p> : null;
}
