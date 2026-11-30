/**
 * 通用第三方 TypeScript 扩展加载加速器（零副作用、自动兜底）。
 *
 * 为什么需要：
 *  Pi 打包模式下（`dist/bundle/index.js`）通过 `jiti` 以 `tryNative: false, moduleCache: false`
 *  加载外部扩展。现代 TypeScript ESM 扩展按规范写 `import "./foo.js"`（实际磁盘为 `./foo.ts`）
 *  或无后缀 `import "./foo"`；`jiti` 虽缓存编译产物（fsCache），但完全不缓存路径解析——每次冷启动
 *  遇到每条相对导入都要依次盲试 20+ 种后缀 × 2 轮（`["node","import"]` 与 `["node","require"]`）
 *  并抛 `ERR_MODULE_NOT_FOUND`，一个 40 文件的 TS 扩展单次热启动就会触发近 2 万次 `statSync`。
 *  在 Android proot / proroot / tawcroot 沙箱下，每次 `stat` 都要经过系统调用翻译，把启动拖慢 5-20 倍。
 *
 * 做法（仅用 `jiti` 公开参数，不改 Pi SDK、不碰 `jiti` 内部混淆符号）：
 *  1. 零冷启动开销：仅挂 `Module._load` 拦截 `"jiti"`，未装外部扩展时绝不加载 `jiti` 或 `babel.cjs`；
 *  2. 懒加载 Babel：仅在 fsCache 未命中时才按需加载 `jiti/dist/babel.cjs`（1.5MB），热启动零 Babel 开销；
 *  3. 编译期直达改写：对 `.ts/.tsx/.mts/.cts` 经 Babel 生成的 `jitiImport("./...")` 相对导入，
 *     仅当 `.js` 不存在且对应 `.ts` 真实存在时直接写入真实 `.ts` 路径（同样支持无后缀相对路径，
 *     自动避开含 `package.json` 的子目录）；
 *  4. 自愈兜底：若未来扩展文件改名（如 `.ts` 换成 `.js` 而未改动引用方）导致缓存命中后报
 *     `MODULE_NOT_FOUND` / `ENOENT`，自动用原版 `jiti` + `rebuildFsCache: true` 重试一次，
 *     保证任何扩展都不会因缓存改写而加载失败。
 */
