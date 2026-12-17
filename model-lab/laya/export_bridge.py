"""Export Laya Android for Phone Bridge: a dynamic-shape INT8 ONNX policy, a compact tokenizer and golden vectors.

Needs the pinned packages from README.md plus onnx-ir==1.2.0. Run from the model folder (the one with model.safetensors):
    .venv/bin/python -I ../../model-lab/laya/export_bridge.py
Outputs go to ./bridge: policy.onnx, tokenizer.bin, golden.json.
"""
import hashlib
import json
import struct
from pathlib import Path

import torch
import laya
import onnx
from onnxruntime.quantization import quantize_dynamic, QuantType
from onnxruntime.quantization import matmul_nbits_quantizer as nbits

SHA = "4ffca5d9a75f4888dc029b1de1dc2d81b77944b69f6b22c93db5285a66262993"
KEYS = ["input_ids", "attention_mask", "marker_pos", "marker_mask", "qtype"]
# Operation definitions and questions from Byun11/laya-android, src/serialization.py.
OPS = dict(CLICK="tap a UI element", LONG_PRESS="long-press a UI element",
           SCROLL_UP="scroll up", SCROLL_DOWN="scroll down", SCROLL_LEFT="scroll left",
           SCROLL_RIGHT="scroll right", OPEN_APP="launch an app by name",
           INPUT_TEXT="type text into the focused field", BACK="press the system back button",
           HOME="go to the home screen", WAIT="wait for the screen to update",
           DONE="the goal is complete; stop")
Q_OP = "Which operation should be performed next?"
Q_TARGET = "Which UI element should be targeted?"


class Policy(torch.nn.Module):
    def __init__(self, core):
        super().__init__()
        self.core = core

    def forward(self, ids, mask, pos, markers, kind):
        return self.core(ids, mask, pos, markers, kind)[0]


def tokenizer_bin(tok, out: Path):
    """Vocabulary in id order, then merges as (left id, right id, merged id) in rank order, then added tokens."""
    spec = json.loads(Path("tokenizer/tokenizer.json").read_text())
    model = spec["model"]
    assert model["type"] == "BPE" and model["byte_fallback"]
    vocab = model["vocab"]
    tokens = [None] * len(vocab)
    for t, i in vocab.items():
        tokens[i] = t
    assert all(t is not None for t in tokens)
    merges = []
    for m in model["merges"]:
        a, b = m if isinstance(m, list) else m.split(" ", 1)
        merges.append((vocab[a], vocab[b], vocab[a + b]))
    added = [(a["id"], a["content"]) for a in spec["added_tokens"]]
    with out.open("wb") as f:
        f.write(b"LAYATOK1")
        f.write(struct.pack("<I", len(tokens)))
        for t in tokens:
            data = t.encode("utf-8")
            f.write(struct.pack("<H", len(data)) + data)
        f.write(struct.pack("<I", len(merges)))
        f.write(b"".join(struct.pack("<iii", *m) for m in merges))
        f.write(struct.pack("<I", len(added)))
        for i, t in added:
            data = t.encode("utf-8")
            f.write(struct.pack("<iH", i, len(data)) + data)
        ids = [tok.cls_token_id, tok.sep_token_id, tok.mask_token_id, tok.pad_token_id]
        f.write(struct.pack("<4i", *ids))


def cases():
    """Goal, history, candidate labels: synthetic screens in several languages and with awkward characters."""
    rows = []
    for line in Path("trials.tsv").read_text().splitlines():
        key, goal, app, history, expected, *candidates = line.split("\t")
        hist = (["OPEN_APP " + app] + ["CLICK " + s for s in history.split("|") if s])[-3:]
        rows.append((key, goal, hist, candidates))
    rows += [
        ("quotes", 'search for "Marienplatz" in Munich', ['INPUT_TEXT "Marienplatz"'],
         ['Search here (EditText) edit', 'Marienplatz\\Munich "Altstadt" (TextView)', "Restaurants (Button)", "Back (ImageButton)"]),
        ("german", "Öffne die Einstellungen für Bildschirm", [],
         ["Netzwerk & Internet (LinearLayout)", "Display (LinearLayout)", "Akku (LinearLayout)", "Töne (LinearLayout) on"]),
        ("emoji", "отправь 👍 в чат", ["CLICK Чат"], ["Сообщение (EditText) edit", "😀 Эмодзи (ImageButton)", "Отправить (ImageButton) disabled"]),
        ("spaces", "  two  spaces\tand tab\nnew line ", [], ["A  B (Button)", "- (View) scroll", " nbsp (Button)"]),
        ("cjk", "打开设置", [], ["设置 (TextView)", "显示 (Button) selected", "<mask> token (Button)", "<start_of_turn> (Button)"]),
    ]
    many = ["Item %d with a longer label for row %d (TextView)" % (i, i) for i in range(30)]
    rows.append(("many", "open item 27", [], many))
    return rows


