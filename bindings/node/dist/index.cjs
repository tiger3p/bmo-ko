"use strict";

const fs = require("node:fs");
const path = require("node:path");
const { types } = require("node:util");

const EXPECTED_ABI_VERSION = 1;
const FLAG_EXACT_OFFSET = 1;
const FLAG_TYPO_CORRECTED = 2;
const STREAM_CHUNK_TARGET_BYTES = 256 * 1024;
const STREAM_CHUNK_TARGET_CHARS = 85 * 1024; // <= 255 KiB UTF-8 per chunk without full-string Buffer copy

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
  const key = String(mode).toLowerCase();
  if (!Object.prototype.hasOwnProperty.call(DECOMPOUND_MAP, key)) {
    throw new RangeError(`Invalid decompound mode: '${mode}' (expected 'none' | 'mixed' | 'discard')`);
  }
  return DECOMPOUND_MAP[key];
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

function decodeTokensFrom(buf, startOff, count, byteOffsetBase, posNames) {
  const out = new Array(count);
  let off = startOff;
  const nPos = posNames.length;
  for (let i = 0; i < count; i++) {
    const formLen = (buf[off] | (buf[off + 1] << 8) | (buf[off + 2] << 16) | (buf[off + 3] << 24)) >>> 0;
    const byteStart =
      ((buf[off + 4] | (buf[off + 5] << 8) | (buf[off + 6] << 16) | (buf[off + 7] << 24)) >>> 0) + byteOffsetBase;
    const byteEnd =
      ((buf[off + 8] | (buf[off + 9] << 8) | (buf[off + 10] << 16) | (buf[off + 11] << 24)) >>> 0) + byteOffsetBase;
    const positionIncrement = buf[off + 12] | (buf[off + 13] << 8);
    const positionLength = buf[off + 14] | (buf[off + 15] << 8);
    const posId = buf[off + 16];
    const flags = buf[off + 17];
    off += 20;
    const form = buf.toString("utf8", off, off + formLen);
    off += formLen;
    out[i] = {
      form,
      pos: posId < nPos ? posNames[posId] : "UNK",
      byteStart,
      byteEnd,
      positionIncrement,
      positionLength,
      exactOffset: (flags & FLAG_EXACT_OFFSET) !== 0,
      typoCorrected: (flags & FLAG_TYPO_CORRECTED) !== 0,
    };
  }
  return { tokens: out, nextOff: off };
}

function decodePacket(buf, posNames) {
  const count = (buf[0] | (buf[1] << 8) | (buf[2] << 16) | (buf[3] << 24)) >>> 0;
  if (count === 0) return [];
  return decodeTokensFrom(buf, 4, count, 0, posNames).tokens;
}

function decodeBatchPacket(buf, posNames) {
  const docCount = (buf[0] | (buf[1] << 8) | (buf[2] << 16) | (buf[3] << 24)) >>> 0;
  const results = new Array(docCount);
  let off = 4;
  for (let d = 0; d < docCount; d++) {
    const tokCount = (buf[off] | (buf[off + 1] << 8) | (buf[off + 2] << 16) | (buf[off + 3] << 24)) >>> 0;
    off += 4;
    if (tokCount === 0) {
      results[d] = [];
    } else {
      const dec = decodeTokensFrom(buf, off, tokCount, 0, posNames);
      results[d] = dec.tokens;
      off = dec.nextOff;
    }
  }
  return results;
}

function visitPacket(buf, byteOffsetBase, posNames, visitor) {
  const count = (buf[0] | (buf[1] << 8) | (buf[2] << 16) | (buf[3] << 24)) >>> 0;
  let off = 4;
  const nPos = posNames.length;
  for (let i = 0; i < count; i++) {
    const formLen = (buf[off] | (buf[off + 1] << 8) | (buf[off + 2] << 16) | (buf[off + 3] << 24)) >>> 0;
    const byteStart =
      ((buf[off + 4] | (buf[off + 5] << 8) | (buf[off + 6] << 16) | (buf[off + 7] << 24)) >>> 0) + byteOffsetBase;
    const byteEnd =
      ((buf[off + 8] | (buf[off + 9] << 8) | (buf[off + 10] << 16) | (buf[off + 11] << 24)) >>> 0) + byteOffsetBase;
    const positionIncrement = buf[off + 12] | (buf[off + 13] << 8);
    const positionLength = buf[off + 14] | (buf[off + 15] << 8);
    const posId = buf[off + 16];
    const flags = buf[off + 17];
    off += 20;
    const form = buf.toString("utf8", off, off + formLen);
    off += formLen;
    visitor({
      form,
      pos: posId < nPos ? posNames[posId] : "UNK",
      byteStart,
      byteEnd,
      positionIncrement,
      positionLength,
      exactOffset: (flags & FLAG_EXACT_OFFSET) !== 0,
      typoCorrected: (flags & FLAG_TYPO_CORRECTED) !== 0,
    });
  }
}

