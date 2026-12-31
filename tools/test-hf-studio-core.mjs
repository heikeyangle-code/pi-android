#!/usr/bin/env node
/**
 * Bare-V8 contract test for app/src/main/assets/studio-editor/hf-studio-core.js.
 *
 * Runs the official `@hyperframes/sdk` bundle inside a completely EMPTY Node
 * `vm.createContext({})` — zero browser/Node APIs, zero external polyfills —
 * matching Android's `androidx.javascriptengine` (`JavaScriptIsolate`) bare V8 runtime.
 */
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import vm from "node:vm";
import { brotliDecompressSync } from "node:zlib";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const BUNDLE_PATH = join(ROOT, "app/src/main/assets/studio-editor/hf-studio-core.js");
const RUNTIME_BR_PATH = join(ROOT, "app/src/main/assets/studio-editor/hyperframe.runtime.iife.js.br");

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
    <video id="clip-a" class="clip" src="assets/videos/a.mp4" data-start="0" data-duration="6" data-track-index="0" data-link="av-1" data-sync-origin="av-1" style="position:absolute;left:0px;top:0px;width:1080px;height:1920px;z-index:1"></video>
    <audio id="audio-a" class="clip" src="assets/audio/a.mp3" data-start="0" data-duration="6" data-track-index="1" data-link="av-1" data-sync-origin="av-1"></audio>
    <h1 id="title-a" class="clip" data-start="1" data-duration="4" data-track-index="2" style="position:absolute;left:80px;top:200px;width:900px;height:140px;z-index:2">Hello</h1>
    <div id="badge-a" class="clip" data-start="2" data-duration="3" data-track-index="3" style="position:absolute;left:80px;top:400px;width:300px;height:80px;z-index:3">Badge</div>
  </div>
  <script>
    window.__timelines = window.__timelines || {};
    const tl = gsap.timeline({ paused: true });
    tl.to("#title-a", { opacity: 1, y: 0, duration: 0.5, ease: "power2.out" }, 1);
    window.__timelines["main"] = tl;
  </script>
