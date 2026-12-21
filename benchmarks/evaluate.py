#!/usr/bin/env python3
"""Standalone evaluator (Apache-2.0) for the 5 public BMO-ko evaluation datasets.

Implements exact metric parity with the reference evaluator:
- `norm_form`: strips whitespace, lowercases ASCII, converts NFD Jamo to Compatibility Jamo
- `norm_allo`: canonicalizes Korean vowel-harmony endings (`아/여->어`, `았/였->었`, etc.)
- `to_sejong44`: normalizes POS tag variants across Korean analyzers
"""

from __future__ import annotations

import argparse
import json
import subprocess
from collections import defaultdict
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

DATA_DIR = Path(__file__).resolve().parent / "data"

ALLO_MAP = {
    "아": "어", "여": "어",
    "았": "었", "였": "었",
    "아서": "어서", "여서": "어서",
    "아야": "어야", "여야": "어야",
    "아도": "어도", "여도": "어도",
    "아라": "어라", "여라": "어라",
    "아요": "어요", "여요": "어요",
    "았었": "었었", "였었": "었었",
    "아야지": "어야지", "여야지": "어야지",
    "아야죠": "어야죠",
}

COMPAT_CHOSEONG = [
    "ㄱ", "ㄲ", "ㄴ", "ㄷ", "ㄸ", "ㄹ", "ㅁ", "ㅂ", "ㅃ", "ㅅ",
    "ㅆ", "ㅇ", "ㅈ", "ㅉ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ",
]
COMPAT_JUNGSEONG = [
    "ㅏ", "ㅐ", "ㅑ", "ㅒ", "ㅓ", "ㅔ", "ㅕ", "ㅖ", "ㅗ", "ㅘ",
    "ㅙ", "ㅚ", "ㅛ", "ㅜ", "ㅝ", "ㅞ", "ㅟ", "ㅠ", "ㅡ", "ㅢ", "ㅣ",
]
COMPAT_JONGSEONG = [
    "", "ㄱ", "ㄲ", "ㄳ", "ㄴ", "ㄵ", "ㄶ", "ㄷ", "ㄹ", "ㄺ",
    "ㄻ", "ㄼ", "ㄽ", "ㄾ", "ㄿ", "ㅀ", "ㅁ", "ㅂ", "ㅄ", "ㅅ",
    "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ",
]

WS_CPS = {0x20, 0x09, 0x0A, 0x0D, 0x0B, 0x0C, 0x00A0, 0x3000}

CONTENT_TAGS = {
    "NNG", "NNP", "NNB", "NP", "NR", "VV", "VA", "MM", "MAG", "SL", "SH", "SN", "XR",
    "NOUN", "PROPERNOUN", "VERB", "ADJECTIVE", "ADVERB", "DETERMINER", "MODIFIER",
    "ALPHA", "NUMBER", "FOREIGN", "N", "P", "M", "F",
}


def norm_form(raw: str) -> str:
    out: List[str] = []
    for ch in raw:
        cp = ord(ch)
        if cp in WS_CPS:
            continue
        if 0x1100 <= cp <= 0x1112:
            out.append(COMPAT_CHOSEONG[cp - 0x1100])
        elif 0x1161 <= cp <= 0x1175:
            out.append(COMPAT_JUNGSEONG[cp - 0x1161])
        elif 0x11A8 <= cp <= 0x11C2:
            out.append(COMPAT_JONGSEONG[cp - 0x11A7])
        elif 0x41 <= cp <= 0x5A:
            out.append(chr(cp + 32))
        else:
            out.append(ch)
    return "".join(out)


def norm_allo(normed: str) -> str:
    return ALLO_MAP.get(normed, normed)


