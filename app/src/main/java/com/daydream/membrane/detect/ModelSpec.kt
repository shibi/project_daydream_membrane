package com.daydream.membrane.detect

import android.content.Context
import org.json.JSONObject

/**
 * A detector model bundled in the APK.
 *
 * - [Format.SSD]: TFLite_Detection_PostProcess outputs (boxes, classes, scores, count), e.g.
 *   EfficientDet-Lite. Input uint8 0..255.
 * - [Format.YOLO]: Ultralytics export, one [1, 4 + classes (+32 mask coeffs), anchors] tensor
 *   with normalized cx, cy, w, h and per-class scores; NMS is done in the app. Input float 0..1.
 */
class ModelSpec(
    val id: String,
    val title: String,
    val format: Format,
    val modelPath: String,
    val labelsPath: String,
    val classes: Int,
    val license: String,
) {
    enum class Format { SSD, YOLO }

    companion object {
        const val DEFAULT_ID = "yoloe11s_lvis"

        private val EFFICIENTDET = ModelSpec(
            id = "efficientdet_lite0",
            title = "EfficientDet-Lite0 (80 COCO objects)",
            format = Format.SSD,
            modelPath = "efficientdet_lite0.tflite",
            labelsPath = "labels.txt",
            classes = 80,
            license = "Apache-2.0",
        )

        /** All models in the APK: EfficientDet plus everything under assets/models/<id>/. */
        fun all(context: Context): List<ModelSpec> {
            val list = mutableListOf<ModelSpec>()
            val dirs = context.assets.list("models").orEmpty().sorted()
            for (dir in dirs) {
                val files = context.assets.list("models/$dir").orEmpty()
                if ("model.tflite" !in files || "model.json" !in files) continue
                val json = JSONObject(context.assets.open("models/$dir/model.json").bufferedReader().use { it.readText() })
                list += ModelSpec(
                    id = json.optString("id", dir),
                    title = json.optString("title", dir),
                    format = if (json.optString("format") == "yolo") Format.YOLO else Format.SSD,
                    modelPath = "models/$dir/model.tflite",
                    labelsPath = "models/$dir/labels.txt",
                    classes = json.optInt("classes", 0),
                    license = json.optString("license", ""),
                )
            }
            // Preferred models first, EfficientDet last as the fallback.
            list.sortBy { if (it.id == DEFAULT_ID) 0 else 1 }
            list += EFFICIENTDET
            return list
        }

        fun find(context: Context, id: String?): ModelSpec {
            val all = all(context)
            return all.firstOrNull { it.id == id } ?: all.first()
        }
    }
}
