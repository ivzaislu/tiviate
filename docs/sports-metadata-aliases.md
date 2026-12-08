# Offline sports metadata aliases

Phase 1: a separate bundled dictionary for exact guide artwork matching and competition detection. No new requests, no changes to score matching or provider identity merging. Club aliases are competition-scoped; country names are only expanded within explicitly identified international football competitions. Unknown and duplicate alias keys are not guessed. Gender/age markers are not stripped. Broad terms such as Liga, Real, Paris, and ambiguous continental Al Hilal/Al Nassr are intentionally not added.

Sources: selected names adapted from [Ultra TV SportMatching.kt](https://github.com/vantaflow/ultra-tv/blob/75667e20275950aaeaa6fd1369151aa854b2a6a8/android-native/app/src/main/kotlin/com/ultratv/tv/nativeapp/data/sport/SportMatching.kt), MIT, plus curated localized country/club names. The original license is retained in [third-party/ultra-tv-MIT.txt](third-party/ultra-tv-MIT.txt). This is not a license to redistribute sports provider data or crests.

The dictionary does not establish a provider ID and cannot create a fixture or a score. A future step may validate broader coverage against diagnostic reports and move data into a generated database.