def state_and_questions(goal, history, candidates):
    state = {"goal": goal, "history": history, "ui": ["[%d] %s" % (i, c) for i, c in enumerate(candidates)]}
    questions = {
        "operation": {"type": "choice", "instructions": Q_OP, "criteria": dict(OPS)},
        "target": {"type": "choice", "instructions": Q_TARGET, "criteria": {str(i): c for i, c in enumerate(candidates)}},
    }
    return state, questions


def main():
    with Path("model.safetensors").open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != SHA:
            raise ValueError("Unexpected checkpoint")
    out = Path("bridge")
    out.mkdir(exist_ok=True)
    torch.set_num_threads(4)
    torch.backends.mha.set_fastpath_enabled(False)
    agent = laya.load(str(Path.cwd()), device="cpu")
    tok = agent.tok
    tokenizer_bin(tok, out / "tokenizer.bin")

    infer = agent._forward
    batches = []

    def capture(batch):
        logits, act = infer(batch)
        batches.append(({k: batch[k].clone() for k in KEYS}, logits))
        return logits, act

    agent._forward = capture
    golden = {"tokens": [], "cases": []}
    texts = ["Hello world", " leading space", "trailing space ", "a  b   c", "Привет, мир! Найди «Марьенплац»",
             "Öffne Einstellungen", "tab\there", "line\nbreak\n\nparagraph", "👍🏽 emoji", "日本語のテキスト",
             '{"goal": "x", "ui": ["[0] OK (Button)"]}', "<unused0> and <2mass> inline", "", "▁already", "x" * 70,
             "Stoppuhr 00:00,00", "8:30 AM alarm (Button) selected", "ﬁ ligature ½ ㎏ composed é vs é"]
    for t in texts:
        golden["tokens"].append({"text": t, "ids": tok(t, add_special_tokens=False)["input_ids"]})
    for key, goal, history, candidates in cases():
        state, questions = state_and_questions(goal, history, candidates)
        result = agent.system_one(state, questions, max_len=3072, head_max_len=1536)
        batch, logits = batches[-1]
        rows = []
        for r in range(batch["input_ids"].shape[0]):
            n = int(batch["attention_mask"][r].sum())
            m = int(batch["marker_mask"][r].sum())
            rows.append({"ids": batch["input_ids"][r, :n].tolist(), "markers": batch["marker_pos"][r, :m].tolist(),
                         "qtype": int(batch["qtype"][r]), "logits": [round(float(x), 4) for x in logits[r, :m]]})
        answers = result["answers"]
        golden["cases"].append({"key": key, "goal": goal, "history": history, "candidates": candidates,
                                "operation": answers["operation"]["choice"], "target": answers["target"]["choice"],
                                "rows": rows})
    (out / "golden.json").write_text(json.dumps(golden, ensure_ascii=False))

    policy = Policy(agent.model).eval()
    sample = batches[0][0]
    with torch.no_grad():
        torch.onnx.export(policy, tuple(sample[k] for k in KEYS), str(out / "fixed.onnx"), input_names=KEYS,
                          output_names=["logits"], opset_version=18, dynamo=False,
                          dynamic_axes={"input_ids": {0: "rows", 1: "tokens"}, "attention_mask": {0: "rows", 1: "tokens"},
                                        "marker_pos": {0: "rows", 1: "markers"}, "marker_mask": {0: "rows", 1: "markers"},
                                        "qtype": {0: "rows"}, "logits": {0: "rows", 1: "markers"}})
    # Dynamic INT8 MatMul quantization also quantizes activations and changed 6 of 20 golden decisions.
    # Weight-only 8-bit blocks (MatMulNBits, int8 compute) and INT8 embeddings keep all 20.
    config = nbits.DefaultWeightOnlyQuantConfig(block_size=32, is_symmetric=True, bits=8, accuracy_level=4)
    quantizer = nbits.MatMulNBitsQuantizer(onnx.load(str(out / "fixed.onnx")), algo_config=config)
    quantizer.process()
    quantizer.model.save_model_to_file(str(out / "nbits.onnx"), use_external_data_format=False)
    quantize_dynamic(str(out / "nbits.onnx"), str(out / "policy.onnx"), weight_type=QuantType.QInt8,
                     op_types_to_quantize=["Gather"])
    (out / "nbits.onnx").unlink()
    for name in ("tokenizer.bin", "policy.onnx"):
        with (out / name).open("rb") as f:
            print(name, (out / name).stat().st_size, hashlib.file_digest(f, "sha256").hexdigest())


if __name__ == "__main__":
    main()
