# AR Glass (project_daydream_membrane)

A hardware-accelerated Android app that shows the live camera feed, identifies the object at
the exact center of the view, and overlays a sci-fi HUD: a center reticle, brackets around the
target, a glowing leader line, and a translucent "Target Analysis" panel.

![HUD preview](docs/hud-preview.png)

*The preview above was rendered off-device with the app's real shaders and HUD layout code over a
still image; the label is what the bundled model actually returned for that image's center crop.*

## How it works

```
CameraX Preview ──► SurfaceTexture (OES, zero-copy) ──► GLES 3 renderer @ vsync (60 fps)
                                                         ├─ camera background (center-crop fill)
                                                         ├─ HUD shapes   (1 draw call, SDF + glow)
                                                         ├─ scan thumbnail (edge map from the same OES texture)
                                                         └─ HUD text     (1 draw call, glyph atlas)
CameraX ImageAnalysis (640x480 RGBA, KEEP_ONLY_LATEST)
   └─► detector thread @ ~12 Hz: rotate + center-crop into 320x320 (one Canvas draw)
        └─► LiteRT EfficientDet-Lite0 int8 (GPU delegate → NNAPI → XNNPACK CPU)
             └─► pick the box under the center ──► TargetTracker (smoothing, hysteresis, fade) on the GL thread
```

- **Rendering never waits on inference.** Detection runs on its own thread and hands results over
  through a volatile field; the GL thread interpolates the box and fades the HUD between results.
- **One GL pass per frame**: camera, shapes, thumbnail, overlay and text in five draws, no FBOs or
  blur passes. Glow comes from analytic signed-distance fields; text glow from a pre-blurred atlas channel.
- **No per-frame allocation** in the detector path (reused bitmaps and direct buffers) and the shape/text
  batches (preallocated arrays, orphaned stream VBOs).
- **No ARCore and no NDK.** Everything is Kotlin; native code comes only from LiteRT.

## Code map

| Path | What |
| --- | --- |
| `MainActivity.kt` | Permissions, GLSurfaceView (ES 3), CameraX binding, display rotation, camera FOV |
| `gl/CameraRenderer.kt` | The per-frame pass and timing |
| `gl/CameraQuad.kt` | OES texture shader: background + cyan edge-map "scan" thumbnail |
| `gl/ShapeGeometry.kt`, `gl/ShapeBatch.kt` | SDF primitives (chamfered box, stroke, line, ring with gaps, disc, arrow) |
| `gl/TextGeometry.kt`, `gl/TextBatch.kt` | Monospace glyph atlas with built-in glow |
| `hud/HudPainter.kt` | HUD layout in mockup units (1920x1080), scaled to the screen |
| `detect/ObjectDetector.kt` | LiteRT wrapper and delegate fallback |
| `detect/CenterAnalyzer.kt` | Throttling, center crop, center-object selection, coordinate mapping |
| `detect/TargetTracker.kt` | Smoothing between detections, label hysteresis, fade in/out |
| `detect/ObjectCatalog.kt` | Category and typical size per COCO class, distance estimate |

## Build

Requirements: Android Studio (Ladybug or newer) or the Android SDK with platform 35, JDK 17+.

```
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
adb install app/build/outputs/apk/debug/app-debug.apk
```

Min SDK 26 (Android 8.0), target SDK 35. The app runs in landscape.

## Model

`app/src/main/assets/efficientdet_lite0.tflite` is EfficientDet-Lite0 (int8, COCO, 320x320) with
built-in non-max suppression, from the TensorFlow Lite task-library model zoo (Apache 2.0).
`labels.txt` is its label map. It recognizes the 80 COCO object classes; anything else shows as
"SEARCHING". Swap in another detector with the same output signature to change what it knows.
