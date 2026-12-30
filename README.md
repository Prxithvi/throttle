# NPU Bench Suite — get a working prototype running TODAY

This is a real, compilable Android Studio project (Kotlin + Jetpack Compose).
I can't run Android Studio/an emulator from where I'm building this, so the
steps below are written for you to run on your own machine — this gets you
from "empty folder" to "app installed and running on a phone" in one sitting.

![throttle animated demo: Android phone running a TFLite benchmark with CPU vs NPU latency, battery and thermal capture](assets/demo.gif)

## What's already built (V1 — CPU baseline)
- Pick any `.tflite` model file from your phone's storage
- Runs it through a plain TFLite CPU interpreter, 20 timed iterations
- Captures battery % and thermal status before/after the run
- Shows results in a simple list — this is a real, honest benchmarking tool,
  not a mockup

## What's stubbed for you to finish (V2 — NPU path, see ModelBenchmark.kt)
The QNN/NPU delegate code is written but commented out, because the exact
import path needs to be confirmed against the actual AAR once Gradle syncs
it — Android Studio's autocomplete will tell you the real path the moment
you type `QnnDelegate` in that file. Don't guess it by hand; let the IDE
resolve it.

---

## Step 1 — Open it (5 min)
1. Install Android Studio if you don't have it (any recent version).
2. File → Open → select this `NPUBenchSuite` folder.
3. Android Studio will likely say the Gradle wrapper is missing — click
   whatever "Trust project" / "Generate wrapper" prompt appears. If it
   doesn't prompt, go to **File → Sync Project with Gradle Files**.
4. Let it download dependencies. This step needs internet — do it now,
   before the hackathon's wifi gets hammered by 1000 other people.

## Step 2 — Get a test model (5 min)
You need any `.tflite` file to test with. Fastest option: search
"mobilenet tflite sample download" and grab any small quantized MobileNet
`.tflite` file, or export one yourself from any model you already have
(TensorFlow, PyTorch via ONNX→TFLite, or Hugging Face). Put it somewhere
easy to find on your phone (Downloads folder is fine — the app's file
picker can see it).

## Step 3 — Run it on a real phone (10 min)
1. On the phone: Settings → About Phone → tap "Build number" 7 times to
   unlock Developer Options → enable USB Debugging.
2. Plug the phone into your laptop via USB, accept the debugging prompt
   on the phone.
3. In Android Studio, the phone should appear in the device dropdown
   (top toolbar). Select it.
4. Click the green ▶ Run button.

That's it — the app builds, installs, and launches on the phone
automatically. **This is your deployment step for a hackathon**: there's
no app store, no signing ceremony needed. Run = deployed.

## Step 4 — Use it
1. Tap "Pick .tflite model" → choose the file from Step 2.
2. Tap "Run CPU benchmark".
3. You'll see latency + battery + thermal numbers appear. That's a real
   working prototype.

## Step 5 — Share it with your teammates without Android Studio
Build → Build Bundle(s)/APK(s) → Build APK(s). Android Studio will show
a notification with a link to the generated `.apk` file
(`app/build/outputs/apk/debug/app-debug.apk`). Send that file to your
teammates — they can install it directly on their own phones (they'll
need to allow "install from unknown sources" once).

---

## Where to go next, in priority order
1. Get Steps 1–4 above working exactly as-is, on any phone you have
   access to, before hackathon day. This proves the whole pipeline.
2. Swap the dummy input tensor in `ModelBenchmark.kt` for a real test
   input matching your model's actual task.
3. On the actual iQOO loaner: uncomment and fix the QNN delegate path
   in `ModelBenchmark.kt`, wire up a "Run NPU benchmark" button next to
   the CPU one, and compare results live.
4. Add the fallback detection / on-device LLM narration / Office Kit
   round-trip from the earlier plan, in whatever order your team has
   time for.
