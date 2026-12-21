import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const cjs = require("./index.cjs");

export const { BmoAnalyzer, DECOMPOUND_MAP, TYPO_FLAGS } = cjs;
export default cjs;