function findStreamChunkEnd(buf, start, total) {
  if (total - start <= STREAM_CHUNK_TARGET_BYTES) return total;
  const limit = Math.min(total, start + STREAM_CHUNK_TARGET_BYTES);
  for (let i = limit - 1; i >= start; i--) {
    if (buf[i] === 0x0a) return i + 1;
  }
  for (let i = limit - 1; i >= start; i--) {
    const b = buf[i];
    if (b === 0x20 || b === 0x09 || b === 0x0d) return i + 1;
  }
  let end = limit;
  while (end > start && (buf[end] & 0xc0) === 0x80) end--;
  return end > start ? end : limit;
}

function findStreamCharChunkEnd(str, start, total) {
  if (total - start <= STREAM_CHUNK_TARGET_CHARS) return total;
  const limit = Math.min(total, start + STREAM_CHUNK_TARGET_CHARS);
  for (let i = limit - 1; i >= start; i--) {
    if (str.charCodeAt(i) === 0x0a) return i + 1;
  }
  for (let i = limit - 1; i >= start; i--) {
    const c = str.charCodeAt(i);
    if (c === 0x20 || c === 0x09 || c === 0x0d) return i + 1;
  }
  let end = limit;
  if (end > start + 1) {
    const last = str.charCodeAt(end - 1);
    if (last >= 0xd800 && last <= 0xdbff) end--;
  }
  return end;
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
    const opts = options || {};
    const decompound = parseDecompound(opts.decompound);
    const typoMask = parseTypoMask(opts.typo);
    if (this._closed) {
      throw new Error("BmoAnalyzer is already closed");
    }
    const pkt = this._addon.analyzePacket(this._handle, text, decompound, typoMask);
    return decodePacket(pkt, this._posNames);
  }

  analyzeBatch(texts, options = {}) {
    if (this._closed) {
      throw new Error("BmoAnalyzer is already closed");
    }
    if (!texts || typeof texts[Symbol.iterator] !== "function") {
      throw new TypeError("texts must be an iterable of strings or Buffers");
    }
    const opts = options || {};
    const decompound = parseDecompound(opts.decompound);
    const typoMask = parseTypoMask(opts.typo);
    const arr = Array.isArray(texts) && !types.isProxy(texts) ? texts : Array.from(texts);
    if (this._closed) {
      throw new Error("BmoAnalyzer is already closed");
    }
    if (arr.length === 0) return [];
    const pkt = this._addon.analyzeBatchPacket(this._handle, arr, decompound, typoMask);
    return decodeBatchPacket(pkt, this._posNames);
  }

  async analyzeAsync(text, options = {}) {
    if (this._closed) {
      throw new Error("BmoAnalyzer is already closed");
    }
    if (typeof text !== "string" && !Buffer.isBuffer(text)) {
      throw new TypeError("text must be a string or Buffer");
    }
    if (text.length === 0) return [];
    const opts = options || {};
    const decompound = parseDecompound(opts.decompound);
    const typoMask = parseTypoMask(opts.typo);
    if (this._closed) {
      throw new Error("BmoAnalyzer is already closed");
    }
    const pkt = await this._addon.analyzeAsyncPacket(this._handle, text, decompound, typoMask);
    return decodePacket(pkt, this._posNames);
  }

  analyzeStreaming(text, options, visitor) {
    if (typeof options === "function") {
      visitor = options;
      options = {};
    }
    if (this._closed) {
      throw new Error("BmoAnalyzer is already closed");
    }
    if (typeof visitor !== "function") {
      throw new TypeError("visitor must be a function");
    }
    if (typeof text !== "string" && !Buffer.isBuffer(text)) {
      throw new TypeError("text must be a string or Buffer");
    }
    if (text.length === 0) return;
    const opts = options || {};
    const decompound = parseDecompound(opts.decompound);
    const typoMask = parseTypoMask(opts.typo);
    if (Buffer.isBuffer(text)) {
      const total = text.length;
      let start = 0;
      while (start < total) {
        if (this._closed) {
          throw new Error("BmoAnalyzer is already closed");
        }
        const end = findStreamChunkEnd(text, start, total);
        const chunk = start === 0 && end === total ? text : text.subarray(start, end);
        const pkt = this._addon.analyzePacket(this._handle, chunk, decompound, typoMask);
        visitPacket(pkt, start, this._posNames, visitor);
        start = end;
      }
      return;
    }
    // Chunk JS strings directly without allocating a full-document UTF-8 Buffer copy (O(1) extra memory).
    const totalChars = text.length;
    let cStart = 0;
    let byteBase = 0;
    while (cStart < totalChars) {
      if (this._closed) {
        throw new Error("BmoAnalyzer is already closed");
      }
      const cEnd = findStreamCharChunkEnd(text, cStart, totalChars);
      const chunkStr = cStart === 0 && cEnd === totalChars ? text : text.slice(cStart, cEnd);
      const chunkBuf = Buffer.from(chunkStr, "utf8");
      const pkt = this._addon.analyzePacket(this._handle, chunkBuf, decompound, typoMask);
      visitPacket(pkt, byteBase, this._posNames, visitor);
      byteBase += chunkBuf.length;
      cStart = cEnd;
    }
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
