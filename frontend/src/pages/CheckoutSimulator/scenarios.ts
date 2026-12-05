import { parseMyrToSen } from '../../utils/formatters';

/**
 * The simulated acquirer picks an outcome only from the amount (SimulatedAuthorizationOperation). The simulator
 * therefore maps each outcome to the amount that produces it; it never adds a request field.
 */
export type ScenarioId = 'approve' | 'decline' | 'reject' | 'recover' | 'hang';

export interface Scenario {
  id: ScenarioId;
  label: string;
  detail: string;
  /** Fixed amount in sen, or null when the order amount is used. */
  amountCents: number | null;
}

export const SCENARIOS: Scenario[] = [
  { id: 'approve', label: 'Approve', detail: 'Uses the order amount.', amountCents: null },
  { id: 'decline', label: 'Decline — insufficient funds', detail: 'Uses the reserved amount RM 9,999.00.', amountCents: 999900 },
  { id: 'reject', label: 'Gateway rejects', detail: 'Uses the reserved amount RM 6,666.00.', amountCents: 666600 },
  { id: 'recover', label: 'Two timeouts, then approved', detail: 'Uses the reserved amount RM 8,888.00.', amountCents: 888800 },
  { id: 'hang', label: 'Never answers', detail: 'Uses the reserved amount RM 7,777.00.', amountCents: 777700 },
];

/** Amounts that the simulated acquirer treats specially; "Approve" must never send one. */
export const RESERVED_SEN = [666600, 777700, 888800];
export const APPROVE_MAX_SEN = 999899;
export const APPROVE_RULE =
  'For Approve, enter RM 0.01 to RM 9,998.99. RM 6,666.00, RM 7,777.00 and RM 8,888.00 are reserved for other outcomes.';

/** The amount Pay will send, or null when the entered amount breaks the Approve rule. */
export function scenarioAmount(scenario: ScenarioId, orderRinggit: string): number | null {
  const fixed = SCENARIOS.find((item) => item.id === scenario)?.amountCents;
  if (fixed) return fixed;
  const sen = parseMyrToSen(orderRinggit.trim());
  if (sen === null || sen > APPROVE_MAX_SEN || RESERVED_SEN.includes(sen)) return null;
  return sen;
}
