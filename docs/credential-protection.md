# Credential protection

The production Room database uses SQLCipher 4.12.0 with a random 256-bit passphrase wrapped with Android Keystore AES-GCM. This protects provider logins, MAC addresses, embedded credentials in cached URLs, and all other Room tables at rest. The passphrase envelope is in noBackupFilesDir. The original database is checkpointed and exported to an encrypted sibling; schema objects, counts and integrity are checked before atomic replacement. There is no plaintext fallback or destructive recovery on missing keys or failed export. Downgrading to a build without SQLCipher is not supported. The Android instrumentation test verifies a real Room database export; it needs a device/emulator, not Robolectric. Existing JSON backups are portable and are handled separately; database encryption alone does not encrypt previously exported backups, logs, DataStore or image caches. Existing plaintext disk blocks cannot be guaranteed erased on flash storage.

Dependency reference: https://github.com/sqlcipher/sqlcipher-android/tree/v4.12.0 ; export protocol: https://www.zetetic.net/sqlcipher/sqlcipher-api/#sqlcipher_export .

Before upgrading an existing installation, make a private backup. Verify migration on a disposable installation or emulator before trusting it with the only copy of a real catalogue. No APK assembled.