import { existsSync, statSync } from "node:fs";
import Module, { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { dirname, extname, join, resolve } from "node:path";

const PATCHED = Symbol.for("pi.android.jitiAccel.patched");
const CACHE_DIR_NAME = "pi-jiti-cache-v1";
const TS_FILE_RE = /\.[cm]?tsx?$/i;
const JITI_IMPORT_RE = /\bjitiImport\((["'])(\.\.?\/[^"'\n\r]+)\1\)/g;

const JS_TO_TS_EXTS = {
  ".js": [".ts", ".tsx"],
  ".mjs": [".mts"],
  ".cjs": [".cts"],
  ".jsx": [".tsx"],
};
const EXTENSIONLESS_JS_EXTS = [".js", ".mjs", ".cjs", ".json", ".node"];
const EXTENSIONLESS_TS_EXTS = [".ts", ".tsx", ".mts", ".cts"];

let installed = false;

function isFalsyEnv(value) {
  if (value === undefined) return false;
  const v = String(value).trim().toLowerCase();
  return v === "0" || v === "false" || v === "off" || v === "no";
}

function isRegularFile(filePath) {
  try {
    return statSync(filePath).isFile();
  } catch {
    return false;
  }
}

function isDirectory(dirPath) {
  try {
    return statSync(dirPath).isDirectory();
  } catch {
    return false;
  }
}

function resolveTsTarget(dir, specifier) {
  if (!specifier || specifier.includes("?") || specifier.includes("#")) return null;
  const abs = resolve(dir, specifier);
  const ext = extname(specifier).toLowerCase();

  // 1. NodeNext ESM TS convention: "./foo.js" -> "./foo.ts" (only when .js is absent and .ts exists)
  const mappedTsExts = JS_TO_TS_EXTS[ext];
  if (mappedTsExts) {
    if (isRegularFile(abs)) return null;
    const baseSpec = specifier.slice(0, -ext.length);
    const baseAbs = abs.slice(0, -ext.length);
    for (const tsExt of mappedTsExts) {
      if (isRegularFile(baseAbs + tsExt)) return baseSpec + tsExt;
    }
    return null;
  }

  // 2. Extensionless relative import: "./foo" -> "./foo.ts" or "./foo/index.ts"
  if (ext === "") {
    if (isRegularFile(abs)) return null;
    for (const jsExt of EXTENSIONLESS_JS_EXTS) {
      if (isRegularFile(abs + jsExt)) return null;
    }
    for (const tsExt of EXTENSIONLESS_TS_EXTS) {
      if (isRegularFile(abs + tsExt)) return specifier + tsExt;
    }
    if (isDirectory(abs)) {
      // Never bypass sub-package package.json ("main" / "exports") resolution.
      if (existsSync(join(abs, "package.json"))) return null;
      for (const jsExt of EXTENSIONLESS_JS_EXTS) {
        if (isRegularFile(join(abs, `index${jsExt}`))) return null;
      }
      const trimmed = specifier.endsWith("/") ? specifier.slice(0, -1) : specifier;
      for (const tsExt of EXTENSIONLESS_TS_EXTS) {
        if (isRegularFile(join(abs, `index${tsExt}`))) return `${trimmed}/index${tsExt}`;
      }
    }
  }

  return null;
}

/**
 * 仅改写 jiti Babel 输出的 `jitiImport("./...")` 相对导入，不碰用户字符串/注释/require/node_modules。
 */
export function rewriteRelativeTsImports(code, filename) {
  if (typeof code !== "string" || !filename || !TS_FILE_RE.test(filename)) return code;
  if (!code.includes("jitiImport(")) return code;
  const dir = dirname(filename);
  const memo = new Map();
  return code.replace(JITI_IMPORT_RE, (match, quote, specifier) => {
    let replacement = memo.get(specifier);
    if (replacement === undefined) {
      replacement = resolveTsTarget(dir, specifier);
      memo.set(specifier, replacement);
    }
    return replacement ? `jitiImport(${quote}${replacement}${quote})` : match;
  });
}

function isStaleCacheResolutionError(err) {
  if (!err || typeof err !== "object") return false;
  const code = String(err.code ?? "");
  if (code === "ERR_MODULE_NOT_FOUND" || code === "MODULE_NOT_FOUND" || code === "ENOENT") return true;
  const msg = String(err.message ?? "");
  return msg.includes("Cannot find module") || msg.includes("ENOENT");
}

function resolveJitiBabelPath(request, parent) {
  try {
    const entry = Module._resolveFilename(request, parent, false);
    const candidates = [
      resolve(dirname(entry), "../dist/babel.cjs"),
      resolve(dirname(entry), "dist/babel.cjs"),
    ];
    for (const candidate of candidates) {
      if (isRegularFile(candidate)) return candidate;
    }
    try {
      const req = createRequire(entry);
      const viaPkg = req.resolve("jiti/dist/babel.cjs");
      if (isRegularFile(viaPkg)) return viaPkg;
    } catch {
      // ignore
    }
  } catch {
    // ignore
  }
  return null;
}

function wrapJitiExports(jitiExports, babelPath) {
  const origCreate = jitiExports.createJiti;
  let babelTransform = null;
  const loadBabel = () => {
    if (!babelTransform) {
      const req = createRequire(import.meta.url);
      babelTransform = req(babelPath);
    }
    return babelTransform;
  };

  jitiExports.createJiti = function acceleratedCreateJiti(id, opts = {}) {
    // Respect callers supplying their own custom transform.
    if (opts && typeof opts.transform === "function") {
      return origCreate.call(this, id, opts);
    }

    const fsCacheDisabled =
      opts?.fsCache === false ||
      opts?.cache === false ||
      isFalsyEnv(process.env.JITI_FS_CACHE) ||
      isFalsyEnv(process.env.JITI_CACHE);

    const cacheDir = fsCacheDisabled
      ? false
      : typeof opts?.fsCache === "string"
        ? opts.fsCache
        : typeof opts?.cache === "string"
          ? opts.cache
          : join(tmpdir(), CACHE_DIR_NAME);

    const accelOpts = {
      ...opts,
      ...(cacheDir !== false ? { fsCache: cacheDir } : {}),
      transform(tOpts) {
        const out = loadBabel()(tOpts);
        if (out && typeof out.code === "string" && tOpts?.filename) {
          return { ...out, code: rewriteRelativeTsImports(out.code, tOpts.filename) };
        }
        return out;
      },
    };

    const instance = origCreate.call(this, id, accelOpts);
    if (instance && typeof instance.import === "function") {
      const origImport = instance.import.bind(instance);
      instance.import = async function selfHealingImport(target, importOpts) {
        try {
          return await origImport(target, importOpts);
        } catch (error) {
          if (!isStaleCacheResolutionError(error)) throw error;
          // Self-heal stale rewritten cache entries (e.g., extension updated `.ts` -> `.js`
          // without modifying importer bytes) by retrying once with stock jiti + rebuildFsCache.
          const fallbackOpts = {
            ...opts,
            ...(cacheDir !== false ? { fsCache: cacheDir } : {}),
            rebuildFsCache: true,
          };
          const fallback = origCreate.call(jitiExports, id, fallbackOpts);
          return await fallback.import(target, importOpts);
        }
      };
    }
    return instance;
  };

  Object.defineProperty(jitiExports, PATCHED, { value: true, enumerable: false });
}

export function installJitiAccelerator() {
  if (installed) return;
  if (process.env.PI_HOST_NO_JITI_ACCEL === "1") return;
  installed = true;

  const origLoad = Module._load;
  Module._load = function piAcceleratedModuleLoad(request, parent, isMain) {
    const loaded = origLoad.apply(this, arguments);
    if (
      (request === "jiti" || request === "jiti/static") &&
      loaded &&
      (typeof loaded === "object" || typeof loaded === "function") &&
      typeof loaded.createJiti === "function" &&
      !loaded[PATCHED]
    ) {
      const babelPath = resolveJitiBabelPath(request, parent);
      if (babelPath) {
        wrapJitiExports(loaded, babelPath);
      }
    }
    return loaded;
  };
}
