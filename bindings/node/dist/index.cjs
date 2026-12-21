"use strict";

const fs = require("node:fs");
const path = require("node:path");

const EXPECTED_ABI_VERSION = 1;
const FLAG_EXACT_OFFSET = 1;
const FLAG_TYPO_CORRECTED = 2;

const DECOMPOUND_MAP = Object.freeze({
  none: 0,
  mixed: 1,
  discard: 2,
});

const TYPO_FLAGS = Object.freeze({
  none: 0,
  basic: 1,
  colloquial: 1 | 2,
  continual: 4,
  lengthening: 8,
  full: 1 | 2 | 4 | 8,
});

const TYPO_FLAG_BITS = Object.freeze({
  basic: 1,
  colloquial: 2,
  continual: 4,
  lengthening: 8,
  full: 15,
  none: 0,
});

const PLATFORM_PACKAGES = Object.freeze({
  "darwin-arm64": "bmo-ko-darwin-arm64",
  "linux-x64": "bmo-ko-linux-x64",
  "linux-arm64": "bmo-ko-linux-arm64",
  "win32-x64": "bmo-ko-win32-x64",
});

let cachedAddon = null;
let cachedPosNames = null;

function loadAddon(explicitPath) {
  if (explicitPath) {
    const addon = require(path.resolve(explicitPath));
    verifyAddon(addon);
    return addon;
  }
  if (cachedAddon) return cachedAddon;

  const envPath = process.env.BMO_NAPI_PATH;
  if (envPath) {
    const addon = require(path.resolve(envPath));
    verifyAddon(addon);
    cachedAddon = addon;
    return addon;
  }

  const key = `${process.platform}-${process.arch}`;
  const pkgName = PLATFORM_PACKAGES[key];
  if (pkgName) {
    try {
      const addon = require(pkgName);
      verifyAddon(addon);
      cachedAddon = addon;
      return addon;
    } catch (err) {
      if (err && err.code !== "MODULE_NOT_FOUND") {
        throw err;
      }
    }
  }

  throw new Error(
    `BMO-ko native addon not found for ${key}. ` +
      (pkgName
        ? `Install optional dependency '${pkgName}' or set BMO_NAPI_PATH.`
        : `Unsupported platform '${key}'. Set BMO_NAPI_PATH to a custom build.`)
  );
}

function verifyAddon(addon) {
  if (!addon || typeof addon.abiVersion !== "function") {
    throw new Error("Invalid BMO-ko native addon module");
  }
  const ver = addon.abiVersion();
  if (ver !== EXPECTED_ABI_VERSION) {
    throw new Error(`Unsupported BMO-ko ABI version: ${ver} (expected ${EXPECTED_ABI_VERSION})`);
  }
}

function getPosNames(addon) {
  if (!cachedPosNames) {
    cachedPosNames = addon.posNames();
  }
  return cachedPosNames;
}

function resolveModelDir(explicitDir) {
  if (explicitDir) return path.resolve(explicitDir);
  if (process.env.BMO_MODEL_DIR) return path.resolve(process.env.BMO_MODEL_DIR);

  try {
    const modelsPkg = require("bmo-ko-models");
    if (modelsPkg && typeof modelsPkg.modelDir === "string") {
      return modelsPkg.modelDir;
    }
  } catch (err) {
    if (err && err.code !== "MODULE_NOT_FOUND") {
      throw err;
    }
  }

  const localModels = path.resolve("models");
  if (
    fs.existsSync(path.join(localModels, "bmo_lex.bin")) &&
    fs.existsSync(path.join(localModels, "bmo_model.bin"))
  ) {
    return localModels;
  }

  throw new Error(
    "BMO-ko model files (bmo_lex.bin, bmo_model.bin) not found. " +
      "Install 'bmo-ko-models', pass { modelDir }, or set BMO_MODEL_DIR."
  );
}

function parseDecompound(mode) {
  if (mode === undefined || mode === null) return 0;
  if (typeof mode === "number") {
    if (mode === 0 || mode === 1 || mode === 2) return mode;
    throw new RangeError(`Invalid decompound mode: ${mode}`);
  }
  const code = DECOMPOUND_MAP[String(mode).toLowerCase()];
  if (code === undefined) {
    throw new RangeError(`Invalid decompound mode: '${mode}' (expected 'none' | 'mixed' | 'discard')`);
  }
  return code;
}

