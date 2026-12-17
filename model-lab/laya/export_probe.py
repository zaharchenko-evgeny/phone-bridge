"""Export a fixed-shape, logits-only Android probe and synthetic inputs. Run inside the model folder."""
import json
import hashlib
from compare import SHA, Path, predict, torch, laya
from onnxruntime.quantization import quantize_dynamic, QuantType

KEYS = ["input_ids", "attention_mask", "marker_pos", "marker_mask", "qtype"]
WIDTH = 208


class Policy(torch.nn.Module):
    def __init__(self, core):
        super().__init__()
        self.core = core

    def forward(self, ids, mask, pos, markers, kind):
        return self.core(ids, mask, pos, markers, kind)[0]


def expected_pair(expected, candidates):
    if expected.startswith("TYPE "):
        return [7, -1]  # INPUT_TEXT targets the already focused field.
    assert expected.startswith("TAP ")
    labels = [c.rsplit(" (", 1)[0] for c in candidates]
    return [0, labels.index(expected[4:])]


def export():
    with Path("model.safetensors").open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != SHA:
            raise ValueError("Unexpected checkpoint")
    torch.set_num_threads(4)
    torch.backends.mha.set_fastpath_enabled(False)
    agent = laya.load(str(Path.cwd()), device="cpu")
    infer = agent._forward
    probes = []

    def capture(batch):
        values = [batch[k] for k in KEYS]
        for i in (0, 1):
            length = values[i].shape[-1]
            if length > WIDTH:
                raise ValueError("Fixture exceeds fixed probe width")
            values[i] = torch.nn.functional.pad(values[i], (0, WIDTH - length))
        logits, act = infer(batch)
        probes.append((values, logits.argmax(-1).tolist()))
        return logits, act

    agent._forward = capture
    rows = []
    for line in Path("trials.tsv").read_text().splitlines():
        key, goal, app, history, expected, *candidates = line.split("\t")
        actual, _ = predict(agent, goal, app, history.split("|"), candidates)
        values, reference = probes[-1]
        rows.append(dict(key=key, reference=reference, expected=expected_pair(expected, candidates),
                         inputs={k: v.to(torch.long).flatten().tolist() for k, v in zip(KEYS, values)}))
    assert len(rows) == len(probes) and all(len(r["reference"]) == 2 for r in rows)
    Path("probes.json").write_text(json.dumps(rows))
    policy = Policy(agent.model).eval()
    with torch.no_grad():
        for values, reference in probes:
            assert policy(*values).argmax(-1).tolist() == reference
        torch.onnx.export(policy, tuple(probes[0][0]), "fixed.onnx", input_names=KEYS,
                          output_names=["logits"], opset_version=18, dynamo=False)
    quantize_dynamic("fixed.onnx", "policy.onnx", weight_type=QuantType.QInt8,
                     op_types_to_quantize=["MatMul", "Gather"])


if __name__ == "__main__":
    export()