</body>
</html>`;

test("official hyperframe.runtime.iife.js.br decompresses, parses cleanly, and includes hitTestAt + hf-parent bridge", async () => {
	const compressed = await readFile(RUNTIME_BR_PATH);
	const code = brotliDecompressSync(compressed).toString("utf8");
	assert.ok(code.length > 200_000, "official runtime bundle should contain full HyperFrames runtime");
	// Syntax-check entire official IIFE in V8 without browser DOM
	assert.doesNotThrow(() => new vm.Script(code, { filename: "hyperframe.runtime.iife.js" }));
	assert.ok(code.includes("__hfHitTestAt"), "must expose official pixel-alpha hitTestAt");
	assert.ok(code.includes("hf-parent"), "must include official hf-parent postMessage bridge");
	assert.ok(code.includes("set-media-output-muted"), "must support single-owner media audio mute switching");
	assert.ok(code.includes("set-web-audio-media-disabled"), "must support Web Audio FX routing toggle");
});

test("hf-studio-core.js loads cleanly in 100% empty bare V8 and exports full @hyperframes/sdk + official helpers", async () => {
	const core = await createBareV8Core();
	const required = [
		"openComposition",
		"openSdkSession",
		"dispatchSdkOps",
		"canSdkOp",
		"querySdkSession",
		"syncClipAction",
		"closeSdkSession",
		"getOfficialRegistries",
		"splitElementInHtml",
		"relinkSplitHalvesInHtml",
		"trimElementInHtml",
		"duplicateElementInHtml",
		"applyFreezeFrameToHtml",
		"freezeFrameMediaTime",
		"readFreezeSource",
		"wrapElementsInHtml",
		"unwrapElementsFromHtml",
		"parseGsapScriptAcorn",
		"fitGestureMotionPath",
		"extractTranscript",
		"buildAndGenerateCaptionHtml",
	];
	for (const fn of required) {
		assert.equal(typeof core[fn], "function", `missing export: ${fn}`);
	}
});

test("getOfficialRegistries() returns exact verbatim upstream counts and complete schemas", async () => {
	const core = await createBareV8Core();
	const reg = core.getOfficialRegistries();
	assert.equal(reg.colorPresets.length, 18, "must expose all 18 official HF_COLOR_GRADING_PRESETS");
	assert.equal(reg.colorPalettes.length, 15, "must expose all 15 official HF_COLOR_GRADING_PALETTES");
	assert.equal(reg.vfxEffects.length, 5, "must expose all 5 official HF_VFX effects");
	assert.equal(reg.audioFxEffects.length, 17, "must expose all 17 official HF_AUDIO_FX DSP nodes");
	assert.equal(reg.audioFxPresets.length, 22, "must expose all 22 official HF_AUDIO_FX_PRESETS");

	const families = new Set(reg.audioFxPresets.map((p) => p.family));
	for (const fam of ["voice", "repair", "character", "space"]) {
		assert.ok(families.has(fam), `missing official audio preset family: ${fam}`);
	}
	for (const eff of [...reg.vfxEffects, ...reg.audioFxEffects]) {
		assert.ok(eff.id && eff.label, "effect must carry id & label");
		assert.ok(Array.isArray(eff.params) && eff.params.length > 0, `effect ${eff.id} must expose official params`);
	}
});

test("@hyperframes/sdk full session: metadata, text, style, attributes, linked timing, syncOffset + moveIntoSync/slipIntoSync, variables CRUD, GSAP keyframes + arcPath, cascade remove", async () => {
	const core = await createBareV8Core();

	// 1. Open session & stamp stable data-hf-id
	const opened = await core.openSdkSession(SAMPLE_HTML);
	assert.match(opened.html, /data-hf-id="/);
	assert.ok(opened.rootHfId, "rootHfId must resolve");

	// 2. Atomic batch: setCompositionMetadata + setText + setStyle + setAttribute + reorderElements
	const r1 = await core.dispatchSdkOps(opened.html, [
		{ type: "setCompositionMetadata", duration: 15, width: 1920, height: 1080 },
		{ type: "setText", target: "title-a", value: "SDK Title" },
		{ type: "setStyle", target: "title-a", styles: { "font-size": "88px", color: "#38bdf8" } },
		{ type: "setAttribute", target: "__root__", name: "data-motion-blur", value: "on" },
		{ type: "setAttribute", target: "clip-a", name: "data-color-grading", value: JSON.stringify({ enabled: true, preset: "warm-daylight", palette: ["#0b132b", "#f4d35e"] }) },
		{ type: "reorderElements", entries: [{ target: "clip-a", zIndex: 10 }, { target: "title-a", zIndex: 20 }] },
	]);
	assert.equal(r1.ok, true, r1.error);
	assert.match(r1.html, /data-duration="15"/);
	assert.match(r1.html, /data-width="1920"/);
	assert.match(r1.html, /data-height="1080"/);
	assert.match(r1.html, /SDK Title/);
	assert.match(r1.html, /font-size:\s*88px/);
	assert.match(r1.html, /data-motion-blur="on"/);
	assert.match(r1.html, /warm-daylight/);
	assert.match(r1.html, /z-index:\s*20/);

	// 3. setTiming linked vs unlinked -> querySdkSession detects exact syncOffsets -> moveIntoSync & slipIntoSync repair it
	const r2 = await core.dispatchSdkOps(r1.html, [
		{ type: "setTiming", target: "clip-a", start: 1.5, duration: 5, trackIndex: 0, linked: true },
	]);
	assert.equal(r2.ok, true, r2.error);
	assert.match(r2.html, /id="clip-a"[^>]*data-start="1\.5"/);
	assert.match(r2.html, /id="audio-a"[^>]*data-start="1\.5"/);

	// Push only audio-a out of sync by +0.5s (15 frames at 30fps)
	const rDrift = await core.dispatchSdkOps(r2.html, [
		{ type: "setTiming", target: "audio-a", start: 2.0, linked: false },
	]);
	assert.equal(rDrift.ok, true, rDrift.error);
	const queriedDrift = await core.querySdkSession(rDrift.html, 30);
	assert.equal(queriedDrift.ok, true, queriedDrift.error);
	const driftValues = Object.values(queriedDrift.syncOffsets);
	assert.ok(driftValues.includes(15) && driftValues.includes(-15), "querySdkSession must report signed +/-15f A/V drift");

	// Test slipIntoSync on drifted copy
	const rSlipped = await core.syncClipAction(rDrift.html, "slipIntoSync", "audio-a");
	assert.equal(rSlipped.ok, true, rSlipped.error);
	assert.match(rSlipped.html, /data-media-start="0\.5"/);
	const qSlipped = await core.querySdkSession(rSlipped.html, 30);
	assert.equal(Object.keys(qSlipped.syncOffsets).length, 0, "slipIntoSync must clear A/V drift");

	// Test moveIntoSync on drifted copy
	const rSynced = await core.syncClipAction(rDrift.html, "moveIntoSync", "audio-a");
	assert.equal(rSynced.ok, true, rSynced.error);
	const queriedSynced = await core.querySdkSession(rSynced.html, 30);
	assert.equal(Object.keys(queriedSynced.syncOffsets).length, 0, "moveIntoSync must clear A/V drift");

	// canSdkOp validates capability cleanly
	const canCheck = await core.canSdkOp(rSynced.html, { type: "setText", target: "title-a", value: "Check" });
	assert.equal(canCheck.ok, true);

	// 4. addElement inside "__root__" automatically mints data-hf-id
	const r3 = await core.dispatchSdkOps(rSynced.html, [
		{
			type: "addElement",
			parent: "__root__",
			index: 999999,
			html: `<h2 id="sub-title" class="clip" data-start="0" data-duration="3" data-track-index="4" style="position:absolute;left:100px;top:600px">Added</h2>`,
		},
	]);
	assert.equal(r3.ok, true, r3.error);
	assert.match(r3.html, /id="sub-title"/);
	assert.match(r3.html, /Added/);

	// 5. Variables full CRUD: declareVariable -> updateVariableDeclaration -> setVariableValue -> removeVariableDeclaration
	const r4 = await core.dispatchSdkOps(r3.html, [
		{
			type: "declareVariable",
			declaration: { id: "headline", type: "string", label: "Headline", default: "Launch" },
		},
		{
			type: "updateVariableDeclaration",
			id: "headline",
			declaration: { id: "headline", type: "string", label: "Hero Headline", default: "Launch" },
		},
		{ type: "setVariableValue", id: "headline", value: "Shipped" },
	]);
	assert.equal(r4.ok, true, r4.error);
	const qVars = await core.querySdkSession(r4.html, 30);
	assert.equal(qVars.variables.find((v) => v.id === "headline")?.label, "Hero Headline");
	assert.equal(qVars.variableValues.headline, "Shipped");

	const r4Del = await core.dispatchSdkOps(r4.html, [
		{ type: "removeVariableDeclaration", id: "headline" },
	]);
	assert.equal(r4Del.ok, true, r4Del.error);
	const qVarsAfter = await core.querySdkSession(r4Del.html, 30);
	assert.equal(qVarsAfter.variables.find((v) => v.id === "headline"), undefined);

	// 6. GSAP: addGsapTween -> parse -> setGsapTween -> convertToKeyframes -> setArcPath -> fitGestureMotionPath + addWithKeyframes
	const r5 = await core.dispatchSdkOps(r4Del.html, [
		{
			type: "addGsapTween",
			target: "badge-a",
			tween: { method: "to", position: 2, duration: 0.6, ease: "power3.out", properties: { x: 200, y: 120, opacity: 0.5 } },
		},
	]);
	assert.equal(r5.ok, true, r5.error);
	const scriptMatch = r5.html.match(/<script>([\s\S]*?)<\/script>/);
	assert.ok(scriptMatch);
	const parsedAnims = core.parseGsapScriptAcorn(scriptMatch[1]);
	assert.ok(parsedAnims.animations.length >= 2);
	const badgeAnim = parsedAnims.animations.find((a) => String(a.targetSelector).includes("data-hf-id"));
	assert.ok(badgeAnim, "SDK addGsapTween must emit canonical data-hf-id tween");

	const r6 = await core.dispatchSdkOps(r5.html, [
		{ type: "setGsapTween", animationId: badgeAnim.id, properties: { duration: 1.2, ease: "back.out(1.7)" } },
		{ type: "convertToKeyframes", animationId: badgeAnim.id },
	]);
	assert.equal(r6.ok, true, r6.error);
	assert.match(r6.html, /keyframes/);

	const r6Arc = await core.dispatchSdkOps(r6.html, [
		{
			type: "setArcPath",
			animationId: badgeAnim.id,
			config: { enabled: true, autoRotate: false, segments: [{ curviness: 1.25 }] },
		},
	]);
	assert.equal(r6Arc.ok, true, r6Arc.error);

	const samples = [
		{ time: 0, properties: { x: 0, y: 0 } },
		{ time: 0.5, properties: { x: 120, y: 80 } },
		{ time: 1.0, properties: { x: 300, y: 40 } },
	];
	const fitted = core.fitGestureMotionPath(samples, 1.0, 4);
	assert.ok(Array.isArray(fitted) && fitted.length >= 2);
	const r7 = await core.dispatchSdkOps(r6Arc.html, [
		{
			type: "addWithKeyframes",
			targetSelector: "#badge-a",
			position: 3,
			duration: 1.0,
			keyframes: fitted.map((k) => ({ percentage: k.percentage, properties: k.properties, ease: k.ease })),
		},
	]);
	assert.equal(r7.ok, true, r7.error);

	// 7. removeElement cascades & cleans SDK-authored [data-hf-id] GSAP tweens targeting the removed element!
	const r8 = await core.dispatchSdkOps(r7.html, [
		{ type: "removeElement", target: "badge-a" },
	]);
	assert.equal(r8.ok, true, r8.error);
	assert.ok(!r8.html.includes('id="badge-a"'));
	assert.ok(!r8.html.includes(badgeAnim.targetSelector), "SDK removeElement must cascade-remove dangling GSAP tween");

	core.closeSdkSession();
});

test("Studio-specific official helpers: split, relink, trim, duplicate, applyFreezeFrameToHtml, wrap/unwrap, captions", async () => {
	const core = await createBareV8Core();
	const opened = await core.openSdkSession(SAMPLE_HTML);

	const trimmed = core.trimElementInHtml(opened.html, { id: "clip-a" }, { start: 0 }, { start: 1, duration: 4 });
	assert.equal(trimmed.refusal, undefined);
	assert.match(trimmed.html, /data-start="1"/);

	// Official freezeFrame.ts: splits video & linked audio, inserts frozen <img>, shifts trailing clips + GSAP tweens
	const frozen = core.applyFreezeFrameToHtml(trimmed.html, {
		target: { id: "clip-a" },
		playhead: 2.5,
		imageSrc: "assets/stills/freeze-1.png",
		holdSeconds: 1.5,
	});
	assert.ok(frozen && frozen.freezeId, "official applyFreezeFrameToHtml must return { html, freezeId }");
	assert.match(frozen.html, /assets\/stills\/freeze-1\.png/);
	assert.match(frozen.html, /data-timeline-label="Freeze"/);

	const split = core.splitElementInHtml(trimmed.html, { id: "clip-a" }, 3, "clip-a-right");
	assert.equal(split.matched, true);
	assert.ok(split.newId);
	const relinked = core.relinkSplitHalvesInHtml(split.html, [split.newId]);
	assert.equal(typeof relinked, "string");

	const dup = core.duplicateElementInHtml(relinked, { id: "badge-a" }, "badge-copy", 5, 3);
	assert.equal(dup.matched, true);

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
	const unwrapped = core.unwrapElementsFromHtml(wrapped.html, { selector: '[data-hf-group="hero-group"]' });
	assert.equal(unwrapped.unwrapped, true);

	const captionHtml = core.buildAndGenerateCaptionHtml({
		words: [
			{ text: "Hello", start: 0, end: 0.5 },
			{ text: "World", start: 0.5, end: 1.0 },
		],
		width: 1080,
		height: 1920,
		duration: 2,
		wordsPerGroup: 2,
		animationPreset: "slide-up",
		styleOverride: { fontSize: 64, color: "#ffffff", activeColor: "#38bdf8" },
	});
	assert.match(captionHtml, /Hello/);
	assert.match(captionHtml, /World/);
	const extracted = core.extractTranscript(captionHtml);
	assert.ok(Array.isArray(extracted) && extracted.length >= 2);
});
