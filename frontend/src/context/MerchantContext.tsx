import React, { createContext, useContext, useState } from 'react';
import { MerchantMembership } from './AuthContext';
interface MerchantContextType {
  activeMerchant: MerchantMembership;
  setActiveMerchant: (merchant: MerchantMembership) => void;
  availableMerchants: MerchantMembership[];
}
const MerchantContext = createContext<MerchantContextType | undefined>(undefined);
interface MerchantProviderProps {
  children: React.ReactNode;
  memberships: MerchantMembership[];
  /** The merchant to begin with. Without it, or if it is no longer a membership, the first one. */
  initial?: string;
  onChange?: (merchantId: string) => void;
}
export function MerchantProvider({ children, memberships, initial, onChange }: MerchantProviderProps) {
  const [selected, setSelected] = useState(initial);
  const activeMerchant = memberships.find((merchant) => merchant.id === selected) || memberships[0] || { id: '', name: 'Administrator' };
  const setActiveMerchant = (merchant: MerchantMembership) => {
    if (!memberships.some((membership) => membership.id === merchant.id)) throw new Error('Merchant is not an assigned membership.');
    setSelected(merchant.id);
    onChange?.(merchant.id);
  };
  return <MerchantContext.Provider value={{ activeMerchant, setActiveMerchant, availableMerchants: memberships }}>{children}</MerchantContext.Provider>;
}
export const useMerchant = (): MerchantContextType => {
  const context = useContext(MerchantContext);
  if (!context) throw new Error('useMerchant must be used within a MerchantProvider');
  return context;
};
