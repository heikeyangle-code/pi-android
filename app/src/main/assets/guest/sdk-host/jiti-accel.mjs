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
 * 做法（仅用 `jiti` 公开参数，同时覆盖 CJS `require("jiti")` 与 ESM `import "jiti"`，不改 Pi SDK）：
 *  1. 零冷启动开销：仅在 `Module._extensions[".js"]` 首次加载 `jiti/dist/jiti.cjs` 时挂接包装器，
 *     未装外部扩展时绝不加载 `jiti` 或 `babel.cjs`，也不会对已缓存模块增加任何每次 require 开销；
 *  2. 复用 `jiti` 自身懒加载的 `opts.transform`：热启动命中缓存时完全不加载 1.5MB 的 `babel.cjs`；
 *  3. 编译期直达改写：对 `.ts/.tsx/.mts/.cts` 经 Babel 生成的 `jitiImport("./...")` 相对导入，
 *     仅当 `.js` 不存在且对应 `.ts` 真实存在时直接写入真实 `.ts` 路径（同样支持无后缀相对路径，
 *     自动避开含 `package.json` 的子目录）；
 *  4. 自愈兜底：若扩展文件改名（如 `.ts` 换成 `.js` 而未改动引用方）或缓存文件意外写残（`SyntaxError`）
 *     导致加载失败，自动用原版 `jiti` + `rebuildFsCache: true` 重试一次，保证只要原版 Pi 能加载的扩展都 100% 加载成功。
 */
import { existsSync, statSync } from "node:fs";
import Module from "node:module";
import { tmpdir } from "node:os";
import { dirname, extname, join, resolve } from "node:path";

const PATCHED = Symbol.for("pi.android.jitiAccel.patched");
const CACHE_DIR_NAME = "pi-jiti-cache-v1";
const TS_FILE_RE = /\.[cm]?tsx?$/i;
const JITI_IMPORT_RE = /\bjitiImport\((["'])(\.\.?\/[^"'\n\r]+)\1\)/g;
const JITI_CORE_RE = /(?:^|[/\\])jiti[/\\]dist[/\\]jiti\.cjs$/i;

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

function isRecoverableCacheError(err) {
  if (!err || typeof err !== "object") return false;
  if (err instanceof SyntaxError || err.name === "SyntaxError") return true;
  const code = String(err.code ?? "");
  if (
    code === "ERR_MODULE_NOT_FOUND" ||
    code === "MODULE_NOT_FOUND" ||
    code === "ENOENT" ||
    code === "ERR_REQUIRE_ESM" ||
    code === "ERR_IMPORT_ATTRIBUTE_MISSING"
  ) {
    return true;
  }
  const msg = String(err.message ?? "");
  return msg.includes("Cannot find module") || msg.includes("ENOENT");
}

function wrapCoreCreateJiti(origCreate) {
  function acceleratedCreateJiti(id, opts = {}, internals, isNested) {
    // Only wrap top-level jiti creation calls (not recursive child createJiti inside jiti itself).
    if (isNested || !opts || typeof opts.transform !== "function") {
      return origCreate.apply(this, arguments);
    }

    const origTransform = opts.transform;
    const fsCacheDisabled =
      opts.fsCache === false ||
      opts.cache === false ||
      isFalsyEnv(process.env.JITI_FS_CACHE) ||
      isFalsyEnv(process.env.JITI_CACHE);

    const cacheDir = fsCacheDisabled
      ? false
      : typeof opts.fsCache === "string"
        ? opts.fsCache
        : typeof opts.cache === "string"
          ? opts.cache
          : join(tmpdir(), CACHE_DIR_NAME);

    const accelOpts = {
      ...opts,
      ...(cacheDir !== false ? { fsCache: cacheDir } : {}),
      transform(tOpts) {
        const out = origTransform(tOpts);
        if (out && typeof out.code === "string" && tOpts?.filename) {
          return { ...out, code: rewriteRelativeTsImports(out.code, tOpts.filename) };
        }
        return out;
      },
    };

    const instance = origCreate.call(this, id, accelOpts, internals, isNested);
    if (instance && typeof instance.import === "function") {
      const origImport = instance.import.bind(instance);
      instance.import = async function selfHealingImport(target, importOpts) {
        try {
          return await origImport(target, importOpts);
        } catch (error) {
          if (!isRecoverableCacheError(error)) throw error;
          // Self-heal stale rewritten cache entries or truncated cache files
          // by retrying once with stock transform + rebuildFsCache.
          const fallbackOpts = {
            ...opts,
            ...(cacheDir !== false ? { fsCache: cacheDir } : {}),
            rebuildFsCache: true,
          };
          const fallback = origCreate.call(this, id, fallbackOpts, internals, isNested);
          return await fallback.import(target, importOpts);
        }
      };
    }
    return instance;
  }

  Object.defineProperty(acceleratedCreateJiti, PATCHED, { value: true, enumerable: false });
  return acceleratedCreateJiti;
}

export function installJitiAccelerator() {
  if (installed) return;
  if (process.env.PI_HOST_NO_JITI_ACCEL === "1") return;
  installed = true;

  const origJsLoader = Module._extensions?.[".js"];
  if (typeof origJsLoader !== "function") return;

  Module._extensions[".js"] = function piAcceleratedJsExtension(mod, filename) {
    origJsLoader.call(this, mod, filename);
    if (
      typeof filename === "string" &&
      JITI_CORE_RE.test(filename) &&
      typeof mod.exports === "function" &&
      !mod.exports[PATCHED]
    ) {
      mod.exports = wrapCoreCreateJiti(mod.exports);
    }
  };
}
