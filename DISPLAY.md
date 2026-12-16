# Global display and Cool mode

Build using the existing Build PGPS4 APK workflow. It requires access to the original GGPS4 artifact and Bachata release downloads. The source archive has no prebuilt runtime or Gradle wrapper.

1. Open Graphics and tap **540p + Cool • All games**. Enable Real-Time FPS Counter. Exit and restart the game.
2. Check that the HUD reports **Surface 960x540** on two titles, including one with an old 1080p preference. This is the Android output buffer size. The core also gets a 960×540 internal request through its config. Only a GPU capture or core render-target logging can confirm the game's scene size. Existing XML patches remain unchanged.
3. Check the runtime log for PGPS4-FPS and ACTIVE with requested=30fps. FALLBACK or a JNI error means the cap is unconfirmed. Cool disables frame generation without erasing the saved mode. VBlank stays unchanged.
4. For higher FPS or timing problems, select Balanced and restart. The 540p output stays selected. To restore the original size, select your previous resolution separately. New installs default to 540p and Balanced.
5. Compare the same scene for ten minutes per mode from comparable starting temperatures, with matching brightness, charge state and driver. Compare FPS, frame time, heat and audio sync. A game already below 30 FPS may see little benefit from the cap.

Run python3 scripts/check_display.py on Linux with g++ for source wiring and an isolated timer check. It does not run Android, load the GPU core or measure thermal performance.
