# Speech activity contract test

Use only a disposable AOSP emulator with no existing speech provider, the real Phone Bridge APK, an installed model and a compatible Clock. The fixture is a separate APK, never a dependency of Phone Bridge. It supplies one synthetic final result and performs no audio recognition.

1. With no provider installed, tap the microphone. Check **Voice input unavailable** and the keyboard fallback.
2. With Android SDK 36, a JDK and the standard Android debug keystore available, run `sh test/voice/build.sh`, then install `test/voice/build/fixture.apk` on that emulator only.
3. Allow Clock in **Apps**. Tap the microphone once. The fixture returns “Set a timer for five minutes” to the requesting activity. Verify a fresh five-minute countdown in Clock and the timer request acknowledgement. Stop the test timer.
4. Disable Clock and repeat. No timer should start. Uninstall `bridge.fixture.voice` immediately after testing.
5. The unit tests cover cancellation, blank and oversized responses, invalid characters, duplicate results and timeout. Test actual microphone quality, provider consent prompts and network behavior separately on a physical phone.