def to_sejong44(raw: str) -> str:
    base = raw.strip()
    if "+" in base:
        base = base.split("+", 1)[0]
    if "-" in base:
        base = base.split("-", 1)[0]
    u = base.upper()
    if u in {"SSO", "SSC", "SS"}:
        return "SS"
    if u in {"SC", "SP"}:
        return "SP"
    if u in {"SO", "SW", "SY", "SB", "Z_CODA", "W_EMOJI", "W_HASHTAG", "W_MENTION"}:
        return "SW"
    if u in {"W_URL", "W_EMAIL", "W_SERIAL", "OL", "SL"}:
        return "SL"
    if u in {"EPH", "EPT", "EPP", "EP"}:
        return "EP"
    if u in {"EFN", "EFQ", "EFO", "EFA", "EFI", "EFR", "EF"}:
        return "EF"
    if u in {"ECE", "ECD", "ECS", "EC"}:
        return "EC"
    if u in {"ETD", "ETM"}:
        return "ETM"
    if u in {"JKM", "JKB"}:
        return "JKB"
    if u in {"JKI", "JKV"}:
        return "JKV"
    if u in {"MDT", "MDN", "MMA", "MMD", "MMN", "MM"}:
        return "MM"
    if u in {"OH", "SH"}:
        return "SH"
    if u in {"ON", "SN"}:
        return "SN"
    if u in {"VXV", "VXA", "VX"}:
        return "VX"
    if u in {"XPV", "XPN"}:
        return "XPN"
    if u in {"NNBC", "NNM", "NNB"}:
        return "NNB"
    if u in {"MAC", "MAJ"}:
        return "MAJ"
    if u in {"UN", "NA", "UNA", "NF"}:
        return "NNG"
    if u == "NV":
        return "VV"
    return base


def to_coarse(raw: str) -> str:
    p = to_sejong44(raw)
    u = p.upper()
    if u in {"NOUN", "PROPERNOUN", "ALPHA", "NUMBER", "FOREIGN"}:
        return "N"
    if u in {"VERB", "ADJECTIVE"}:
        return "V"
    if u in {"ADVERB", "DETERMINER", "MODIFIER", "EXCLAMATION"}:
        return "M"
    if u in {"JOSA", "CONJUNCTION"}:
        return "J"
    if u in {"EOMI", "PREEOMI"}:
        return "E"
    if u in {"SUFFIX", "VERBPREFIX"}:
        return "X"
    if u in {"PUNCTUATION", "KOREANPARTICLE", "HASHTAG", "SCREENNAME", "EMAIL", "URL"}:
        return "S"
    if u.startswith(("NN", "NP", "NR", "SL", "SH", "SN", "N", "F")):
        return "N"
    if u.startswith(("VV", "VA", "VX", "VC", "P", "V")):
        return "V"
    if u.startswith(("MM", "MA", "IC", "M", "I")):
        return "M"
    if u.startswith("J"):
        return "J"
    if u.startswith("E"):
        return "E"
    if u.startswith("X"):
        return "X"
    return "S"


def is_content(raw: str) -> bool:
    return to_sejong44(raw).upper() in CONTENT_TAGS


def canon_hard_form(raw: str, s44: str) -> str:
    nf = norm_form(raw)
    f = norm_allo(nf)
    if s44 == "JX" and f == "ㄴ":
        return "는"
    if s44 == "JKO" and f == "ㄹ":
        return "를"
    if s44 == "ETM" and f == "ㄴ":
        return "은"
    if s44 == "ETM" and f == "ㄹ":
        return "을"
    return f


def lcs_len(a: Sequence[object], b: Sequence[object]) -> int:
    if not a or not b:
        return 0
    dp = [0] * (len(b) + 1)
    for x in a:
        prev = 0
        for j, y in enumerate(b, 1):
            cur = dp[j]
            if x == y:
                dp[j] = prev + 1
            elif dp[j - 1] > dp[j]:
                dp[j] = dp[j - 1]
            prev = cur
    return dp[-1]


def f1_pct(tp: int, p_len: int, g_len: int) -> float:
    return (200.0 * tp / (p_len + g_len)) if (p_len + g_len) else 0.0


