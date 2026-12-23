import { FormEvent, useRef, useState } from 'react';
import { ApplicationDetails, BusinessType } from '../../models/onboarding';
import { Button } from '../../components/common/Button';
import { Input } from '../../components/common/Input';
import { Select } from '../../components/common/Select';
import { Messages } from '../../i18n/en';
import { useLanguage } from '../../i18n/language';

interface Values {
  legalName: string;
  businessType: BusinessType | '';
  registrationNumber: string;
  contactEmail: string;
  website: string;
  description: string;
  synthetic: boolean;
  complete: boolean;
}
const empty: Values = { legalName: '', businessType: '', registrationNumber: '', contactEmail: '', website: '', description: '',
  synthetic: false, complete: false };
type Errors = Partial<Record<keyof Values, keyof Messages['application']['problems']>>;

// The app hides every page while it rechecks the session of a tab that was hidden, which would empty a half-filled form
// each time the user looks something up elsewhere. The draft stays in memory, is only given back to its own form, and is dropped
// on submission and whenever nobody is signed in.
let draft: { key: string; values: Values } | null = null;
export const hasDraft = (key: string) => draft?.key === key;
export const clearDraft = () => { draft = null; };

// The same rules as ApplicationDetails.java, which decides. These only tell the user sooner and in plainer words.
const exampleHost = '(?:[A-Za-z0-9-]{1,63}\\.){0,3}(?:example\\.(?:com|net|org)|[A-Za-z0-9-]{1,63}\\.(?:example|invalid|test))';
const email = new RegExp(`^[A-Za-z0-9._+-]{1,64}@${exampleHost}$`);
const website = new RegExp(`^https://${exampleHost}(?:/[A-Za-z0-9._~/-]*)?$`);
const controlCharacter = /\p{Cc}/u;

export function validate(values: Values): Errors {
  const errors: Errors = {};
  const text = (field: 'legalName' | 'description', max: number) => {
    const value = values[field].trim();
    if (!value) errors[field] = `${field}Missing`;
    else if (value.length > max) errors[field] = `${field}Long`;
    else if (controlCharacter.test(value)) errors[field] = 'controlCharacter';
  };
  text('legalName', 100);
  if (!values.businessType) errors.businessType = 'businessType';
  if (!/^SIM-[0-9]{8}$/.test(values.registrationNumber.trim())) errors.registrationNumber = 'registrationNumber';
  if (values.contactEmail.trim().length > 150 || !email.test(values.contactEmail.trim())) {
    errors.contactEmail = 'contactEmail';
  }
  if (values.website.trim() && (values.website.trim().length > 200 || !website.test(values.website.trim()))) {
    errors.website = 'website';
  }
  text('description', 200);
  if (!values.synthetic) errors.synthetic = 'synthetic';
  if (!values.complete) errors.complete = 'complete';
  return errors;
}

interface ApplicationFormProps {
  /** Identifies the user and the application, so a draft never appears in another form. */
  draftKey: string;
  initial?: ApplicationDetails;
  submitLabel: string;
  pending: boolean;
  onSubmit: (details: ApplicationDetails) => void;
}
export function ApplicationForm({ draftKey, initial, submitLabel, pending, onSubmit }: ApplicationFormProps) {
  const { t } = useLanguage();
  const form = useRef<HTMLFormElement>(null);
  const [values, setValues] = useState<Values>(() => draft?.key === draftKey ? draft.values
    : { ...empty, ...initial, website: initial?.website ?? '' });
  const [errors, setErrors] = useState<Errors>({});

  const change = (changed: Partial<Values>) => {
    const next = { ...values, ...changed };
    draft = { key: draftKey, values: next };
    setValues(next);
    setErrors((current) => Object.fromEntries(Object.entries(current).filter(([field]) => !(field in changed))));
  };
  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (pending) return;
    const found = validate(values);
    setErrors(found);
    const first = Object.keys(empty).find((field) => field in found);
    if (first) {
      form.current?.querySelector<HTMLElement>(`[name="${first}"]`)?.focus();
      return;
    }
    onSubmit({ legalName: values.legalName.trim(), businessType: values.businessType as BusinessType,
      registrationNumber: values.registrationNumber.trim(), contactEmail: values.contactEmail.trim(),
      website: values.website.trim() || null, description: values.description.trim() });
  };
  const problem = (name: keyof Values) => errors[name] && t.application.problems[errors[name]];
  const field = (name: 'legalName' | 'registrationNumber' | 'contactEmail' | 'website' | 'description') => ({
    id: `application-${name}`, name, value: values[name], error: problem(name), autoComplete: 'off',
    onChange: (event: { target: { value: string } }) => change({ [name]: event.target.value }),
  });
  const tick = (name: 'synthetic' | 'complete', label: string) => <div>
    <label className="flex items-start gap-3 text-sm text-slate-200"><input type="checkbox" name={name} checked={values[name]}
      aria-invalid={!!errors[name]} aria-describedby={errors[name] ? `application-${name}-message` : undefined}
      onChange={(event) => change({ [name]: event.target.checked })} className="mt-0.5 h-4 w-4 accent-emerald-600" />{label}</label>
    {errors[name] && <p id={`application-${name}-message`} className="text-xs text-rose-400 mt-1">{problem(name)}</p>}
  </div>;

  return <form ref={form} noValidate onSubmit={submit} className="space-y-4 max-w-2xl">
    <Input label={t.application.form.legalName} {...field('legalName')} maxLength={100} helperText={t.application.form.legalNameHelp} />
    <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
      <Select label={t.application.form.businessType} id="application-businessType" name="businessType" value={values.businessType} error={problem('businessType')}
        onChange={(event) => change({ businessType: event.target.value as BusinessType | '' })}
        options={[{ value: '', label: t.application.form.chooseOne }, ...Object.entries(t.application.businessTypes).map(([value, label]) => ({ value, label }))]} />
      <Input label={t.application.form.registrationNumber} {...field('registrationNumber')} spellCheck={false}
        helperText={t.application.form.registrationNumberHelp} />
      <Input label={t.application.form.contactEmail} {...field('contactEmail')} type="email" maxLength={150} helperText={t.application.form.contactEmailHelp} />
      <Input label={t.application.form.website} {...field('website')} type="url" maxLength={200} helperText={t.application.form.websiteHelp} />
    </div>
    <Input label={t.application.form.description} {...field('description')} maxLength={200} helperText={t.application.form.descriptionHelp} />
    {tick('synthetic', t.application.form.synthetic)}
    {tick('complete', t.application.form.complete)}
    <Button type="submit" isLoading={pending}>{submitLabel}</Button>
  </form>;
}
