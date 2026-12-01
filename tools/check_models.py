"""Prints input/output signatures of the exported models (run after export)."""
import sys
from pathlib import Path

from ai_edge_litert.interpreter import Interpreter

for p in sorted(Path(sys.argv[1]).glob("*/model.tflite")):
    i = Interpreter(model_path=str(p))
    i.allocate_tensors()
    print(p.parent.name)
    for d in i.get_input_details():
        print("  in ", d["name"], d["shape"].tolist(), d["dtype"].__name__)
    for d in i.get_output_details():
        print("  out", d["name"], d["shape"].tolist(), d["dtype"].__name__)
