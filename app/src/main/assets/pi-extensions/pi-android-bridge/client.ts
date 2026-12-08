/**
 * Thin authenticated HTTP client for the Pi Android Media v2 & Device Bridge (127.0.0.1:3175).
 * Reads `device-bridge.json` (with 0-HTTP cold-start `usableCapabilities` and `skillPaths`)
 * and polls async render/shizuku jobs with AbortSignal cancellation.
 */
import { readFile } from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";

export interface BridgeConfig {
	port: number;
	token: string;
	usableCapabilities?: string[];
	skillPaths?: string[];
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
	mediaReadGranted: boolean;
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
	) {
		super(hint ? `[${code}] ${message}\nHint: ${hint}` : `[${code}] ${message}`);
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
					skillPaths: Array.isArray(parsed.skillPaths)
						? parsed.skillPaths.map(String)
						: undefined,
				};
				return cachedConfig;
			}
		} catch {
			// next candidate
		}
	}
	cachedConfig = null;
	return null;
}

export async function loadInitialBridgeSnapshot(): Promise<{
	usable?: Set<string>;
	skillPaths: string[];
}> {
	const cfg = await readBridgeConfig(true);
	if (!cfg) return { usable: undefined, skillPaths: [] };
	return {
		usable: Array.isArray(cfg.usableCapabilities) ? new Set(cfg.usableCapabilities) : undefined,
		skillPaths: cfg.skillPaths ?? [],
	};
}

export async function bridgeCall<T = Record<string, unknown>>(
	endpoint: string,
	body?: Record<string, unknown>,
	signal?: AbortSignal,
	timeoutMs = 30_000,
): Promise<T> {
	const cfg = await readBridgeConfig();
	if (!cfg) {
		throw new BridgeError("BRIDGE_DOWN", "Android local bridge config not found.");
	}
	const run = async (c: BridgeConfig): Promise<Response> => {
		const controller = new AbortController();
		const timer = setTimeout(() => controller.abort(), timeoutMs);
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
			if (fresh && fresh.token !== cfg.token) res = await run(fresh);
		}
	} catch (error) {
		const msg = error instanceof Error ? error.message : String(error);
		throw new BridgeError("BRIDGE_DOWN", `Failed to reach Android bridge (${endpoint}): ${msg}`);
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
		throw new BridgeError(code, reason || `Bridge error ${res.status}`, hint);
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
	const pollMs = options.pollMs ?? 250;
	const deadline = Date.now() + (options.maxWaitMs ?? 15 * 60 * 1000);
	let lastReported = -1;

	while (Date.now() < deadline) {
		if (options.signal?.aborted) {
			await bridgeCall("/app/jobs/cancel", { jobId }).catch(() => {});
			throw new BridgeError("CANCELLED", `Job ${jobId} cancelled.`);
		}
		const status = await bridgeCall<JobStatus>("/app/jobs/status", { jobId }, options.signal, 10_000);
		if (status.progress !== lastReported) {
			lastReported = status.progress;
			options.onProgress?.(status);
		}
		if (status.status === "completed") return status;
		if (status.status === "failed") throw new BridgeError("ERROR", status.error || `Job ${jobId} failed.`);
		if (status.status === "cancelled") throw new BridgeError("CANCELLED", `Job ${jobId} was cancelled.`);
		await new Promise((resolve) => setTimeout(resolve, pollMs));
	}
	await bridgeCall("/app/jobs/cancel", { jobId }).catch(() => {});
	throw new BridgeError("TIMEOUT", `Job ${jobId} timed out.`);
}
