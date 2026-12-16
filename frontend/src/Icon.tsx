import type { ReactNode } from "react";

const paths = {
  menu: <path d="M4 6h16M4 12h16M4 18h16" />,
  close: <path d="m6 6 12 12M6 18 18 6" />,
  sun: <><circle cx="12" cy="12" r="4" /><path d="M12 2v2m0 16v2M2 12h2m16 0h2M4.93 4.93l1.42 1.42m11.3 11.3 1.42 1.42m0-14.14-1.42 1.42m-11.3 11.3-1.42 1.42" /></>,
  moon: <path d="M20.9 13.35A9 9 0 0 1 10.65 3.1a9 9 0 1 0 10.25 10.25Z" />,
  location: <><path d="M20 10c0 5-8 11-8 11s-8-6-8-11a8 8 0 1 1 16 0Z" /><circle cx="12" cy="10" r="2.5" /></>,
  alert: <><path d="M12 3 2 21h20L12 3Z" /><path d="M12 9v5m0 3h.01" /></>,
  stop: <rect x="6" y="6" width="12" height="12" rx="1" fill="currentColor"/>,
  layers: <><path d="m12 3 10 5-10 5L2 8l10-5Zm-9 10 9 5 9-5M3 18l9 5 9-5" /></>,
  navigation: <path d="m3 11 18-8-8 18-2-8-8-2Z" />,
  layout: <><rect x="3" y="3" width="7" height="7" rx="1" /><rect x="14" y="3" width="7" height="10" rx="1" /><rect x="3" y="14" width="7" height="7" rx="1" /><rect x="14" y="17" width="7" height="4" rx="1" /></>,
  history: <><path d="M3 10a9 9 0 1 1 2 8M3 4v6h6" /><path d="M12 7v5l3 2" /></>,
  route: <><circle cx="5" cy="5" r="2" /><circle cx="19" cy="19" r="2" /><path d="M7 5h10a4 4 0 0 1 0 8H7a3 3 0 0 0 0 6h10" /></>,
  play: <><circle cx="12" cy="12" r="9" /><path d="m10 8 6 4-6 4V8Z" /></>,
  settings: <><path d="m10 2-1 3-3 1-3 1v3l2 2-1 3 1 3h4l2 3h3l1-3 3-1 3-1v-3l-2-2 1-3-1-3h-4l-2-3Z" /><circle cx="12" cy="12" r="3" /></>,
  truck: <><path d="M3 5h11v12H7m-4 0H2V5h1m11 4h4l4 4v4h-3m-5 0h1" /><circle cx="6" cy="17" r="2" /><circle cx="17" cy="17" r="2" /></>,
  wifi: <><path d="M3 9a14 14 0 0 1 18 0M6 13a9 9 0 0 1 12 0m-9 4a4 4 0 0 1 6 0" /><path d="M12 20h.01" /></>,
  offline: <><path d="m3 3 18 18M3 9a14 14 0 0 1 4-2m4-1a14 14 0 0 1 10 3M6 13a9 9 0 0 1 5-2m5 1 2 1m-9 4a4 4 0 0 1 5-1" /><path d="M12 20h.01" /></>,
  signal: <><path d="M6 6a9 9 0 0 0 12 12L6 6Zm7 7-5 5m5-15a8 8 0 0 1 8 8m-8-4a4 4 0 0 1 4 4" /><path d="M4 20h5" /></>,
  search: <><circle cx="10.5" cy="10.5" r="6" /><path d="m15 15 5 5" /></>,
  clock: <><circle cx="12" cy="12" r="9" /><path d="M12 7v5l3 2" /></>,
  logout: <><path d="M10 4H5v16h5m5-13 5 5-5 5m-6-5h11" /></>,
} satisfies Record<string, ReactNode>;

export type IconName = keyof typeof paths;

export function Icon({ name }: { name: IconName }) {
  return <svg className="icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
    strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">{paths[name]}</svg>;
}