def contains_subseq(seq: Sequence[object], sub: Sequence[object]) -> bool:
    if not sub or len(sub) > len(seq):
        return False
    m = len(sub)
    sub_l = list(sub)
    for i in range(len(seq) - m + 1):
        if list(seq[i : i + m]) == sub_l:
            return True
    return False


TokRecord = Tuple[str, str, Optional[int], Optional[int]]


def run_bmo_cli(bmo_bin: str, model_dir: str, texts: Sequence[str], typo_mode: str = "none") -> List[List[TokRecord]]:
    payload = "\n".join(texts) + "\n"
    cmd = [bmo_bin, "--model-dir", model_dir, "--format", "json"]
    if typo_mode != "none":
        cmd.extend(["--typo", typo_mode])
    proc = subprocess.run(
        cmd,
        input=payload.encode("utf-8"),
        capture_output=True,
        check=True,
    )
    lines = [ln for ln in proc.stdout.decode("utf-8").splitlines() if ln.strip()]
    if len(lines) != len(texts):
        raise RuntimeError(f"Line count mismatch: sent {len(texts)}, got {len(lines)}")
    preds: List[List[TokRecord]] = []
    for ln in lines:
        arr = json.loads(ln)
        preds.append([(t["form"], t["pos"], t.get("start"), t.get("end")) for t in arr])
    return preds


def load_pred_jsonl(path: Path) -> List[List[TokRecord]]:
    out: List[List[TokRecord]] = []
    for ln in path.read_text(encoding="utf-8").splitlines():
        if not ln.strip():
            continue
        arr = json.loads(ln)
        row_toks: List[TokRecord] = []
        for x in arr:
            if isinstance(x, dict):
                row_toks.append((x["form"], x["pos"], x.get("start"), x.get("end")))
            else:
                row_toks.append((x[0], x[1], x[2] if len(x) > 2 else None, x[3] if len(x) > 3 else None))
        out.append(row_toks)
    return out


def ensure_pred_count(name: str, expected: int, preds: Sequence[List[TokRecord]], label: str = "SP") -> None:
    if len(preds) != expected:
        raise ValueError(
            f"[{name}] {label} prediction count mismatch: expected {expected} lines, got {len(preds)}"
        )


def eval_labeled_suite(name: str, rows: List[dict], preds: List[List[TokRecord]]) -> None:
    ensure_pred_count(name, len(rows), preds)
    f_tp = f_p = f_g = 0
    c_tp = c_p = c_g = 0
    cfp_tp = cfp_p = cfp_g = 0
    s44_tp = s44_p = s44_g = 0
    trap_f = 0

    for row, pred in zip(rows, preds):
        pf: List[str] = []
        pc: List[str] = []
        p_cfp: List[Tuple[str, str]] = []
        p_s44: List[Tuple[str, str]] = []
        for w, t, _, _ in pred:
            nf = norm_form(w)
            if not nf:
                continue
            af = norm_allo(nf)
            s44 = to_sejong44(t)
            pf.append(af)
            if is_content(s44):
                pc.append(af)
            p_cfp.append((af, to_coarse(s44)))
            p_s44.append((af, s44))

        gf: List[str] = []
        gc: List[str] = []
        g_cfp: List[Tuple[str, str]] = []
        g_s44: List[Tuple[str, str]] = []
        for w, t in row["morphs"]:
            nf = norm_form(w)
            if not nf:
                continue
            af = norm_allo(nf)
            s44 = to_sejong44(t)
            gf.append(af)
            if is_content(s44):
                gc.append(af)
            g_cfp.append((af, to_coarse(s44)))
            g_s44.append((af, s44))

        tf = [norm_allo(norm_form(w)) for w, _ in row.get("trap_morphs", []) if norm_form(w)]
        if tf and contains_subseq(pf, tf):
            trap_f += 1

        f_tp += lcs_len(pf, gf)
        f_p += len(pf)
        f_g += len(gf)
        c_tp += lcs_len(pc, gc)
        c_p += len(pc)
        c_g += len(gc)
        cfp_tp += lcs_len(p_cfp, g_cfp)
        cfp_p += len(p_cfp)
        cfp_g += len(g_cfp)
        s44_tp += lcs_len(p_s44, g_s44)
        s44_p += len(p_s44)
        s44_g += len(g_s44)

    print(
        f"[{name}] Form={f1_pct(f_tp, f_p, f_g):.2f}% Content={f1_pct(c_tp, c_p, c_g):.2f}% "
        f"CoarseFP={f1_pct(cfp_tp, cfp_p, cfp_g):.2f}% Sejong44={f1_pct(s44_tp, s44_p, s44_g):.2f}% "
        f"| TrapForm={trap_f}/{len(rows)} ({100.0 * trap_f / max(len(rows), 1):.1f}%)"
    )


