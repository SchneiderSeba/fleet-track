import { useEffect, useRef, useState } from "react";
import { Icon, type IconName } from "../Icon";
import { ThemeToggle } from "../Theme";
import type { Session } from "../session";
import { displayStatus } from "./presentation";

export const pages = ["Overview", "Trip history", "Reconstruction", "Simulation", "Administration", "Trips", "Work hours", "Alerts", "Inventory"] as const;
const pageIcons: IconName[] = ["layout", "history", "route", "play", "settings", "navigation", "clock", "alert", "layers"];

export type Page = typeof pages[number];
export const displayPage = (page: string) => page === "Overview" ? "Live fleet" : page;

export function WorkspaceNavigation({page, session, navigate, signOut}: {
  page: Page; session: Session; navigate: (page: Page) => void; signOut: () => void;
}) {
  const drawer = useRef<HTMLDialogElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const [expanded, setExpanded] = useState(false);
  const close = () => drawer.current?.close();
  useEffect(() => {
    const small = window.matchMedia("(max-width: 768px)");
    const dismissOnResize = () => { if (!small.matches) drawer.current?.close(); };
    small.addEventListener("change", dismissOnResize);
    return () => small.removeEventListener("change", dismissOnResize);
  }, []);
  const brand = <div className="brand"><span className="brand-mark"><Icon name="truck" /></span><span>FleetTrack</span></div>;
  const contents = <><span className="nav-caption">Workspace</span>
    <nav aria-label="Main navigation">{pages.map((item, index) => (!["Trips","Inventory"].includes(item) || session.role === "ADMIN") &&
      <button key={item} type="button" aria-current={page === item ? "page" : undefined} onClick={() => {
        navigate(item); close();
      }}><Icon name={pageIcons[index]} />{displayPage(item)}</button>)}</nav>
    <div className="account">
      <span className="avatar" aria-hidden="true">{session.email.slice(0, 2).toUpperCase()}</span>
      <div className="account-details"><strong title={session.email}>{session.email.split("@")[0]}</strong><small>{displayStatus(session.role)}</small></div>
      <button className="quiet sign-out" type="button" title="Sign out" aria-label="Sign out" onClick={() => signOut()}><Icon name="logout" /></button>
    </div></>;
  return <>
    <aside className="desktop-nav">{brand}{contents}</aside>
    <header className="mobile-topbar">
      <button ref={trigger} className="quiet nav-icon" type="button" aria-label="Open navigation"
        aria-haspopup="dialog" aria-controls="mobile-navigation" aria-expanded={expanded}
        onClick={() => { drawer.current?.showModal(); setExpanded(true); }}><Icon name="menu" /></button>
      {brand}
      <ThemeToggle />
    </header>
    <dialog ref={drawer} id="mobile-navigation" className="mobile-drawer" aria-label="FleetTrack navigation"
      onClose={() => {
        setExpanded(false);
        if (trigger.current?.getClientRects().length) trigger.current.focus();
      }} onClick={event => { if (event.target === event.currentTarget) close(); }}>
      <div className="drawer-inner"><div className="drawer-head">{brand}
        <button className="quiet nav-icon" type="button" autoFocus aria-label="Close navigation" onClick={close}><Icon name="close" /></button>
      </div>{contents}</div>
    </dialog>
  </>;
}
