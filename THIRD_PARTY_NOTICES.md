# Third-party notices

Contour is licensed under the Apache License, Version 2.0 (see `LICENSE`). This file lists everything
Contour uses that someone else made: the libraries inside the app, code and knowledge it builds on, and the
tools used to build it. The app shows this file, `NOTICE` and `LICENSE` on its About & licences screen (at the
foot of the Library, and in the service menu).

Summary:
- Every library inside the app is licensed under the Apache License 2.0.
- The only code from other projects is a port of the WalkPlay protocol and coefficient maths from
  devicePEQ, licensed under 0BSD, and the TRN Black Pearl write sequence from FreeDSP-Studio, licensed under
  the MIT License (both in section 2).
- The app bundles Geom (SIL Open Font License 1.1) and the Discord symbol for the community invitation. See section 3.

## 1. Libraries inside the app (all Apache License 2.0)

These are the resolved release and cn runtime dependencies, including BOMs and platform variants.
R8 shrinks the shipped code. The Apache License 2.0 text is in `LICENSE`.

Kotlin and JetBrains, (c) JetBrains s.r.o. and contributors:
- org.jetbrains.kotlin (kotlin-stdlib, kotlin-stdlib-common) 2.4.20
- org.jetbrains.kotlinx (kotlinx-coroutines-core, kotlinx-coroutines-core-jvm) 1.11.0
- org.jetbrains.kotlinx:kotlinx-coroutines-android 1.9.0
- org.jetbrains.kotlinx (kotlinx-serialization-bom, kotlinx-serialization-core, kotlinx-serialization-core-jvm,
  kotlinx-serialization-json, kotlinx-serialization-json-jvm) 1.11.0
- org.jetbrains:annotations 23.0.0

Android Jetpack (AndroidX), (c) The Android Open Source Project:
- androidx.compose:compose-bom 2026.09.00
- androidx.compose.ui (ui, ui-android, ui-geometry, ui-geometry-android, ui-graphics, ui-graphics-android,
  ui-text, ui-text-android, ui-unit, ui-unit-android, ui-util, ui-util-android) 1.12.1
- androidx.compose.foundation (foundation, foundation-android, foundation-layout, foundation-layout-android) 1.12.1
- androidx.compose.animation (animation, animation-android, animation-core, animation-core-android) 1.12.1
- androidx.compose.runtime (runtime, runtime-android, runtime-annotation, runtime-annotation-android,
  runtime-retain, runtime-retain-android, runtime-saveable, runtime-saveable-android) 1.12.1
- androidx.compose.material3 (material3, material3-android) 1.4.0
- androidx.compose.material (material-ripple, material-ripple-android) 1.12.1
- androidx.compose.material (material-icons-core, material-icons-core-android, material-icons-extended,
  material-icons-extended-android) 1.7.8 (Material Icons by Google, the icons in the profile icon picker and
  the + and chevron icons)
- androidx.activity (activity, activity-ktx, activity-compose) 1.13.0
- androidx.lifecycle (lifecycle-common, lifecycle-common-java8, lifecycle-common-jvm, lifecycle-livedata-core,
  lifecycle-process, lifecycle-runtime, lifecycle-runtime-android, lifecycle-runtime-compose,
  lifecycle-runtime-compose-android, lifecycle-runtime-ktx, lifecycle-runtime-ktx-android, lifecycle-viewmodel,
  lifecycle-viewmodel-android, lifecycle-viewmodel-ktx, lifecycle-viewmodel-savedstate,
  lifecycle-viewmodel-savedstate-android) 2.11.0
- androidx.savedstate (savedstate, savedstate-android, savedstate-ktx, savedstate-compose, savedstate-compose-android) 1.4.0
- androidx.navigationevent (navigationevent, navigationevent-android, navigationevent-compose,
  navigationevent-compose-android) 1.0.0