def eval_wild(rows: List[dict], preds: List[List[TokRecord]]) -> None:
    ensure_pred_count("WILD-HELL-200", len(rows), preds)
    c_tp = c_p = c_g = 0
    tr_a_hit = tr_a_tot = tr_b_hit = tr_b_tot = 0
    for row, pred in zip(rows, preds):
        all_forms: List[str] = []
        pred_c: List[str] = []
        for w, t, _, _ in pred:
            nf = norm_form(w)
            if not nf:
                continue
            af = norm_allo(nf)
            all_forms.append(af)
            if is_content(t):
                pred_c.append(af)

        gold_c = [norm_allo(norm_form(w)) for w in row["core_content"] if norm_form(w)]
        c_tp += lcs_len(pred_c, gold_c)
        c_p += len(pred_c)
        c_g += len(gold_c)

        for tr in row.get("traps", []):
            target = [norm_allo(norm_form(w)) for w in tr["forms"] if norm_form(w)]
            hit = bool(target) and contains_subseq(all_forms, target)
            if tr.get("kind") in {"typo_restore", "coda_merge"}:
                tr_b_tot += 1
                tr_b_hit += int(hit)
            else:
                tr_a_tot += 1
                tr_a_hit += int(hit)

    tot_hit = tr_a_hit + tr_b_hit
    tot_tr = tr_a_tot + tr_b_tot
    print(
        f"[WILD-HELL-200] ContentF1={f1_pct(c_tp, c_p, c_g):.2f}% "
        f"Recall={100.0 * c_tp / max(c_g, 1):.2f}% | TrapAll={tot_hit}/{tot_tr} "
        f"({100.0 * tot_hit / max(tot_tr, 1):.1f}%) "
        f"[A={100.0 * tr_a_hit / max(tr_a_tot, 1):.1f}%, B={100.0 * tr_b_hit / max(tr_b_tot, 1):.1f}%]"
    )


