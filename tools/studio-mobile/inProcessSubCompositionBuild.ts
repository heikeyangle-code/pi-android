/**
 * In-process replacement for upstream `subCompositionBuild.ts` when bundled into a single
 * standalone `studio-server.bundle.mjs` file for Android Node 22.
 *
 * Upstream `subCompositionBuild.ts` spawns `new Worker(join(here, "subCompositionWorker.js"))`
 * next to the compiled module, which does not exist in a single-file bundle and wastes an extra
 * V8 isolate (~35-50 MB RAM) on mobile devices. This shim executes the exact upstream
 * `runPreviewJob` synchronously inside a microtask while preserving every exported type, constant,
 * and deadline helper.
 */
import { STUDIO_PREVIEW_PAGE_DEADLINE_MS } from "@hyperframes/core/studio-preview-mark";
import type { ParsedGsap } from "@hyperframes/parsers";
import { runPreviewJob } from "./previewJobs.js";

export interface BuildJob {
  kind: "build";
  projectDir: string;
  compPath: string;
  compFile: string;
  runtimeUrl: string;
  baseHref: string;
  gsapBaseUrl?: string;
}

export interface FinishJob {
  kind: "finish";
  html: string;
  runtimeUrl: string;
  signature: string;
  projectDir: string;
  compPath: string;
  options: {
    capture: boolean;
    gsapBaseUrl: string;
    gsapMirror?: string | null;
    sandboxedCapture: boolean;
  };
  variables?: Record<string, unknown>;
}

export interface BaseJob {
  kind: "base";
  html: string;
  projectId: string;
  projectDir: string;
  runtimeUrl: string;
}

export interface PartsJob {
  kind: "parts";
  html: string;
  ignore: string[];
}

export interface CompositionsJob {
  kind: "compositions";
  projectDir: string;
  files: string[];
  keptBackForPageInProgressMs: number;
}

export interface GsapParseJob {
  kind: "gsap";
  html: string;
}

export type SubCompositionJob =
  | BuildJob
  | BaseJob
  | FinishJob
  | PartsJob
  | CompositionsJob
  | GsapParseJob;

type Result<J> = J extends BuildJob
  ? { html: string; references: string[] } | { refused: string } | null
  : J extends BaseJob
    ? { html: string; references: string[] }
    : J extends CompositionsJob
      ? { compositions: string[]; unchecked: number }
      : J extends GsapParseJob
        ? ParsedGsap
        : string;

export class SubCompositionDeadlineError extends Error {
  readonly queued: boolean;
  constructor(compPath: string, queued = false) {
    super(`${compPath} took too long to build`);
    this.name = "SubCompositionDeadlineError";
    this.queued = queued;
  }
}

export const SUB_COMPOSITION_DEADLINE_MS = 30_000;
export const ROOT_PREVIEW_DEADLINE_MS = STUDIO_PREVIEW_PAGE_DEADLINE_MS;

export function warmSubCompositionWorker(): void {
  // No-op in single-bundle mobile mode (jobs run in-process with zero worker isolate overhead)
}

export async function runOffThread<J extends SubCompositionJob>(
  job: J,
  deadline: number,
  compPath: string,
): Promise<Result<J>> {
  const timeLeftMs = deadline - performance.now();
  if (timeLeftMs <= 0) {
    throw new SubCompositionDeadlineError(compPath, true);
  }
  return runPreviewJob(job, timeLeftMs) as Result<J>;
}

export function withinDeadline<T>(
  work: Promise<T>,
  deadline: number,
  compPath: string,
): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const late = new Promise<never>((_, reject) => {
    timer = setTimeout(
      () => reject(new SubCompositionDeadlineError(compPath)),
      Math.max(0, deadline - performance.now()),
    );
  });
  return Promise.race([work, late]).finally(() => clearTimeout(timer));
}
