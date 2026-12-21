"""Minimal example using the BMO-ko Python SDK."""

from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "bindings" / "python"))

from bmo import Analyzer  # noqa: E402


def main() -> None:
    model_dir = sys.argv[1] if len(sys.argv) > 1 else "./models"
    lib_path = sys.argv[2] if len(sys.argv) > 2 else None
    dict_path = ROOT / "examples" / "sample_user_dict.tsv"

    with Analyzer(model_dir=model_dir, lib_path=lib_path, user_dict=dict_path) as az:
        for sent in [
            "하늘을 나는 새가 보인다",
            "판교테크노밸린 출근길이 붐빈다",
            "서울역광장에서 국민건강보험공단 안내문을 읽었다",
        ]:
            toks = az.analyze(sent, decompound="mixed")
            formatted = " ".join(
                f"{t.form}/{t.pos}(+{t.position_increment},len={t.position_length})"
                for t in toks
            )
            print(f"{sent}\n  -> {formatted}")

        typo_sent = "어제 택배 보냇는데 아직도 안왓어용 너어무 늦당"
        typo_toks = az.analyze(typo_sent, typo="full")
        typo_fmt = " ".join(
            f"{t.form}/{t.pos}{'*' if t.typo_corrected else ''}" for t in typo_toks
        )
        print(f"{typo_sent} (typo=full)\n  -> {typo_fmt}")


if __name__ == "__main__":
    main()