def eval_coda(rows: List[dict], preds: List[List[TokRecord]]) -> None:
    ensure_pred_count("CODA-GEN-120", len(rows), preds)
    neg_tot = neg_false_split = neg_ok = 0
    bnd_tot = bnd_ok = 0
    pos_lex_tot = pos_lex_ok = pos_oov_tot = pos_oov_ok = 0

    for row, pred in zip(rows, preds):
        text_b = row["text"].encode("utf-8")
        surf_b = row["target_surface"].encode("utf-8")
        bs = text_b.find(surf_b)
        if bs < 0:
            continue
        be = bs + len(surf_b)
        target_toks = [
            (w, to_sejong44(t))
            for w, t, st, en in pred
            if st is not None and en is not None and en > bs and st < be
        ]
        norm_toks = [(canon_hard_form(w, t), t) for w, t in target_toks]
        did_coda_split = len(norm_toks) >= 2 and (
            (norm_toks[-1][1] == "JX" and norm_toks[-1][0] == "는")
            or (norm_toks[-1][1] == "JKO" and norm_toks[-1][0] == "를")
        )
        exact_forms = ([w for w, _ in target_toks] == row["expected_forms"]) or (
            [w for w, _ in norm_toks] == [norm_form(x) for x in row["expected_forms"]]
        )
        surf_preserved = (not did_coda_split) and ("".join(w for w, _ in target_toks) == row["target_surface"])

        track = row["track"]
        is_bnd = track == "boundary"
        if row["expected_split"]:
            passed = did_coda_split and exact_forms
            if "lex" in track:
                pos_lex_tot += 1
                pos_lex_ok += int(passed)
            else:
                pos_oov_tot += 1
                pos_oov_ok += int(passed)
        elif is_bnd:
            passed = (not did_coda_split) and exact_forms
            bnd_tot += 1
            bnd_ok += int(passed)
            neg_false_split += int(did_coda_split)
        else:
            passed = surf_preserved
            neg_tot += 1
            neg_ok += int(passed)
            neg_false_split += int(did_coda_split)

    neg_all = neg_tot + bnd_tot
    print(
        f"[CODA-GEN-120] NegFalseSplit={neg_false_split}/{neg_all} ({100.0 * neg_false_split / max(neg_all, 1):.2f}%) "
        f"| NegPreserve={neg_ok}/{neg_tot} ({100.0 * neg_ok / max(neg_tot, 1):.1f}%) "
        f"| Boundary={bnd_ok}/{bnd_tot} ({100.0 * bnd_ok / max(bnd_tot, 1):.1f}%) "
        f"| PosLex={pos_lex_ok}/{pos_lex_tot} ({100.0 * pos_lex_ok / max(pos_lex_tot, 1):.1f}%) "
        f"| PosOOV={pos_oov_ok}/{pos_oov_tot} ({100.0 * pos_oov_ok / max(pos_oov_tot, 1):.1f}%)"
    )


def eval_ko_hard(
    rows: List[dict],
    sp_preds: List[List[TokRecord]],
    ns_preds: Optional[List[List[TokRecord]]],
) -> None:
    ensure_pred_count("KO-HARD-3000", len(rows), sp_preds, "SP")
    if ns_preds is not None:
        ensure_pred_count("KO-HARD-3000", len(rows), ns_preds, "NS")
    hit_f = hit_c = hit_s = alt_hit = ns_hit_s = 0
    pairs: Dict[str, List[int]] = defaultdict(lambda: [1, 1, 0])
    for idx, (row, sp) in enumerate(zip(rows, sp_preds)):
        pf: List[str] = []
        pc: List[Tuple[str, str]] = []
        ps: List[Tuple[str, str]] = []
        for w, t, _, _ in sp:
            s44 = to_sejong44(t)
            cf = canon_hard_form(w, s44)
            if not cf:
                continue
            pf.append(cf)
            pc.append((cf, to_coarse(s44)))
            ps.append((cf, s44))

        tf = [canon_hard_form(w, to_sejong44(t)) for w, t in row["trap_morphs"]]
        tc = [(canon_hard_form(w, to_sejong44(t)), to_coarse(to_sejong44(t))) for w, t in row["trap_morphs"]]
        ts = [(canon_hard_form(w, to_sejong44(t)), to_sejong44(t)) for w, t in row["trap_morphs"]]

        hf = contains_subseq(pf, tf)
        hc = contains_subseq(pc, tc)
        hs = contains_subseq(ps, ts)
        hit_f += int(hf)
        hit_c += int(hc)
        hit_s += int(hs)
        if not hs and row.get("alt_morphs"):
            alts = [(canon_hard_form(w, to_sejong44(t)), to_sejong44(t)) for w, t in row["alt_morphs"]]
            if contains_subseq(ps, alts):
                alt_hit += 1

        nhs = False
        if ns_preds is not None:
            nps = [
                (canon_hard_form(w, to_sejong44(t)), to_sejong44(t))
                for w, t, _, _ in ns_preds[idx]
                if canon_hard_form(w, to_sejong44(t))
            ]
            nhs = contains_subseq(nps, ts)
            ns_hit_s += int(nhs)

        pid = row.get("pair_id", "")
        if pid:
            st = pairs[pid]
            st[0] = st[0] & int(hs)
            st[1] = st[1] & int(nhs)
            if row.get("side") == "A":
                st[2] |= 1
            elif row.get("side") == "B":
                st[2] |= 2

    valid_pairs = [v for v in pairs.values() if v[2] == 3]
    pair_s = sum(v[0] for v in valid_pairs)
    ns_pair_s = sum(v[1] for v in valid_pairs)
    n = len(rows)
    p_tot = max(len(valid_pairs), 1)
    msg = (
        f"[KO-HARD-3000] SP: Form={100*hit_f/n:.2f}% Coarse={100*hit_c/n:.2f}% "
        f"S44={100*hit_s/n:.2f}% ({hit_s}/{n}) | PairS44={100*pair_s/p_tot:.2f}% ({pair_s}/{len(valid_pairs)}) "
        f"AltTrap={100*alt_hit/n:.2f}%"
    )
    if ns_preds is not None:
        msg += f" | NS: S44={100*ns_hit_s/n:.2f}% PairS44={100*ns_pair_s/p_tot:.2f}%"
    print(msg)


