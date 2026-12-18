import assert from "node:assert/strict";
import { after, test } from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";

const vite = await createServer({server: {middlewareMode: true}, appType: "custom", optimizeDeps: {noDiscovery: true, include: []}});
after(() => vite.close());
const { TripEfficiencyPanel } = await vite.ssrLoadModule("/src/TripEfficiency.tsx");

function render(stats) {
  return renderToStaticMarkup(createElement(TripEfficiencyPanel, {id: "synthetic", token: "", stats: {
    plannedKm: null, measuredKm: null, reconstructedKm: null,
    distancePartial: false, plannedSeconds: 3600, actualSeconds: null,
    scheduleProgressPercent: 0, observedStops: null, visits: null, ...stats,
  }}));
}

test("confirms two of three visits independently of the physical GPS stop", () => {
  const page = render({observedStops: 1, visits: {planned: 3, visited: 2, skipped: 1, pending: 0}});
  assert.match(page, /2 of 3 confirmed/);
  assert.match(page, /1 skipped · 0 pending/);
  assert.match(page, /GPS stops<\/th><td>—<\/td><td>1<\/td>/);
});

test("shows scheduled pending visits without requiring GPS coverage", () => {
  const page = render({visits: {planned: 1, visited: 0, skipped: 0, pending: 1}});
  assert.match(page, /0 of 1 confirmed/);
  assert.match(page, /0 skipped · 1 pending/);
  assert.match(page, /GPS stops<\/th><td>—<\/td><td>Not available<\/td>/);
});

test("legacy trips without structured details do not imply zero visits", () => {
  const page = render({observedStops: 1});
  assert.match(page, /No structured visit details are recorded/);
  assert.doesNotMatch(page, /0 of 0 confirmed/);
});