- androidx.core (core, core-ktx) 1.19.0, androidx.core:core-viewtree 1.0.0
- androidx.arch.core (core-common, core-runtime) 2.2.0
- androidx.annotation (annotation, annotation-jvm) 1.10.0, androidx.annotation:annotation-experimental 1.4.1
- androidx.collection (collection, collection-jvm, collection-ktx) 1.5.0
- androidx.autofill:autofill 1.0.0
- androidx.concurrent:concurrent-futures 1.1.0
- androidx.customview:customview-poolingcontainer 1.0.0
- androidx.emoji2:emoji2 1.4.0
- androidx.graphics:graphics-path 1.0.1
- androidx.interpolator:interpolator 1.0.0
- androidx.profileinstaller:profileinstaller 1.4.0
- androidx.startup:startup-runtime 1.1.1
- androidx.tracing:tracing 1.2.0
- androidx.versionedparcelable:versionedparcelable 1.1.1
- androidx.window (window, window-core, window-core-android) 1.5.0

Other:
- com.google.guava:listenablefuture 1.0 (an empty placeholder artifact), (c) Google
- org.jspecify:jspecify 1.0.0, (c) the JSpecify authors

## 2. Code and knowledge Contour builds on

devicePEQ, https://github.com/jeromeof/devicePEQ, commit 0617f382e76629792a5933e6933e4b396a756a93.
The WalkPlay HID PEQ protocol and the biquad coefficient maths in
`android/family-walkplay/src/main/kotlin/io/github/chronosauros/contour/family/walkplay/WalkPlayWire.kt`,
`android/core-model/src/main/kotlin/io/github/chronosauros/contour/core/Q30Biquad.kt` and `research/protocol/walkplay.py`
are ports of devicePEQ's `walkplayHidHandler.js`. `research/protocol/devicepeq-ref/` keeps verbatim reference
copies of four devicePEQ files. devicePEQ is licensed under 0BSD:

    Copyright 2024 Jerome O'Flaherty (jerome.oflaherty@icloud.com)

    Permission to use, copy, modify, and/or distribute this software for any
    purpose with or without fee is hereby granted.

    THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES WITH
    REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF MERCHANTABILITY
    AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY SPECIAL, DIRECT,
    INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES WHATSOEVER RESULTING FROM
    LOSS OF USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR
    OTHER TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR
    PERFORMANCE OF THIS SOFTWARE.

The protocol was then checked on a real CrinEar Protocol Micro (captures in `research/protocol/`). It was not
taken from any vendor tool or SDK.

FreeDSP-Studio, https://github.com/EffectiveEquivalent/FreeDSP-Studio, commit 1b42f63. What was taken: the
write sequence and pacing of the TRN Black Pearl (WalkPlay scheme 16) from `write_bank` and its helpers in
`tools/app/src/dsp2.rs` - the band frame with length byte 0x21, 25 ms after each band, the coefficient commit,
the preamp, the two flash commands and their pauses. It is used in
`android/family-walkplay/src/main/kotlin/io/github/chronosauros/contour/family/walkplay/WalkPlayWire.kt` (`trnWriteSequence`) and was then
checked on a real TRN Black Pearl (`research/black-pearl-pc-2026-10-19/FINDINGS.md`). The FreeDSP Mini's read frames
and its band write (PEAK and both shelves), commit, pre-gain write, EQ save, offset save and their pacing were taken
from `tools/app/src/dsp2.rs` (`read_*`, `write_band`, `commit`, `write_preamp`, `write_bank`) at the same commit 1b42f63;
they are used in
`android/family-moondrop/src/main/kotlin/io/github/chronosauros/contour/family/moondrop/FreeDspMiniCodec.kt` and
`android/family-moondrop/src/main/kotlin/io/github/chronosauros/contour/family/moondrop/MiniSession.kt`.
FreeDSP-Studio is licensed under the MIT License:

    MIT License

    Copyright (c) 2026 EffectiveEquivalent

    Permission is hereby granted, free of charge, to any person obtaining a copy
    of this software and associated documentation files (the "Software"), to deal
    in the Software without restriction, including without limitation the rights
    to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
    copies of the Software, and to permit persons to whom the Software is
    furnished to do so, subject to the following conditions:

    The above copyright notice and this permission notice shall be included in all
    copies or substantial portions of the Software.

    THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
    IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
    FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
    AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
    LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
    OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
    SOFTWARE.

