# Credential protection

The production Room database uses SQLCipher 4.12.0 with a random 256-bit passphrase wrapped with Android Keystore AES-GCM. This protects provider logins, MAC addresses, embedded credentials in cached URLs, and all other Room tables at rest. The passphrase envelope is in noBackupFilesDir. The original database is checkpointed and exported to an encrypted sibling; schema objects, counts and integrity are checked before atomic replacement. There is no plaintext fallback or destructive recovery on missing keys or failed export. Downgrading to a build without SQLCipher is not supported. The Android instrumentation test verifies a real Room database export; it needs a device/emulator, not Robolectric. Existing JSON backups are portable and are handled separately; database encryption alone does not encrypt previously exported backups, logs, DataStore or image caches. Existing plaintext disk blocks cannot be guaranteed erased on flash storage.

Dependency reference: https://github.com/sqlcipher/sqlcipher-android/tree/v4.12.0 ; export protocol: https://www.zetetic.net/sqlcipher/sqlcipher-api/#sqlcipher_export .

Before upgrading an existing installation, make a private backup. Verify migration on a disposable installation or emulator before trusting it with the only copy of a real catalogue. No APK assembled.

## Portable backup protection

New local and phone exports use an AES-256-GCM envelope, with a unique random salt and nonce, and PBKDF2-HMAC-SHA256 (600,000 iterations). The password is supplied on the TV, never stored in preferences or sent to the phone organiser. The existing JSON payload remains compatible and old format-1 files can be restored locally (not over the phone organiser). A wrong password or modified payload fails authentication before restore starts. Existing exported plaintext files must still be kept private or removed manually. Backup export keeps the original Tiviate scope (settings/playlists/channel preferences, not a full database image). Provider HTTP traffic, app memory, third-party API keys in DataStore, older backups and caches are outside the Room encryption scope. No guaranteed secure deletion from flash.

## FTS migration fix

On Android, `sqlcipher_export` copies virtual-table definitions and triggers directly to sqlite_schema. Querying `main.channel_fts` on the exporting connection failed before replacement of the original file. The migration now closes and reopens the encrypted staging database before checking schema, row counts, version and integrity. It rebuilds the external-content FTS4 index from channel records and checks its token index before atomic replacement. An Android instrumentation test verifies real channel search before and after encryption and after renaming a channel. Do not clear application data to recover from the earlier migration failure. The original database is retained if verification fails.