function parseTypoMask(typo) {
  if (typo === undefined || typo === null) return 0;
  if (typeof typo === "number") {
    if (!Number.isInteger(typo) || typo < 0 || typo > 15) {
      throw new RangeError(`Invalid typo bitmask: ${typo}`);
    }
    return typo;
  }
  const raw = String(typo).trim().toLowerCase();
  if (!raw || raw === "none") return 0;
  if (Object.prototype.hasOwnProperty.call(TYPO_FLAGS, raw)) {
    return TYPO_FLAGS[raw];
  }
  let mask = 0;
  for (const part of raw.split(",")) {
    const p = part.trim();
    if (!p) continue;
    if (!Object.prototype.hasOwnProperty.call(TYPO_FLAG_BITS, p)) {
      throw new RangeError(`Unknown typo flag: '${p}'`);
    }
    mask |= TYPO_FLAG_BITS[p];
  }
  return mask;
}

function decodePacket(buf, posNames) {
  const count = buf.readUInt32LE(0);
  if (count === 0) return [];
  const out = new Array(count);
  let off = 4;
  for (let i = 0; i < count; i++) {
    const formLen = buf.readUInt32LE(off);
    const byteStart = buf.readUInt32LE(off + 4);
    const byteEnd = buf.readUInt32LE(off + 8);
    const positionIncrement = buf.readUInt16LE(off + 12);
    const positionLength = buf.readUInt16LE(off + 14);
    const posId = buf[off + 16];
    const flags = buf[off + 17];
    off += 20;
    const form = buf.toString("utf8", off, off + formLen);
    off += formLen;
    out[i] = {
      form,
      pos: posId < posNames.length ? posNames[posId] : "UNK",
      byteStart,
      byteEnd,
      positionIncrement,
      positionLength,
      exactOffset: (flags & FLAG_EXACT_OFFSET) !== 0,
      typoCorrected: (flags & FLAG_TYPO_CORRECTED) !== 0,
    };
  }
  return out;
}

class BmoAnalyzer {
  constructor(addon, handle) {
    this._addon = addon;
    this._handle = handle;
    this._posNames = getPosNames(addon);
    this._closed = false;
  }

  static open(options = {}) {
    const addon = loadAddon(options.addonPath);
    const modelDir = resolveModelDir(options.modelDir);
    const lexPath = path.join(modelDir, "bmo_lex.bin");
    const modPath = path.join(modelDir, "bmo_model.bin");

    let userDictBuf = null;
    if (options.userDictTsv !== undefined && options.userDictTsv !== null) {
      userDictBuf = options.userDictTsv;
    } else if (options.userDictPath) {
      userDictBuf = fs.readFileSync(path.resolve(options.userDictPath));
    }

    const handle = addon.openAnalyzer(lexPath, modPath, userDictBuf);
    return new BmoAnalyzer(addon, handle);
  }

  analyze(text, options = {}) {
    if (this._closed) {
      throw new Error("BmoAnalyzer is already closed");
    }
    if (typeof text !== "string" && !Buffer.isBuffer(text)) {
      throw new TypeError("text must be a string or Buffer");
    }
    if (text.length === 0) return [];
    const decompound = parseDecompound(options.decompound);
    const typoMask = parseTypoMask(options.typo);
    const pkt = this._addon.analyzePacket(this._handle, text, decompound, typoMask);
    return decodePacket(pkt, this._posNames);
  }

  analyzeBatch(texts, options = {}) {
    if (this._closed) {
      throw new Error("BmoAnalyzer is already closed");
    }
    const decompound = parseDecompound(options.decompound);
    const typoMask = parseTypoMask(options.typo);
    const out = [];
    for (const text of texts) {
      if (typeof text !== "string" && !Buffer.isBuffer(text)) {
        throw new TypeError("Each item in texts must be a string or Buffer");
      }
      if (text.length === 0) {
        out.push([]);
      } else {
        const pkt = this._addon.analyzePacket(this._handle, text, decompound, typoMask);
        out.push(decodePacket(pkt, this._posNames));
      }
    }
    return out;
  }

  close() {
    if (this._closed) return;
    this._closed = true;
    this._addon.closeAnalyzer(this._handle);
    this._handle = null;
  }

  get closed() {
    return this._closed;
  }
}

if (typeof Symbol !== "undefined" && typeof Symbol.dispose === "symbol") {
  BmoAnalyzer.prototype[Symbol.dispose] = BmoAnalyzer.prototype.close;
}

module.exports = {
  BmoAnalyzer,
  DECOMPOUND_MAP,
  TYPO_FLAGS,
};
