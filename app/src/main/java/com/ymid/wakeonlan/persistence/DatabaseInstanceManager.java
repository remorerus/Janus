package com.ymid.wakeonlan.persistence;

import android.content.Context;
import android.util.Log;

import androidx.room.Room;

import net.zetetic.database.sqlcipher.SQLiteDatabase;
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory;

import java.io.File;
import java.io.RandomAccessFile;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;

import com.ymid.wakeonlan.crash.CrashReporter;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom1To2;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom2To3;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom3To4;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom4To5;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom5To6;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom6To7;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom7To8;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom8To9;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom9To10;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom10To11;
import com.ymid.wakeonlan.persistence.migrations.MigrationFrom11To12;

public class DatabaseInstanceManager {

    private static final String DB_NAME = "database-name";
    private static final String TAG = "DatabaseInstanceManager";

    private static AppDatabase INSTANCE;

    public static synchronized AppDatabase getInstance(final Context context) {
        if (INSTANCE == null) {
            // The app UI and :device_mirror process can initialize Room at the same
            // time. Serialize SQLCipher migration and key creation across processes.
            File lockPath = new File(context.getFilesDir(), "database-init.lock");
            try (RandomAccessFile lockFile = new RandomAccessFile(lockPath, "rw");
                 FileChannel channel = lockFile.getChannel();
                 FileLock ignored = channel.lock()) {
                CrashReporter.setOperation("database.load_sqlcipher");
                System.loadLibrary("sqlcipher");

                CrashReporter.setOperation("database.legacy_encryption_check");
                migrateToEncryptedIfNeeded(context);

                CrashReporter.setOperation("database.retrieve_keystore_passphrase");
                String passphrase = DatabaseKeyManager.getOrCreatePassphrase(context);
                byte[] passphraseBytes = passphrase.getBytes();

                SupportOpenHelperFactory factory = new SupportOpenHelperFactory(passphraseBytes);

                CrashReporter.setOperation("database.create_room_builder");
                INSTANCE = Room.databaseBuilder(context.getApplicationContext(), AppDatabase.class, DB_NAME)
                        .enableMultiInstanceInvalidation()
                        .openHelperFactory(factory)
                        .addMigrations(
                                new MigrationFrom1To2(),
                                new MigrationFrom2To3(),
                                new MigrationFrom3To4(),
                                new MigrationFrom4To5(),
                                new MigrationFrom5To6(),
                                new MigrationFrom6To7(),
                                new MigrationFrom7To8(),
                                new MigrationFrom8To9(),
                                new MigrationFrom9To10(),
                                new MigrationFrom10To11(),
                                new MigrationFrom11To12()
                        )
                        .build();
                CrashReporter.clearOperation();
            } catch (IOException failure) {
                throw new IllegalStateException("Could not acquire cross-process database initialization lock", failure);
            }
        }
        return INSTANCE;
    }

    private static void migrateToEncryptedIfNeeded(Context context) {
        File dbFile = context.getDatabasePath(DB_NAME);
        File tempFile = new File(dbFile.getParent(), DB_NAME + "_temp_encrypted");
        File backupFile = new File(dbFile.getParent(), DB_NAME + "_plaintext_backup");

        recoverInterruptedMigration(dbFile, tempFile, backupFile);

        if (!dbFile.exists()) return;

        if (isAlreadyEncrypted(dbFile)) {
            Log.d(TAG, "Database is already encrypted, skipping migration.");
            deleteIfExists(backupFile);
            return;
        }

        Log.i(TAG, "Plaintext database detected, encrypting...");
        CrashReporter.setOperation("database.encrypt_legacy_database");
        try {
            String passphrase = DatabaseKeyManager.getOrCreatePassphrase(context);
            deleteIfExists(tempFile);

            SQLiteDatabase plainDb = SQLiteDatabase.openOrCreateDatabase(
                    dbFile, "", null, null, null);
            try {
                plainDb.execSQL(String.format(
                        "ATTACH DATABASE '%s' AS encrypted KEY '%s'",
                        tempFile.getAbsolutePath(), passphrase));
                plainDb.execSQL("SELECT sqlcipher_export('encrypted')");
                plainDb.execSQL("DETACH DATABASE encrypted");
            } finally {
                plainDb.close();
            }

            if (!dbFile.renameTo(backupFile)) {
                throw new RuntimeException("Could not move plaintext database aside");
            }
            if (!tempFile.renameTo(dbFile)) {
                if (!backupFile.renameTo(dbFile)) {
                    Log.e(TAG, "Could not restore plaintext database from " + backupFile.getName());
                }
                throw new RuntimeException("Could not rename encrypted database");
            }
            deleteIfExists(backupFile);

            Log.i(TAG, "Database encryption migration completed successfully.");
        } catch (Exception e) {
            deleteIfExists(tempFile);
            Log.e(TAG, "Failed to encrypt existing database", e);
            throw new RuntimeException("Database encryption migration failed", e);
        }
    }

    private static void recoverInterruptedMigration(File dbFile, File tempFile, File backupFile) {
        if (dbFile.exists() || !backupFile.exists()) return;

        if (tempFile.exists() && tempFile.renameTo(dbFile)) {
            Log.w(TAG, "Recovered encrypted database from interrupted migration.");
        } else if (backupFile.renameTo(dbFile)) {
            Log.w(TAG, "Restored plaintext database after interrupted migration.");
        }
    }

    private static void deleteIfExists(File file) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not delete " + file.getName());
        }
    }

    private static boolean isAlreadyEncrypted(File dbFile) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(dbFile, "r")) {
            byte[] header = new byte[16];
            raf.read(header);
            String headerStr = new String(header);
            return !headerStr.startsWith("SQLite format 3");
        } catch (Exception e) {
            return false;
        }
    }
}
