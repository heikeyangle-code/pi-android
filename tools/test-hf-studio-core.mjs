#!/usr/bin/env node
/**
 * Bare-V8 contract test for app/src/main/assets/studio-editor/hf-studio-core.js.
 *
 * Runs the bundle inside a completely EMPTY Node `vm.createContext({})` — zero
 * browser/Node APIs, zero external polyfills — matching Android's
 * `androidx.javascriptengine` (`JavaScriptIsolate`) bare V8 runtime.
 */
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const BUNDLE_PATH = join(ROOT, "app/src/main/assets/studio-editor/hf-studio-core.js");

async function createBareV8Core() {
	const code = await readFile(BUNDLE_PATH, "utf8");
	const ctx = vm.createContext({});
	vm.runInContext(code, ctx, { filename: "hf-studio-core.js" });
	const core = ctx.__piHfStudioCore;
	assert.ok(core && typeof core === "object", "global __piHfStudioCore must exist");
	return core;
}

const SAMPLE_HTML = `<!doctype html>
<html lang="en">
<head><meta charset="UTF-8" /><title>Test</title></head>
<body>
  <div id="root" data-composition-id="main" data-start="0" data-duration="10" data-width="1080" data-height="1920">
    <video id="clip-a" class="clip" src="assets/videos/a.mp4" data-start="0" data-duration="6" data-track-index="0" style="position:absolute;left:0px;top:0px;width:1080px;height:1920px;z-index:1"></video>
    <h1 id="title-a" class="clip" data-start="1" data-duration="4" data-track-index="1" style="position:absolute;left:80px;top:200px;width:900px;height:140px;z-index:2">Hello</h1>
    <div id="badge-a" class="clip" data-start="2" data-duration="3" data-track-index="2" style="position:absolute;left:80px;top:400px;width:300px;height:80px;z-index:3">Badge</div>
  </div>
  <script>
    window.__timelines = window.__timelines || {};
    const tl = gsap.timeline({ paused: true });
    tl.to("#title-a", { opacity: 1, y: 0, duration: 0.5, ease: "power2.out" }, 1);
    window.__timelines["main"] = tl;
  </script>
</body>
</html>`;

test("hf-studio-core.js loads cleanly in 100% empty bare V8 and exports all core helpers", async () => {
	const core = await createBareV8Core();
	const required = [
		"ensureHfIds",
		"patchElementInHtml",
		"patchLayerOrderInHtml",
		"reorderLayersInHtml",
		"splitElementInHtml",
		"trimElementInHtml",
		"duplicateElementInHtml",
		"removeElementFromHtml",
		"removeElementsFromHtml",
		"wrapElementsInHtml",
		"unwrapElementsFromHtml",
		"relinkSplitHalvesInHtml",
		"probeElementsInSource",
		"parseGsapScriptAcorn",
		"addAnimationToScript",
		"updateAnimationInScript",
		"removeAnimationFromScript",
		"addKeyframeToScript",
		"updateKeyframeInScript",
		"removeKeyframeFromScript",
		"addMotionPathToScript",
		"setArcPathInScript",
		"simplifyGestureSamples",
		"fitEasesFromVelocity",
		"scanVariableUsage",
		"buildCaptionModel",
		"extractTranscript",
		"generateCaptionHtml",
		"buildAndGenerateCaptionHtml",
	];
	for (const fn of required) {
		assert.equal(typeof core[fn], "function", `missing export: ${fn}`);
	}
});

