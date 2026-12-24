import { returnUrlApi } from '../../api/returnUrlApi';
import { AddressReviews } from '../../components/integration/AddressReviews';
import { ReturnUrlBadge } from '../../components/integration/ReturnUrlBadge';
import { en } from '../../i18n/en';

/** Where the payer's page may lead back to. */
export const ReturnUrlsPage = () => <AddressReviews review={{
  title: 'Return addresses',
  intro: "A merchant asks for the page to which KaiPay's payment page leads payers back. One administrator decides. Only addresses on this computer that the operator has listed can be asked for.",
  one: 'return address',
  many: 'return addresses',
  states: en.returnUrl.states,
  badge: (state) => <ReturnUrlBadge state={state} />,
  actions: {
    approve: { from: ['REQUESTED'],
      effect: "Payers of this merchant then see a button that leads to this address. It replaces the merchant's earlier address." },
    reject: { from: ['REQUESTED'], effect: 'The merchant sees this reason and can ask again.' },
    revoke: { from: ['APPROVED'],
      effect: 'Payers no longer get this address. A page that is already open can show it until it is reloaded. The merchant sees this reason and needs a new approval, even for the same address.' },
  },
  list: returnUrlApi.adminList,
  decide: returnUrlApi.decide,
}} />;
