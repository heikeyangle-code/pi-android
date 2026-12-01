/**
 * Thin authenticated HTTP client for the Android local media, GPU & Shizuku bridge (127.0.0.1:3175).
 * Reads `device-bridge.json` (with 0-HTTP cold-start `usableCapabilities` snapshot) and
 * provides structured error mapping + async job polling with real AbortSignal cancellation.
 */
import { readFile } from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";

export interface BridgeConfig {
	port: number;
	token: string;
	usableCapabilities?: string[];
}

export interface BridgeCapability {
	id: string;
	title: string;
	summary: string;
	enabled: boolean;
	enabledForSession: boolean;
	usable: boolean;
	reason: string | null;
}

export interface BridgeHealth {
	ok: boolean;
	version: number;
	sdkInt: number;
	agslSupported: boolean;
	mediaReadGranted: boolean;
	mediaFullGranted?: boolean;
	workspace: string;
	capabilities: BridgeCapability[];
}

export interface JobStatus {
	jobId: string;
	kind: string;
	status: "queued" | "running" | "completed" | "failed" | "cancelled";
	progress: number;
	stage: string;
	output?: Record<string, unknown>;
	error?: string;
}

export class BridgeError extends Error {
	constructor(
		public readonly code: string,
		message: string,
		public readonly hint?: string,
		public readonly retryable?: boolean,
	) {
		const retrySuffix = retryable ? " (retryable)" : "";
		super(
			hint
				? `[${code}]${retrySuffix} ${message}\nHint: ${hint}`
				: `[${code}]${retrySuffix} ${message}`,
		);
		this.name = "BridgeError";
	}
}

const CANDIDATE_PATHS = (): string[] => {
	const paths: string[] = [];
	if (process.env.PI_ANDROID_BRIDGE_FILE) paths.push(process.env.PI_ANDROID_BRIDGE_FILE);
	if (process.env.PI_CODING_AGENT_DIR) paths.push(join(process.env.PI_CODING_AGENT_DIR, "device-bridge.json"));
	paths.push(
		join(homedir(), ".pi", "agent", "device-bridge.json"),
		join(homedir(), ".pi", "device-bridge.json"),
		"/root/.pi/device-bridge.json",
		"/root/.pi/agent/device-bridge.json",
	);
	return paths;
};

let cachedConfig: BridgeConfig | null = null;

export async function readBridgeConfig(forceRefresh = false): Promise<BridgeConfig | null> {
	if (cachedConfig && !forceRefresh) return cachedConfig;
	for (const path of CANDIDATE_PATHS()) {
		try {
			const raw = await readFile(path, "utf8");
			const parsed = JSON.parse(raw) as Partial<BridgeConfig>;
			if (typeof parsed.port === "number" && typeof parsed.token === "string" && parsed.token.length > 0) {
				cachedConfig = {
					port: parsed.port,
					token: parsed.token,
					usableCapabilities: Array.isArray(parsed.usableCapabilities)
						? parsed.usableCapabilities.map(String)
						: undefined,
				};
				return cachedConfig;
			}
		} catch {
			// Try next candidate path.
		}
	}
	cachedConfig = null;
	return null;
}

export async function loadInitialUsableCapabilities(): Promise<Set<string> | undefined> {
	const cfg = await readBridgeConfig(true);
	if (!cfg || !Array.isArray(cfg.usableCapabilities)) return undefined;
	return new Set(cfg.usableCapabilities);
}

function abortableSleep(ms: number, signal?: AbortSignal): Promise<void> {
	if (signal?.aborted) return Promise.resolve();
	return new Promise((resolve) => {
		const onAbort = () => {
			clearTimeout(timer);
			resolve();
		};
		const timer = setTimeout(() => {
			signal?.removeEventListener("abort", onAbort);
			resolve();
		}, ms);
		signal?.addEventListener("abort", onAbort, { once: true });
	});
}

