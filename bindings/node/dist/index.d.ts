export type DecompoundMode = "none" | "mixed" | "discard";

export type TypoPreset = "none" | "basic" | "colloquial" | "full";

export interface BmoOpenOptions {
  /** Directory containing `bmo_lex.bin` and `bmo_model.bin`. Defaults to `bmo-ko-models`. */
  modelDir?: string;
  /** Path to a UTF-8 TSV runtime user dictionary file. */
  userDictPath?: string;
  /** In-memory UTF-8 TSV user dictionary string or Buffer. */
  userDictTsv?: string | Buffer;
  /** Explicit path to `bmo_napi.node` native addon (overrides `BMO_NAPI_PATH`). */
  addonPath?: string;
}

export interface BmoAnalyzeOptions {
  /** Compound noun decompounding mode (default: `"none"`). */
  decompound?: DecompoundMode | 0 | 1 | 2;
  /** Opt-in runtime typo recovery preset, comma-separated flags, or bitmask (default: `"none"`). */
  typo?: TypoPreset | string | number;
}

export interface BmoToken {
  readonly form: string;
  readonly pos: string;
  readonly byteStart: number;
  readonly byteEnd: number;
  readonly positionIncrement: number;
  readonly positionLength: number;
  readonly exactOffset: boolean;
  readonly typoCorrected: boolean;
}

export declare const DECOMPOUND_MAP: Readonly<{
  readonly none: 0;
  readonly mixed: 1;
  readonly discard: 2;
}>;

export declare const TYPO_FLAGS: Readonly<{
  readonly none: 0;
  readonly basic: 1;
  readonly colloquial: 3;
  readonly continual: 4;
  readonly lengthening: 8;
  readonly full: 15;
}>;

/**
 * Native Korean morphological analyzer backed by zero-copy mmap and N-API.
 * Share a single instance across requests; call `close()` (or use `using`) on shutdown.
 */
export declare class BmoAnalyzer {
  static open(options?: BmoOpenOptions): BmoAnalyzer;
  analyze(text: string | Buffer, options?: BmoAnalyzeOptions): BmoToken[];
  /** Single N-API round-trip batch analysis over an array or iterable of strings/Buffers. */
  analyzeBatch(texts: Iterable<string | Buffer>, options?: BmoAnalyzeOptions): BmoToken[][];
  /** Non-blocking async analysis executed on the libuv worker thread pool (0 ms event-loop stall). */
  analyzeAsync(text: string | Buffer, options?: BmoAnalyzeOptions): Promise<BmoToken[]>;
  /** O(1)-memory streaming analysis over large documents in newline-aligned 256 KiB chunks. */
  analyzeStreaming(text: string | Buffer, visitor: (token: BmoToken) => void): void;
  analyzeStreaming(text: string | Buffer, options: BmoAnalyzeOptions, visitor: (token: BmoToken) => void): void;
  close(): void;
  readonly closed: boolean;
  [Symbol.dispose](): void;
}
