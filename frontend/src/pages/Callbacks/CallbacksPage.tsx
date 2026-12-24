import { callbackApi } from '../../api/callbackApi';
import { AddressReviews } from '../../components/integration/AddressReviews';
import { CallbackBadge } from '../../components/integration/CallbackParts';
import { en } from '../../i18n/en';

/** Where KaiPay may send a merchant's events. An administrator never sees a signing secret. */
export const CallbacksPage = () => <AddressReviews review={{
  title: 'Merchant callbacks',
  intro: 'A merchant asks KaiPay to send its payment results to a server. One administrator decides about the address. Only addresses on this computer that the operator has listed can be asked for.',
  one: 'callback',
  many: 'callbacks',
  states: en.callback.states,
  badge: (state) => <CallbackBadge state={state} />,
  actions: {
    approve: { from: ['REQUESTED'],
      effect: 'The merchant can then create a signing secret and test this address. Payment results are sent there once its server has proved that it has the secret.' },
    reject: { from: ['REQUESTED'], effect: 'The merchant sees this reason and can ask again.' },
    revoke: { from: ['APPROVED', 'ACTIVATED', 'DISABLED'],
      effect: 'KaiPay stops using this address at once. The merchant sees this reason and needs a new approval, even for the same address.' },
  },
  list: callbackApi.adminList,
  decide: callbackApi.decide,
}} />;