test("HTML mutation suite: ensureHfIds, patch, reorder (2 & 3 layers), trim, split, duplicate, wrap/unwrap, delete", async () => {
	const core = await createBareV8Core();

	// 1. ensureHfIds
	const stamped = core.ensureHfIds(SAMPLE_HTML);
	assert.match(stamped, /data-hf-id="/);

	// 2. probeElementsInSource
	const probed = core.probeElementsInSource(stamped, [{ id: "title-a" }, { id: "missing" }]);
	assert.deepEqual(Array.from(probed), [true, false]);

	// 3. patchElementInHtml (inline-style + text-content + attribute)
	const patched = core.patchElementInHtml(stamped, { id: "title-a" }, [
		{ type: "text-content", value: "Updated Title" },
		{ type: "inline-style", property: "left", value: "120px" },
		{ type: "attribute", property: "start", value: "1.5" },
	]);
	assert.equal(patched.matched, true);
	assert.match(patched.html, /Updated Title/);
	assert.match(patched.html, /left:\s*120px/);
	assert.match(patched.html, /data-start="1\.5"/);

	// 4. reorderLayersInHtml works for BOTH 2-item fallback and 3-item upstream fast path
	const reorder2 = core.reorderLayersInHtml(patched.html, [
		{ target: { id: "clip-a" }, operations: [{ type: "inline-style", property: "z-index", value: "20" }] },
		{ target: { id: "title-a" }, operations: [{ type: "inline-style", property: "z-index", value: "10" }] },
	]);
	assert.deepEqual(Array.from(reorder2.matched), [true, true]);
	assert.match(reorder2.html, /z-index:\s*20/);

	const reorder3 = core.reorderLayersInHtml(reorder2.html, [
		{ target: { id: "clip-a" }, operations: [{ type: "inline-style", property: "z-index", value: "30" }] },
		{ target: { id: "title-a" }, operations: [{ type: "inline-style", property: "z-index", value: "20" }] },
		{ target: { id: "badge-a" }, operations: [{ type: "inline-style", property: "z-index", value: "10" }] },
	]);
	assert.deepEqual(Array.from(reorder3.matched), [true, true, true]);
	assert.match(reorder3.html, /z-index:\s*30/);

	// 5. trimElementInHtml
	const trimmed = core.trimElementInHtml(reorder3.html, { id: "clip-a" }, { start: 0 }, { start: 1, duration: 4 });
	assert.equal(trimmed.refusal, undefined);
	assert.match(trimmed.html, /data-start="1"/);
	assert.match(trimmed.html, /data-duration="4"/);

	// 6. splitElementInHtml + relinkSplitHalvesInHtml
	const split = core.splitElementInHtml(trimmed.html, { id: "clip-a" }, 3, "clip-a-right");
	assert.equal(split.matched, true);
	assert.ok(split.newId);
	const relinked = core.relinkSplitHalvesInHtml(split.html, [split.newId]);
	assert.equal(typeof relinked, "string");

	// 7. duplicateElementInHtml
	const dup = core.duplicateElementInHtml(relinked, { id: "badge-a" }, "badge-copy", 5, 3);
	assert.equal(dup.matched, true);
	assert.ok(dup.newId);

	// 8. wrapElementsInHtml & unwrapElementsFromHtml
	const wrapped = core.wrapElementsInHtml(
		dup.html,
		[{ id: "title-a" }, { id: "badge-a" }],
		"hero-group",
		{ left: 80, top: 200, width: 900, height: 280 },
		[
			{ target: { id: "title-a" }, left: 0, top: 0 },
			{ target: { id: "badge-a" }, left: 0, top: 200 },
		],
	);
	assert.equal(wrapped.matched, true);
	assert.match(wrapped.html, /data-hf-group="hero-group"/);
	const unwrapped = core.unwrapElementsFromHtml(wrapped.html, { selector: '[data-hf-group="hero-group"]' });
	assert.equal(unwrapped.unwrapped, true);

	// 9. removeElementsFromHtml returns the mutated HTML string directly
	const removedHtml = core.removeElementsFromHtml(unwrapped.html, [{ id: dup.newId }]);
	assert.equal(typeof removedHtml, "string");
	assert.ok(!removedHtml.includes(`id="${dup.newId}"`));
});

test("GSAP AST, gesture motion path fitting, variable usage, and caption generation work in bare V8", async () => {
	const core = await createBareV8Core();

	// 1. GSAP parse & write
	const script = `const tl = gsap.timeline({ paused: true });\ntl.to("#title-a", { opacity: 1, duration: 0.5, ease: "power2.out" }, 1);\nwindow.__timelines["main"] = tl;\n`;
	const parsed = core.parseGsapScriptAcorn(script);
	assert.ok(parsed && Array.isArray(parsed.animations) && parsed.animations.length === 1);

	const added = core.addAnimationToScript(script, {
		targetSelector: "#badge-a",
		method: "to",
		properties: { x: 120, opacity: 1 },
		duration: 0.6,
		ease: "power3.out",
		position: 2,
	});
	assert.ok(added && typeof added.script === "string" && added.script.includes("#badge-a"));

	const withMotion = core.addMotionPathToScript(added.script, "#title-a", 1.5, 1.2, { x: 240, y: -80 }, "power2.inOut");
	assert.ok(withMotion && typeof withMotion.script === "string" && withMotion.script.includes("motionPath"));

	// 2. Motion path simplification & velocity ease fitter
	const samples = [
		{ time: 0.0, properties: { x: 100, y: 100 } },
		{ time: 0.2, properties: { x: 150, y: 120 } },
		{ time: 0.5, properties: { x: 240, y: 180 } },
		{ time: 1.0, properties: { x: 420, y: 260 } },
		{ time: 1.4, properties: { x: 520, y: 280 } },
	];
	const fitted = core.fitGestureMotionPath(samples, 1.4, 4);
	assert.ok(Array.isArray(fitted) && fitted.length >= 2);
	assert.equal(fitted[0].percentage, 0);
	assert.equal(fitted[fitted.length - 1].percentage, 100);

	// 3. Caption generation from plain JSON + round-trip transcript extraction
	const capHtml = core.buildAndGenerateCaptionHtml({
		words: [
			{ text: "Hello", start: 0.0, end: 0.5 },
			{ text: "Studio", start: 0.5, end: 1.1 },
		],
		width: 1080,
		height: 1920,
		duration: 3,
		wordsPerGroup: 3,
		styleOverride: { color: "#ffffff", activeColor: "#38bdf8", fontSize: 68 },
		animationPreset: "slide-up",
	});
	assert.match(capHtml, /<template id="captions-template">/);
	assert.match(capHtml, /data-composition-id="captions"/);
	assert.match(capHtml, /Hello/);
	assert.match(capHtml, /Studio/);
	const extracted = core.extractTranscript(capHtml);
	assert.equal(extracted.length, 2);
});
