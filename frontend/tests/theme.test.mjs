import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { after, test } from "node:test";
import { createServer } from "vite";

const server = await createServer({configFile:false,optimizeDeps:{noDiscovery:true,include:[]},server:{middlewareMode:true,ws:false},appType:"custom"});
const { THEME_KEY, mapColors, paintTheme, readTheme } = await server.ssrLoadModule("/src/Theme.tsx");
after(() => server.close());
const css = await readFile(new URL("../src/style.css",import.meta.url),"utf8");

test("dark is the default, light is restored, and unavailable storage is safe",() => {
  assert.equal(readTheme(undefined),"dark");
  assert.equal(readTheme({getItem:key => key === THEME_KEY ? "light" : null}),"light");
  assert.equal(readTheme({getItem:() => "broken"}),"dark");
  assert.equal(readTheme({getItem:() => {throw new Error("storage disabled");}}),"dark");
});

test("applying either theme updates the whole document and the browser chrome color",() => {
  const values = new Map();
  const doc = {documentElement:{dataset:{}},querySelector:selector => {
    assert.equal(selector,'meta[name="theme-color"]');
    return {setAttribute:(name,value)=>values.set(name,value)};
  }};
  paintTheme("light",doc);
  assert.equal(doc.documentElement.dataset.theme,"light");
  assert.equal(values.get("content"),"#f4f8fa");
  paintTheme("dark",doc);
  assert.equal(doc.documentElement.dataset.theme,"dark");
  assert.equal(values.get("content"),"#0b1624");
});

const readTokens = selector => {
  const start = css.indexOf(selector) + selector.length;
  assert.ok(start >= selector.length);
  return Object.fromEntries([...css.slice(start,css.indexOf("}",start))
    .matchAll(/(--[\w-]+):\s*(#[0-9a-f]{6}|#[0-9a-f]{3})(?![0-9a-f])/gi)].map(match=>[match[1],match[2]]));
};

function luminance(color) {
  const hex = color.slice(1);
  const components = (hex.length === 3 ? [...hex].map(x => x+x) : hex.match(/../g)).map(x => parseInt(x,16)/255)
    .map(x=>x<=0.04045?x/12.92:((x+0.055)/1.055)**2.4);
  return components[0]*.2126+components[1]*.7152+components[2]*.0722;
}
function contrast(a,b) {
  const x = luminance(a), y = luminance(b);
  return (Math.max(x,y)+.05)/(Math.min(x,y)+.05);
}

test("key text, controls and status chips meet 4.5:1 contrast in light and dark",() => {
  for (const [mode,selector] of [["dark",":root {"],["light",':root[data-theme="light"] {']]) {
    const t = readTokens(selector);
    for (const [fg,bg] of [["text","surface"],["muted","surface"],["nav-muted","nav"],["muted","field"],
      ["on-accent","accent"],["online","online-tint"],["warn","warn-tint"],["danger","danger-tint"],["blue","blue-tint"]]) {
      assert.ok(contrast(t["--"+fg],t["--"+bg]) >= 4.5,`${mode} ${fg} / ${bg}`);
    }
    assert.ok(contrast("#ffffff",t["--danger-fill"]) >= 4.5,`${mode} stop button`);
    for (const color of Object.values(mapColors[mode])) assert.match(color,/^#[a-f0-9]{6}$/i);
    assert.notEqual(mapColors[mode].confirmed,mapColors[mode].estimated);
  }
});