Nothing was taken from BlackPearlControl-Android (GPL).

Formulas and formats, no code copied:
- Audio EQ Cookbook by Robert Bristow-Johnson: the biquad formulas for the response graph.
- The Equalizer APO / AutoEQ parametric text format: Contour reads and writes it with its own parser.
- suwardhana, https://github.com/suwardhana/peq-project, and minhdaolesoez, https://github.com/minhdaolesoez/cayin-protocol: the commands and band layout of the Cayin RU3.
  Only facts were taken. No code or text of either repository is part of Contour.
- squig.link: Contour shows the preamp the same way, as a reference for users who know it.

## 3. Fonts, icons and images

- Website only, GitHub Sponsors and Ko-fi icons from [Simple Icons v14](https://github.com/simple-icons/simple-icons/tree/14.0.0), CC0 1.0. The respective owners retain their trademarks.

- Fonts: Geom 500, (c) 2022 The Geom Project Authors (https://github.com/ThanosPoulakidas/Geom), SIL Open
  Font License 1.1 (`OFL-Geom.txt`, shipped next to this file): the Soundblooms wordmark ("sound", the face,
  "blooms") and the word "by" at the foot of the Library (`android/app/src/main/res/font/geom_500.ttf`, the sfnt of the website's
  `docs/shared/fonts/geom-500.woff`). Everything else: on Pixel phones the app asks the system for its Google Sans font by name; elsewhere it
  uses the system sans-serif. Google Sans is not part of this project and is not distributed with it.
- Icons: Material Icons, from the AndroidX libraries in section 1 (Apache License 2.0).
- Example profiles created on first launch: general settings written for this project, part of it under the
  Apache License 2.0.
- The white Clyde symbol on the invitation to the Soundblooms community is a trademark of Discord Inc.
  Its [original artwork](https://cdn.prod.website-files.com/6257adef93867e50d84d30e2/66e3d7f4ef6498ac018f2c55_Symbol.svg)
  is subject to [Discord’s Brand Guidelines](https://discord.com/branding) and is excluded from the project's
  Apache License. Discord does not sponsor or endorse Contour.
- The launcher icon and other original graphics are drawn in code or as vector resources in this repo, under the
  project's Apache License 2.0.

## 4. Build and test tools (not inside the app)

- Gradle wrapper 9.7.1 (`android/gradlew`, `android/gradlew.bat`, `android/gradle/wrapper/gradle-wrapper.jar`,
  kept in this repo), (c) the original authors, Apache License 2.0
- Android Gradle Plugin 9.4.1 with D8 and R8, (c) Google, Apache License 2.0
- Kotlin Gradle plugin, Compose compiler plugin and serialization plugin 2.4.20, (c) JetBrains, Apache License 2.0
- kotlin-test 2.4.20 (Apache License 2.0), JUnit Jupiter 5.10.1 and JUnit Platform 1.10.1 (Eclipse Public
  License 2.0), opentest4j 1.3.0 and apiguardian-api 1.1.2 (Apache License 2.0): used by the parity test only,
  downloaded by Gradle, not distributed
- JDK 21 and the Android SDK: needed to build, not distributed

## 5. The website (`docs/`, not inside the app)

The project website at https://contoureq.app/ ships these files made by others:
- Google Sans Flex (latin subset), (c) Google, SIL Open Font License 1.1: the web font in `docs/shared/fonts/`
  and `docs/install/fonts/`, licence text in `OFL.txt` next to it.

The EQ curves on the website (`docs/shared/contour-dsp.js`) are drawn by this project's own code, a port of the
app's response maths, under the Apache License 2.0.

## 6. Trademarks

Google Play and the Google Play logo are trademarks of Google LLC. CrinEar, Protocol Micro, WalkPlay, Moondrop, Google, Pixel, Google Sans, Android and all other product names belong to
their owners. Contour is an unofficial project and is not affiliated with or endorsed by any of them. Names are
used only to say which hardware and formats Contour works with.