export async function bridgeCall<T = Record<string, unknown>>(
	endpoint: string,
	body?: Record<string, unknown>,
	signal?: AbortSignal,
	timeoutMs = 30_000,
): Promise<T> {
	if (signal?.aborted) {
		throw new BridgeError("CANCELLED", `Request cancelled (${endpoint}).`);
	}
	const cfg = await readBridgeConfig();
	if (!cfg) {
		throw new BridgeError("BRIDGE_DOWN", "Android local bridge config not found.", undefined, true);
	}

	let timedOut = false;
	const run = async (c: BridgeConfig): Promise<Response> => {
		const controller = new AbortController();
		timedOut = false;
		const timer = setTimeout(() => {
			timedOut = true;
			controller.abort();
		}, timeoutMs);
		const onAbort = () => controller.abort();
		signal?.addEventListener("abort", onAbort, { once: true });
		try {
			return await fetch(`http://127.0.0.1:${c.port}${endpoint}`, {
				method: "POST",
				headers: {
					"Content-Type": "application/json",
					Authorization: `Bearer ${c.token}`,
				},
				body: JSON.stringify(body ?? {}),
				signal: controller.signal,
			});
		} finally {
			clearTimeout(timer);
			signal?.removeEventListener("abort", onAbort);
		}
	};

	let res: Response;
	try {
		res = await run(cfg);
		if (res.status === 401) {
			const fresh = await readBridgeConfig(true);
			if (fresh && fresh.token !== cfg.token) {
				res = await run(fresh);
			}
		}
	} catch (error) {
		if (signal?.aborted) {
			throw new BridgeError("CANCELLED", `Request cancelled (${endpoint}).`);
		}
		if (timedOut) {
			throw new BridgeError("TIMEOUT", `Android bridge request timed out after ${timeoutMs}ms (${endpoint}).`, undefined, true);
		}
		const msg = error instanceof Error ? error.message : String(error);
		throw new BridgeError("BRIDGE_DOWN", `Failed to reach Android bridge (${endpoint}): ${msg}`, undefined, true);
	}

	const text = await res.text();
	let data: Record<string, unknown>;
	try {
		data = text ? (JSON.parse(text) as Record<string, unknown>) : {};
	} catch {
		throw new BridgeError("ERROR", `Invalid bridge JSON (${res.status}): ${text.slice(0, 200)}`);
	}

	if (!res.ok || data.ok === false) {
		const code = typeof data.code === "string" ? data.code : `HTTP_${res.status}`;
		const reason = typeof data.reason === "string" ? data.reason : typeof data.error === "string" ? data.error : text;
		const hint = typeof data.hint === "string" ? data.hint : undefined;
		const retryable = typeof data.retryable === "boolean" ? data.retryable : undefined;
		throw new BridgeError(code, reason || `Bridge error ${res.status}`, hint, retryable);
	}
	return data as T;
}

export async function bridgeHealth(signal?: AbortSignal): Promise<BridgeHealth | null> {
	try {
		return await bridgeCall<BridgeHealth>("/app/health", {}, signal, 2_500);
	} catch {
		return null;
	}
}

export async function waitForJob(
	jobId: string,
	options: {
		signal?: AbortSignal;
		onProgress?: (status: JobStatus) => void;
		pollMs?: number;
		maxWaitMs?: number;
	} = {},
): Promise<JobStatus> {
	const pollMs = options.pollMs ?? 300;
	const deadline = Date.now() + (options.maxWaitMs ?? 10 * 60 * 1000);
	let lastReported = -1;

	const cancelRemote = async (): Promise<void> => {
		// Never pass the already-aborted caller signal to /app/jobs/cancel.
		await bridgeCall("/app/jobs/cancel", { jobId }, undefined, 5_000).catch(() => {});
	};

	while (Date.now() < deadline) {
		if (options.signal?.aborted) {
			await cancelRemote();
			throw new BridgeError("CANCELLED", `Job ${jobId} cancelled.`);
		}
		let status: JobStatus;
		try {
			status = await bridgeCall<JobStatus>("/app/jobs/status", { jobId }, options.signal, 10_000);
		} catch (error) {
			if (options.signal?.aborted || (error instanceof BridgeError && error.code === "CANCELLED")) {
				await cancelRemote();
				throw new BridgeError("CANCELLED", `Job ${jobId} cancelled.`);
			}
			throw error;
		}
		if (status.progress !== lastReported) {
			lastReported = status.progress;
			options.onProgress?.(status);
		}
		if (status.status === "completed") return status;
		if (status.status === "failed") {
			throw new BridgeError("ERROR", status.error || `Job ${jobId} failed.`);
		}
		if (status.status === "cancelled") {
			throw new BridgeError("CANCELLED", `Job ${jobId} was cancelled.`);
		}
		await abortableSleep(pollMs, options.signal);
	}
	await cancelRemote();
	throw new BridgeError("TIMEOUT", `Job ${jobId} timed out.`);
}
