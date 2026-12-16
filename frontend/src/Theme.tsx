import { createContext, useContext, useEffect, useState } from "react";
import type { ReactNode } from "react";
import { Icon } from "./Icon";

export type Theme = "dark" | "light";
export const THEME_KEY = "fleettrack-theme";
const THEME_COLOR: Record<Theme,string> = {dark:"#0b1624",light:"#f4f8fa"};

// Leaflet's canvas renderer needs actual colors rather than CSS custom-property references.
export const mapColors = {
  dark:{confirmed:"#22ecd7",recovered:"#83bdff",estimated:"#ffcb61",planned:"#a8bbce",sparse:"#a1b3c5",
    outline:"#edf7fc",vehicle:"#079c8e",offline:"#667990",warning:"#ff91a1",finish:"#edf7fc"},
  light:{confirmed:"#007d72",recovered:"#2360b2",estimated:"#a85705",planned:"#535f72",sparse:"#59667a",
    outline:"#ffffff",vehicle:"#007a72",offline:"#536577",warning:"#b12946",finish:"#102738"},
} as const;

export function readTheme(storage: Pick<Storage,"getItem"> | undefined): Theme {
  try {return storage?.getItem(THEME_KEY) === "light" ? "light" : "dark";}
  catch {return "dark";}
}

export function paintTheme(theme: Theme, doc: Pick<Document,"documentElement" | "querySelector">) {
  doc.documentElement.dataset.theme = theme;
  doc.querySelector('meta[name="theme-color"]')?.setAttribute("content",THEME_COLOR[theme]);
}

function browserTheme() {
  try {return readTheme(window.localStorage);}
  catch {return readTheme(undefined);}
}

const Context = createContext<{theme:Theme;setTheme:(theme:Theme)=>void}>({theme:"dark",setTheme:()=>{}});

export function ThemeProvider({children}: {children:ReactNode}) {
  const [theme,update] = useState<Theme>(browserTheme);
  useEffect(() => {
    paintTheme(theme,document);
  },[theme]);
  useEffect(() => {
    const sync = (event:StorageEvent) => {
      if (event.key === THEME_KEY || event.key === null) update(browserTheme());
    };
    window.addEventListener("storage",sync);
    return () => window.removeEventListener("storage",sync);
  },[]);
  const setTheme = (next:Theme) => {
    paintTheme(next,document);
    update(next);
    try {window.localStorage.setItem(THEME_KEY,next);}
    catch { /* The theme still works for the open page if storage is disabled. */ }
  };
  return <Context.Provider value={{theme,setTheme}}>{children}</Context.Provider>;
}

export function useMapColors() {
  const {theme} = useContext(Context);
  return mapColors[theme];
}

export function ThemeToggle() {
  const {theme,setTheme} = useContext(Context);
  const next = theme === "dark" ? "light" : "dark";
  return <button type="button" className="theme-toggle with-icon" aria-label={`Switch to ${next} mode`}
    title={`Switch to ${next} mode`} onClick={() => setTheme(next)}>
    <Icon name={next === "light" ? "sun" : "moon"} /><span>{next === "light" ? "Light mode" : "Dark mode"}</span>
  </button>;
}
