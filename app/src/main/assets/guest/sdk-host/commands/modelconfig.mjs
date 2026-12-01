/**
 * 自定义供应商（`<agentDir>/models.json`）。
 *
 * 官方做法就是编辑 `models.json`，然后让 `ModelRuntime.refresh()` 重读；文件不合法时 SDK 不会抛异常，
 * 而是把原因挂在 `modelRuntime.getError()` 上。所以所有写操作都是事务性的：
 *   写临时文件 → 原子替换 → `refresh()` → 若 `getError()` 有值就恢复旧文件再 `refresh()`，把原话抛给 App。
 *
 * 命令：
 *   models.config.get            读文件 + SDK 当前的加载错误（文件损坏时 config=null）
 *   models.config.set            整份替换
 *   models.config.setProvider    增 / 改一个供应商
 *   models.config.removeProvider 删一个供应商
 *   models.config.probe          从上游端点拉取可用模型列表（仅填表辅助，不写盘、不改 SDK schema）
 *
 * 只动 `providers` 下的条目，文件里其他顶层字段原样保留（SDK 以后加字段不会被我们抹掉）。
 */

import { execSync } from "node:child_process";
import { existsSync } from "node:fs";
import { readFile, rename, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { ERR, HostError, bad, bool, optStr, str } from "../protocol.mjs";

const PROBE_TIMEOUT_MS = 12_000;
const PROBE_TOTAL_TIMEOUT_MS = 18_000;
const PROBE_MAX_BODY_BYTES = 8 * 1024 * 1024;
const ENV_NAME_RE = /^[A-Za-z_][A-Za-z0-9_]*$/;
const DOLLAR_ENV_RE = /^\$([A-Za-z_][A-Za-z0-9_]*)$/;

/**
 * 对齐 Pi 的 `resolve-config-value` 语义解析表单里的 `apiKey` / header 值：
 * - `!shell cmd`：执行命令取 stdout（5 秒超时）；
 * - `$ENV_VAR` 或 `ENV_VAR`：若环境变量存在且非空，取其值；
 * - 其余按字面量返回。
 */
export function resolveConfigValue(raw, env = process.env) {
  if (typeof raw !== "string") return "";
  const trimmed = raw.trim();
  if (!trimmed) return "";

  if (trimmed.startsWith("!")) {
    const cmd = trimmed.slice(1).trim();
    if (!cmd) return "";
    try {
      const out = execSync(cmd, {
        encoding: "utf8",
        timeout: 5_000,
        stdio: ["ignore", "pipe", "pipe"],
      });
      return String(out ?? "").trim();
    } catch (err) {
      const detail = String(err?.stderr ?? err?.message ?? "").trim().split("\n")[0]?.slice(0, 120);
      throw new HostError(
        ERR.REJECTED,
        detail ? `执行凭据命令失败：${detail}` : "执行凭据命令失败，请检查 !命令 是否可执行。",
      );
    }
  }

  const dollar = DOLLAR_ENV_RE.exec(trimmed);
  if (dollar) {
    const v = env?.[dollar[1]];
    if (typeof v === "string" && v.trim()) return v.trim();
    return "";
  }

  if (ENV_NAME_RE.test(trimmed)) {
    const v = env?.[trimmed];
    if (typeof v === "string" && v.trim()) return v.trim();
  }

  return trimmed;
}

function hasHeaderCI(headers, name) {
  const lower = name.toLowerCase();
  return Object.keys(headers).some((k) => k.toLowerCase() === lower);
}

/**
 * 按协议与 Base URL 规划模型列表探测 URL（含 404 回退）与请求头。
 * 纯函数，便于单测直接验证各协议分支。
 */
export function buildProbePlan({ baseUrl, api = "", apiKey = "", authHeader = false, headers = {} }) {
  const rawBase = typeof baseUrl === "string" ? baseUrl.trim() : "";
  if (!rawBase) throw bad("请先填写 Base URL 再拉取模型。");

  let parsed;
  try {
    parsed = new URL(rawBase);
  } catch {
    throw bad(`Base URL 格式无效：${rawBase}`);
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw bad("Base URL 必须以 http:// 或 https:// 开头。");
  }

  const proto = typeof api === "string" ? api.trim().toLowerCase() : "";
  if (proto === "bedrock-converse-stream") {
    throw new HostError(
      ERR.UNSUPPORTED,
      "AWS Bedrock 协议需要 SigV4 签名，不支持直接拉取模型列表，请手动添加模型 ID。",
    );
  }

  const basePathname = parsed.pathname.replace(/\/+$/, "");
  const endsWithModels = /\/models$/i.test(basePathname);
  const endsWithVersion = /\/v\d+(beta\d*|alpha\d*)?$/i.test(basePathname);
  const joinPath = (suffix) => {
    const u = new URL(parsed.href);
    u.hash = "";
    u.pathname = suffix ? `${basePathname}${suffix}` : (basePathname || "/");
    return u.href;
  };

  const reqHeaders = {};
  if (headers && typeof headers === "object" && !Array.isArray(headers)) {
    for (const [k, v] of Object.entries(headers)) {
      const key = String(k ?? "").trim();
      if (!key) continue;
      reqHeaders[key] = typeof v === "string" ? v : String(v ?? "");
    }
  }
  if (!hasHeaderCI(reqHeaders, "Accept")) {
    reqHeaders.Accept = "application/json";
  }

  const urls = [];
  const pushUrl = (u) => {
    if (u && !urls.includes(u)) urls.push(u);
  };

  const isAnthropic = proto === "anthropic-messages";
  const isGemini =
    proto === "google-generative-ai" || proto === "google-gemini-cli" || proto === "google-vertex";

  if (isAnthropic) {
    if (endsWithModels) {
      pushUrl(joinPath(""));
    } else if (endsWithVersion) {
      pushUrl(joinPath("/models"));
    } else {
      pushUrl(joinPath("/v1/models"));
      pushUrl(joinPath("/models"));
    }
    if (!hasHeaderCI(reqHeaders, "anthropic-version")) {
      reqHeaders["anthropic-version"] = "2023-06-01";
    }
    if (apiKey) {
      if (authHeader) {
        if (!hasHeaderCI(reqHeaders, "Authorization")) reqHeaders.Authorization = `Bearer ${apiKey}`;
      } else if (!hasHeaderCI(reqHeaders, "x-api-key") && !hasHeaderCI(reqHeaders, "Authorization")) {
        reqHeaders["x-api-key"] = apiKey;
      }
    }
  } else if (isGemini) {
    if (endsWithModels) {
      pushUrl(joinPath(""));
    } else if (endsWithVersion) {
      pushUrl(joinPath("/models"));
    } else {
      pushUrl(joinPath("/v1beta/models"));
      pushUrl(joinPath("/models"));
      pushUrl(joinPath("/v1/models"));
    }
    if (apiKey) {
      if (authHeader) {
        if (!hasHeaderCI(reqHeaders, "Authorization")) reqHeaders.Authorization = `Bearer ${apiKey}`;
      } else if (!hasHeaderCI(reqHeaders, "x-goog-api-key") && !hasHeaderCI(reqHeaders, "Authorization")) {
        reqHeaders["x-goog-api-key"] = apiKey;
      }
    }
  } else {
    // OpenAI-compatible（openai-completions / openai-responses / azure-openai-responses / 默认留空）
    if (endsWithModels) {
      pushUrl(joinPath(""));
    } else {
      pushUrl(joinPath("/models"));
      if (!endsWithVersion) {
        pushUrl(joinPath("/v1/models"));
      }
    }
    if (apiKey && !hasHeaderCI(reqHeaders, "Authorization")) {
      reqHeaders.Authorization = `Bearer ${apiKey}`;
    }
  }

  return { urls, headers: reqHeaders };
}

function positiveInt(...candidates) {
  for (const c of candidates) {
    const n = typeof c === "number" ? c : typeof c === "string" && /^\d+$/.test(c.trim()) ? Number(c.trim()) : NaN;
    if (Number.isFinite(n) && n > 0 && n <= 100_000_000) return Math.floor(n);
  }
  return null;
}

const PI_THINKING_LEVELS = ["off", "minimal", "low", "medium", "high", "xhigh", "max"];
const PI_THINKING_LEVEL_SET = new Set(PI_THINKING_LEVELS);
const OFF_THINKING_ALIASES = new Set(["none", "disabled", "false", "0"]);
const DEGRADED_THINKING_ALIASES = { ultra: "high" };

function resolveEffectiveThinkingLevels(map) {
  return PI_THINKING_LEVELS.filter((level) => {
    const mapped = map && typeof map === "object" ? map[level] : undefined;
    if (mapped === null) return false;
    if (level === "xhigh" || level === "max") return mapped !== undefined;
    return true;
  });
}

function extractLevelToken(entry) {
  if (typeof entry === "string") return entry.trim();
  if (entry && typeof entry === "object") {
    for (const key of ["effort", "level", "id", "name", "value"]) {
      if (typeof entry[key] === "string" && entry[key].trim()) return entry[key].trim();
    }
  }
  return "";
}

/**
 * 解析上游 `/models` 返回的推理档位元数据，生成符合 Pi SDK 1.7.0 `ThinkingLevelMapSchema` 的映射。
 * 兼容：
 * - 直接下发的 `thinkingLevelMap` / `thinking_level_map`（保留合法字符串值与 null 隐藏项）
 * - `reasoning_levels` / `reasoningLevels` / `supported_reasoning_levels` / `thinking_levels`（字符串或 `{ effort }` 对象数组）
 * - 别名与降级：`none` → `off: "none"`，`disabled` → 识别为 `off`，`ultra` → 降级至 `high` 并记入 `thinkingDegraded`，
 *   其他私有档位名（如 `light` / `balanced` / `deep`）记入 `thinkingUnmapped` 并保留 Pi 默认 5 档。
 */
export function parseThinkingMetadata(item) {
  const empty = {
    hasThinkingMeta: false,
    thinkingLevelMap: null,
    thinkingLevels: null,
    thinkingDegraded: null,
    thinkingUnmapped: null,
  };
  if (!item || typeof item !== "object") return empty;

  const rawMap =
    (item.thinkingLevelMap && typeof item.thinkingLevelMap === "object" && !Array.isArray(item.thinkingLevelMap)
      ? item.thinkingLevelMap
      : null) ??
    (item.thinking_level_map && typeof item.thinking_level_map === "object" && !Array.isArray(item.thinking_level_map)
      ? item.thinking_level_map
      : null);

  if (rawMap) {
    const cleaned = {};
    let hasPositive = false;
    for (const lvl of PI_THINKING_LEVELS) {
      if (!(lvl in rawMap)) continue;
      const v = rawMap[lvl];
      if (v === null) {
        cleaned[lvl] = null;
      } else if (typeof v === "string" && v.trim()) {
        cleaned[lvl] = v.trim();
        hasPositive = true;
      }
    }
    if (Object.keys(cleaned).length > 0) {
      return {
        hasThinkingMeta: hasPositive,
        thinkingLevelMap: cleaned,
        thinkingLevels: resolveEffectiveThinkingLevels(cleaned),
        thinkingDegraded: null,
        thinkingUnmapped: null,
      };
    }
  }

  const rawLists = [
    item.reasoning_levels,
    item.reasoningLevels,
    item.supported_reasoning_levels,
    item.supportedReasoningLevels,
    item.thinking_levels,
    item.thinkingLevels,
    item.capabilities?.reasoning_levels,
    item.capabilities?.supported_reasoning_levels,
    item.capabilities?.thinking_levels,
  ];
  const rawList = rawLists.find((x) => Array.isArray(x) && x.length > 0);
  if (!rawList) return empty;

  const map = {};
  const degraded = [];
  const unmapped = [];
  const seenDegraded = new Set();
  const seenUnmapped = new Set();
  let tokenCount = 0;

  for (const entry of rawList) {
    const raw = extractLevelToken(entry);
    if (!raw) continue;
    tokenCount++;
    const lower = raw.toLowerCase();
    if (PI_THINKING_LEVEL_SET.has(lower)) {
      if (lower === "xhigh" || lower === "max") {
        map[lower] = lower;
      }
      continue;
    }
    if (OFF_THINKING_ALIASES.has(lower)) {
      if (lower === "none" && !("off" in map)) {
        map.off = "none";
      }
      continue;
    }
    if (lower in DEGRADED_THINKING_ALIASES) {
      const target = DEGRADED_THINKING_ALIASES[lower];
      const tag = `${raw}→${target}`;
      if (!seenDegraded.has(lower)) {
        seenDegraded.add(lower);
        degraded.push(tag);
      }
      continue;
    }
    if (!seenUnmapped.has(lower)) {
      seenUnmapped.add(lower);
      unmapped.push(raw);
    }
  }

  if (tokenCount === 0) return empty;
  const hasMapEntries = Object.keys(map).length > 0;
  return {
    hasThinkingMeta: true,
    thinkingLevelMap: hasMapEntries ? map : null,
    thinkingLevels: resolveEffectiveThinkingLevels(hasMapEntries ? map : null),
    thinkingDegraded: degraded.length > 0 ? degraded : null,
    thinkingUnmapped: unmapped.length > 0 ? unmapped : null,
  };
}

function detectReasoning(item, hasThinkingMeta = false) {
  if (!item || typeof item !== "object") return null;
  if (item.reasoning === true || item.thinking === true) return true;
  if (item.capabilities?.reasoning === true || item.capabilities?.thinking === true) return true;
  if (Array.isArray(item.supported_parameters)) {
    if (item.supported_parameters.includes("reasoning") || item.supported_parameters.includes("include_reasoning")) {
      return true;
    }
  }
  if (hasThinkingMeta && item.reasoning !== false && item.thinking !== false) return true;
  return null;
}

function detectImages(item) {
  if (!item || typeof item !== "object") return null;
  if (item.capabilities?.vision === true || item.capabilities?.image === true || item.vision === true) return true;
  if (Array.isArray(item.input) && item.input.includes("image")) return true;
  if (Array.isArray(item.input_modalities) && item.input_modalities.includes("image")) return true;
  if (Array.isArray(item.architecture?.input_modalities) && item.architecture.input_modalities.includes("image")) {
    return true;
  }
  if (typeof item.architecture?.modality === "string" && item.architecture.modality.toLowerCase().includes("image")) {
    return true;
  }
  return null;
}

/**
 * 解析上游 `/models` 响应（兼容 OpenAI / OpenRouter / One-API / New-API / Anthropic / Gemini / Ollama）。
 * 返回按上游顺序去重后的模型数组；仅在接口明确提供元数据时填充能力字段，不臆测覆盖。
 */
export function parseProbedModels(payload) {
  let list = null;
  if (Array.isArray(payload)) list = payload;
  else if (payload && typeof payload === "object") {
    if (Array.isArray(payload.data)) list = payload.data;
    else if (Array.isArray(payload.models)) list = payload.models;
    else if (Array.isArray(payload.items)) list = payload.items;
    else if (Array.isArray(payload.result)) list = payload.result;
  }
  if (!list) return null;

  const seen = new Set();
  const out = [];
  for (const item of list) {
    if (typeof item === "string") {
      const id = item.trim().replace(/^models\//, "");
      if (!id || seen.has(id)) continue;
      seen.add(id);
      out.push({
        id,
        name: null,
        contextWindow: null,
        maxTokens: null,
        reasoning: null,
        acceptsImages: null,
        thinkingLevelMap: null,
        thinkingLevels: null,
        thinkingDegraded: null,
        thinkingUnmapped: null,
      });
      continue;
    }
    if (!item || typeof item !== "object") continue;

    const rawId =
      typeof item.id === "string" && item.id.trim()
        ? item.id.trim()
        : typeof item.model === "string" && item.model.trim()
          ? item.model.trim()
          : typeof item.name === "string" && item.name.trim()
            ? item.name.trim()
            : "";
    if (!rawId) continue;

    const id = rawId.startsWith("models/") ? rawId.slice("models/".length).trim() : rawId;
    if (!id || seen.has(id)) continue;
    seen.add(id);

    const rawDisplay =
      typeof item.display_name === "string" && item.display_name.trim()
        ? item.display_name.trim()
        : typeof item.displayName === "string" && item.displayName.trim()
          ? item.displayName.trim()
          : typeof item.name === "string" && item.name.trim() && item.name.trim() !== rawId
            ? item.name.trim()
            : null;
    const name = rawDisplay && rawDisplay !== id ? rawDisplay : null;

    const contextWindow = positiveInt(
      item.context_window,
      item.context_length,
      item.max_context_length,
      item.inputTokenLimit,
      item.input_token_limit,
      item.limits?.context,
      item.top_provider?.context_length,
    );
    const maxTokens = positiveInt(
      item.max_completion_tokens,
      item.max_output_tokens,
      item.max_tokens,
      item.outputTokenLimit,
      item.output_token_limit,
      item.limits?.output,
      item.top_provider?.max_completion_tokens,
    );
    const thinking = parseThinkingMetadata(item);
    const reasoning = detectReasoning(item, thinking.hasThinkingMeta);
    const acceptsImages = detectImages(item);

    out.push({
      id,
      name,
      contextWindow,
      maxTokens,
      reasoning,
      acceptsImages,
      thinkingLevelMap: reasoning === true ? thinking.thinkingLevelMap : null,
      thinkingLevels: reasoning === true ? thinking.thinkingLevels : null,
      thinkingDegraded: thinking.thinkingDegraded,
      thinkingUnmapped: thinking.thinkingUnmapped,
    });
  }
  return out;
}

function extractUpstreamErrorMessage(bodyText) {
  if (!bodyText) return "";
  try {
    const parsed = JSON.parse(bodyText);
    const msg =
      parsed?.error?.message ??
      (typeof parsed?.error === "string" ? parsed.error : null) ??
      parsed?.message ??
      parsed?.detail;
    if (typeof msg === "string" && msg.trim()) return msg.trim().slice(0, 180);
  } catch {
    // plain text
  }
  const clean = bodyText.replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim();
  return clean.slice(0, 140);
}

function formatHttpProbeError(status, detail) {
  const suffix = detail ? `（${detail}）` : "";
  if (status === 401 || status === 403) {
    return `鉴权失败（HTTP ${status}）：请检查 API Key、外层凭据或自定义请求头${suffix}`;
  }
  if (status === 404 || status === 405) {
    return `该地址不支持模型列表接口（HTTP ${status}）：请检查 Base URL 是否缺少 /v1，或改用「添加模型」手动填写${suffix}`;
  }
  if (status === 429) {
    return `上游限流（HTTP 429）：请稍后重试${suffix}`;
  }
  return `拉取失败（HTTP ${status}）${suffix}`;
}

export function register(reg, { controller, hub }) {
  const path = () => join(controller.cfg.agentDir, "models.json");
  const authPath = () => join(controller.cfg.agentDir, "auth.json");
  const runtime = () => controller.requireSession().modelRuntime;

  async function readFileConfig() {
    if (!existsSync(path())) return { text: null, config: { providers: {} } };
    const text = await readFile(path(), "utf8");
    try {
      const config = JSON.parse(text);
      return { text, config: config && typeof config === "object" ? config : { providers: {} } };
    } catch {
      // 文件已经坏了：不替用户「修」它，也不在上面叠加 —— 让调用方看到错误，再决定整份替换。
      return { text, config: null };
    }
  }

  /** 若表单里留空 API Key，但指定了已有供应商 ID，尝试复用 Pi 已保存的凭据（外层 auth.json 或 runtime）。 */
  async function resolveStoredProviderKey(providerId) {
    if (!providerId) return "";
    try {
      const rt = runtime();
      if (typeof rt?.authStorage?.getApiKey === "function") {
        const k = await rt.authStorage.getApiKey(providerId);
        if (typeof k === "string" && k.trim()) return k.trim();
      }
      if (typeof rt?.getApiKey === "function") {
        const k = await rt.getApiKey(providerId);
        if (typeof k === "string" && k.trim()) return k.trim();
      }
    } catch {
      // fallback to auth.json below
    }
    try {
      if (!existsSync(authPath())) return "";
      const raw = JSON.parse(await readFile(authPath(), "utf8"));
      const entry = raw?.[providerId];
      if (!entry || typeof entry !== "object") return "";
      if (entry.type === "api_key" && typeof entry.key === "string") {
        return resolveConfigValue(entry.key);
      }
      if (entry.type === "oauth" && typeof entry.access === "string" && entry.access.trim()) {
        return entry.access.trim();
      }
    } catch {
      // ignore unreadable auth.json
    }
    return "";
  }

  /** 事务式写入：成功返回，失败回滚并抛 SDK 的原话。 */
  async function commit(next) {
    const before = await readFileConfig();
    const tmp = `${path()}.tmp-${process.pid}`;
    await writeFile(tmp, JSON.stringify(next, null, 2) + "\n", { mode: 0o600 });
    await rename(tmp, path());
    const rt = runtime();
    await rt.refresh();
    const error = rt.getError();
    if (error) {
      if (before.text === null) await rename(path(), `${path()}.rejected`).catch(() => {});
      else await writeFile(path(), before.text, { mode: 0o600 });
      await rt.refresh();
      throw new HostError(ERR.REJECTED, error);
    }
    hub.emit("models.changed", { providers: Object.keys(next.providers ?? {}) });
    return { providers: Object.keys(next.providers ?? {}) };
  }

  reg.add("models.config.get", async () => {
    const { text, config } = await readFileConfig();
    // 文件被外部改坏时，SDK 的加载错误还是上一次的：让它重读一次，才能给出带行列号的原话。
    if (config === null) await runtime().refresh();
    return { path: path(), exists: text !== null, config, error: runtime().getError() ?? null };
  });

  reg.add("models.config.set", async (args) => {
    if (!args.config || typeof args.config !== "object" || Array.isArray(args.config)) throw bad("config 必须是对象");
    return commit(args.config);
  });

  reg.add("models.config.setProvider", async (args) => {
    const id = str(args, "id");
    if (!id.trim()) throw bad("供应商 id 不能为空");
    if (!args.provider || typeof args.provider !== "object" || Array.isArray(args.provider)) throw bad("provider 必须是对象");
    const { config } = await readFileConfig();
    if (config === null) throw new HostError(ERR.REJECTED, "models.json 现在不是合法的 JSON，先用 models.config.set 整份替换");
    return commit({ ...config, providers: { ...(config.providers ?? {}), [id]: args.provider } });
  });

  reg.add("models.config.removeProvider", async (args) => {
    const id = str(args, "id");
    const { config } = await readFileConfig();
    if (config === null) throw new HostError(ERR.REJECTED, "models.json 现在不是合法的 JSON，先用 models.config.set 整份替换");
    if (!config.providers || !(id in config.providers)) throw new HostError(ERR.NOT_FOUND, `没有这个自定义供应商：${id}`);
    const { [id]: _gone, ...rest } = config.providers;
    return commit({ ...config, providers: rest });
  });

  /**
   * 从上游供应商 `/models` 接口拉取模型列表（仅用于表单辅助填表，不修改任何配置文件）。
   * 尊重 HTTP 代理设置、Pi 的 `apiKey`/`headers` 环境变量与 `!cmd` 解析、以及已保存的外层凭据。
   */
  reg.add("models.config.probe", async (args) => {
    const baseUrl = str(args, "baseUrl");
    const api = optStr(args, "api") ?? "";
    const rawApiKey = optStr(args, "apiKey") ?? "";
    const providerId = (optStr(args, "providerId") ?? "").trim();
    const authHeader = bool(args, "authHeader", false);

    const rawHeaders = args?.headers;
    if (rawHeaders !== undefined && (typeof rawHeaders !== "object" || rawHeaders === null || Array.isArray(rawHeaders))) {
      throw bad("headers 必须是对象");
    }

    let resolvedKey = resolveConfigValue(rawApiKey);
    if (!resolvedKey && providerId) {
      resolvedKey = await resolveStoredProviderKey(providerId);
    }

    const resolvedHeaders = {};
    if (rawHeaders) {
      for (const [k, v] of Object.entries(rawHeaders)) {
        const name = String(k ?? "").trim();
        if (!name || typeof v !== "string") continue;
        resolvedHeaders[name] = resolveConfigValue(v);
      }
    }

    const plan = buildProbePlan({
      baseUrl,
      api,
      apiKey: resolvedKey,
      authHeader,
      headers: resolvedHeaders,
    });

    await controller.ensureHttpSettings?.();

    let lastStatus = null;
    let lastDetail = "";
    let lastUrl = plan.urls[0];
    const deadlineAt = Date.now() + PROBE_TOTAL_TIMEOUT_MS;

    for (let i = 0; i < plan.urls.length; i++) {
      const url = plan.urls[i];
      lastUrl = url;
      const remainingMs = deadlineAt - Date.now();
      if (remainingMs <= 500) {
        throw new HostError(ERR.REJECTED, "拉取模型超时，请检查网络、代理设置或 Base URL。");
      }
      const attemptTimeoutMs = Math.min(PROBE_TIMEOUT_MS, remainingMs);
      let res;
      try {
        res = await fetch(url, {
          method: "GET",
          headers: plan.headers,
          signal: AbortSignal.timeout(attemptTimeoutMs),
        });
      } catch (err) {
        const isTimeout = err?.name === "TimeoutError" || err?.name === "AbortError";
        if (isTimeout) {
          throw new HostError(ERR.REJECTED, "拉取模型超时，请检查网络、代理设置或 Base URL。");
        }
        const causeMsg = String(err?.cause?.message ?? err?.message ?? "").trim().slice(0, 160);
        throw new HostError(
          ERR.REJECTED,
          causeMsg ? `无法连接到该地址：${causeMsg}` : "无法连接到该地址，请检查网络或 Base URL。",
        );
      }

      const contentLen = Number(res.headers.get("content-length") ?? "0");
      if (Number.isFinite(contentLen) && contentLen > PROBE_MAX_BODY_BYTES) {
        throw new HostError(
          ERR.REJECTED,
          `接口 ${url} 返回内容过大（超过 8 MB），请检查 Base URL 是否指向模型列表接口。`,
        );
      }
      const bodyText = await res.text().catch(() => "");
      if (res.ok) {
        let json;
        try {
          json = JSON.parse(bodyText);
        } catch {
          throw new HostError(
            ERR.REJECTED,
            `接口 ${url} 返回的不是 JSON，请检查 Base URL 是否正确（或改用「添加模型」手动填写）。`,
          );
        }
        const models = parseProbedModels(json);
        if (models === null) {
          throw new HostError(
            ERR.REJECTED,
            `接口 ${url} 返回的 JSON 中未找到模型列表字段（data / models），请手动添加模型。`,
          );
        }
        return { endpoint: url, models };
      }

      lastStatus = res.status;
      lastDetail = extractUpstreamErrorMessage(bodyText);
      // 仅在 404/405 且还有备选路径（例如补 /v1/models）时尝试下一个 URL；鉴权/限流/5xx 直接报错
      if ((res.status === 404 || res.status === 405) && i + 1 < plan.urls.length) {
        continue;
      }
      throw new HostError(ERR.REJECTED, formatHttpProbeError(res.status, lastDetail));
    }

    throw new HostError(ERR.REJECTED, formatHttpProbeError(lastStatus ?? 404, lastDetail || lastUrl));
  });
}
