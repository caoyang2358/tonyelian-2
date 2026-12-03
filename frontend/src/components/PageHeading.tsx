import type { ReactNode } from 'react';

export function PageHeading({title, context, description, actions}: {
  title: string; context: string; description: string; actions?: ReactNode;
}) {
  return <header className="page-heading">
    <div><div className="eyebrow">{context}</div><h1>{title}</h1><p>{description}</p></div>
    {actions && <div className="heading-actions">{actions}</div>}
  </header>;
}
