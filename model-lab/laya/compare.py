"""Offline next-action probe for test/loop's synthetic UI fixtures. No device controls."""
import hashlib
import os
from pathlib import Path
import statistics
import sys
import time

os.environ["HF_HUB_OFFLINE"] = "1"
import torch
import laya

# Operation definitions and input convention from Byun11/laya-android, src/serialization.py.
OPS = dict(CLICK="tap a UI element", LONG_PRESS="long-press a UI element",
           SCROLL_UP="scroll up", SCROLL_DOWN="scroll down", SCROLL_LEFT="scroll left",
           SCROLL_RIGHT="scroll right", OPEN_APP="launch an app by name",
           INPUT_TEXT="type text into the focused field", BACK="press the system back button",
           HOME="go to the home screen", WAIT="wait for the screen to update",
           DONE="the goal is complete; stop")
SHA = "4ffca5d9a75f4888dc029b1de1dc2d81b77944b69f6b22c93db5285a66262993"


def predict(agent, goal, app, history, candidates):
    state = dict(goal=goal, history=(["OPEN_APP " + app] + ["CLICK " + s for s in history if s])[-3:],
                 ui=[f"[{i}] {c}" for i, c in enumerate(candidates)])
    questions = {
        "operation": dict(type="choice", instructions="Which operation should be performed next?", criteria=OPS),
        "target": dict(type="choice", instructions="Which UI element should be targeted?",
                       criteria={str(i): c for i, c in enumerate(candidates)}),
    }
    start = time.perf_counter()
    answers = agent.system_one(state, questions, max_len=3072, head_max_len=1536)["answers"]
    ms = (time.perf_counter() - start) * 1000
    operation = answers["operation"]["choice"]
    target = candidates[int(answers["target"]["choice"])]
    if operation == "CLICK":
        action = "TAP " + target.rsplit(" (", 1)[0]
    elif operation == "INPUT_TEXT" and sum(c.endswith(" edit") for c in candidates) == 1:
        # The executor provides text and requires one identifiable editing field.
        field = next(c for c in candidates if c.endswith(" edit"))
        action = "TYPE " + field.rsplit(" (", 1)[0]
    else:
        action = operation
    return action, ms


def main():
    directory = Path(sys.argv[1]).resolve()
    with (directory / "model.safetensors").open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != SHA:
            raise ValueError("Unexpected checkpoint")
    torch.set_num_threads(4)
    agent = laya.load(str(directory), device="cpu")
    scores, times = [], []
    for line in (directory / "trials.tsv").read_text().splitlines():
        key, goal, app, history, expected, *candidates = line.split("\t")
        actual, ms = predict(agent, goal, app, history.split("|"), candidates)
        times.append(ms)
        scores.append(actual == expected)
        print("LAYA", key, actual, str(actual == expected).lower(), round(ms), sep="\t", flush=True)
    print(f"Correct {sum(scores)}/{len(scores)}, median {statistics.median(times):.1f} ms")


if __name__ == "__main__":
    main()