def main() -> None:
    ap = argparse.ArgumentParser(description="Evaluate BMO-ko or external JSONL predictions on public suites.")
    ap.add_argument("--bmo-bin", default="./bmo", help="Path to bmo CLI executable")
    ap.add_argument("--model-dir", default="./models", help="Directory containing bmo_lex.bin and bmo_model.bin")
    ap.add_argument("--typo", default="none", help="Typo recovery mode passed to bmo CLI (default: none)")
    ap.add_argument(
        "--suite",
        choices=["all", "gauntlet_300", "wild_hell_200", "domain_80", "coda_generalization", "ko_hard_3000"],
        default="all",
    )
    ap.add_argument("--preds-sp", type=Path, help="External SP prediction JSONL for single-suite scoring")
    ap.add_argument("--preds-ns", type=Path, help="External NS prediction JSONL for ko_hard_3000")
    args = ap.parse_args()

    if args.preds_ns is not None and args.preds_sp is None:
        raise SystemExit("--preds-ns requires --preds-sp")

    suites = (
        ["gauntlet_300", "wild_hell_200", "domain_80", "coda_generalization", "ko_hard_3000"]
        if args.suite == "all"
        else [args.suite]
    )

    for s in suites:
        rows = [json.loads(ln) for ln in (DATA_DIR / f"{s}.jsonl").read_text(encoding="utf-8").splitlines() if ln.strip()]
        if args.preds_sp is not None:
            if len(suites) != 1:
                raise SystemExit("--preds-sp requires a single --suite")
            sp_preds = load_pred_jsonl(args.preds_sp)
            if len(sp_preds) != len(rows):
                raise SystemExit(f"SP prediction line count mismatch for {s}: expected {len(rows)}, got {len(sp_preds)}")
            ns_preds = load_pred_jsonl(args.preds_ns) if args.preds_ns else None
            if ns_preds is not None and len(ns_preds) != len(rows):
                raise SystemExit(f"NS prediction line count mismatch for {s}: expected {len(rows)}, got {len(ns_preds)}")
        else:
            sp_preds = run_bmo_cli(args.bmo_bin, args.model_dir, [r["text"] for r in rows], typo_mode=args.typo)
            ns_preds = (
                run_bmo_cli(args.bmo_bin, args.model_dir, ["".join(r["text"].split()) for r in rows], typo_mode=args.typo)
                if s == "ko_hard_3000"
                else None
            )

        if s == "gauntlet_300":
            eval_labeled_suite("KO-GAUNTLET-300", rows, sp_preds)
        elif s == "domain_80":
            eval_labeled_suite("DOMAIN-80", rows, sp_preds)
        elif s == "wild_hell_200":
            eval_wild(rows, sp_preds)
        elif s == "coda_generalization":
            eval_coda(rows, sp_preds)
        elif s == "ko_hard_3000":
            eval_ko_hard(rows, sp_preds, ns_preds)


if __name__ == "__main__":
    main()
