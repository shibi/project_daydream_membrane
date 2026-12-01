"""Exports the YOLO detectors used by the app to TFLite (float16 weights, float32 I/O).

Runs in GitHub Actions (.github/workflows/export-models.yml) because it needs PyTorch,
TensorFlow and the Ultralytics weights. Writes app/src/main/assets/models/<id>/ with
model.tflite, labels.txt and model.json.

Models (Ultralytics, AGPL-3.0):
  yolo11n   - YOLO11 nano, COCO 80 classes.
  yoloe11s  - YOLOE-11S open-vocabulary detector, with its vocabulary set to the 1,203
              LVIS classes (earphone, remote control, stapler, ...). The text embeddings
              are baked in at export time, so no text model runs on the phone.
"""
import json
import shutil
import sys
from pathlib import Path

import yaml
from ultralytics import YOLO, YOLOE
from ultralytics.utils import ROOT

OUT = Path(sys.argv[1] if len(sys.argv) > 1 else "app/src/main/assets/models")
IMGSZ = 320


def clean(name: str) -> str:
    return name.replace("_", " ").replace("(", "").replace(")", "").strip()


def write(model_id: str, title: str, tflite: str, names: list[str], fmt: str, note: str):
    d = OUT / model_id
    d.mkdir(parents=True, exist_ok=True)
    shutil.copy(tflite, d / "model.tflite")
    (d / "labels.txt").write_text("\n".join(names) + "\n")
    meta = {
        "id": model_id,
        "title": title,
        "format": fmt,
        "input": IMGSZ,
        "classes": len(names),
        "license": "AGPL-3.0 (Ultralytics)",
        "note": note,
    }
    (d / "model.json").write_text(json.dumps(meta, indent=2) + "\n")
    print(model_id, "->", d, (d / "model.tflite").stat().st_size, "bytes")


def export(model) -> str:
    # Pinned to Ultralytics 8.3.x (see workflow): its onnx2tf path writes a float16-weight
    # TFLite file that the GPU delegate runs natively. 8.4's "litert" path dropped FP16.
    path = Path(model.export(format="tflite", imgsz=IMGSZ, half=True))
    print("exported", path)
    if path.is_dir():
        found = sorted(path.rglob("*.tflite"), key=lambda p: p.stat().st_size)
        print("tflite files:", found)
        path = found[-1]
    return str(path)


def main():
    # YOLO11n, COCO.
    m = YOLO("yolo11n.pt")
    names = [clean(m.names[i]) for i in range(len(m.names))]
    write("yolo11n", "YOLO11n (80 COCO objects)", export(m), names, "yolo",
          "Fast and accurate on the 80 everyday COCO object types.")

    # YOLOE-11S with the LVIS vocabulary.
    lvis = yaml.safe_load((ROOT / "cfg/datasets/lvis.yaml").read_text())["names"]
    vocab = [clean(lvis[i]) for i in sorted(lvis)]
    m = YOLOE("yoloe-11s-seg.pt")
    m.set_classes(vocab, m.get_text_pe(vocab))
    write("yoloe11s_lvis", "YOLOE-11S (1,203 LVIS objects)", export(m), vocab, "yolo",
          "Open-vocabulary detector with a 1,203-object vocabulary (LVIS).")


if __name__ == "__main__":
    main()
