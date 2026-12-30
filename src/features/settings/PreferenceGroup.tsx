import { useRef, type ReactNode } from "react";
import { useSelectionMotion } from "../../components/useSurfaceMotion";

export function PreferenceGroup({ title, hint, children }: { title: string; hint?: ReactNode; children: ReactNode }) {
  return <section className="settings-card settings-group-card" aria-label={title}>
    <div className="settings-group-header"><h3>{title}</h3>{hint && <small>{hint}</small>}</div>
    <div className="settings-group-body">{children}</div>
  </section>;
}

export function SettingLabel({ title, hint, htmlFor, keywords }: {
  title: string; hint: ReactNode; htmlFor?: string; keywords?: string;
}) {
  return <div className="preference-label">
    <label htmlFor={htmlFor} data-keywords={keywords}>{title}</label>
    <span className="settings-field-hint">{hint}</span>
  </div>;
}

export function SettingChoices<T extends string | number>({ id, title, hint, value, options, onChange, disabled, keywords }: {
  id: string; title: string; hint: ReactNode; value?: T; options: readonly (readonly [T, string])[];
  onChange: (next: T) => void; disabled?: boolean; keywords?: string;
}) {
  const requested = useRef<T>();
  const marker = useSelectionMotion(value, requested);
  return <div className="settings-row preference-choice-row" role="group" aria-labelledby={id + "-title"} aria-describedby={id + "-hint"}>
    <div className="preference-label">
      <span id={id + "-title"} data-settings-search={title} data-keywords={[keywords, ...options.map(option => option[1])].join(" ")}>{title}</span>
      <span id={id + "-hint"} className="settings-field-hint">{hint}</span>
    </div>
    <div className="preference-choices" id={id}>
      {options.map(([key, label]) => <label key={key}>
        {key === value && <i className="choice-marker" ref={marker} aria-hidden="true" />}
        <input type="radio" name={id} value={key} disabled={disabled} checked={key === value}
          onChange={() => { requested.current = key; onChange(key); }} />
        <span>{label}</span>
      </label>)}
    </div>
  </div>;
}
