package com.termux.app.ssh;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.security.keystore.UserNotAuthenticatedException;
import android.util.Base64;

import androidx.annotation.ChecksSdkIntAtLeast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Keeps SSH key passphrases (and VNC passwords) encrypted with a key held in the Android Keystore.
 *
 * Each secret is either:
 * <ul>
 * <li><b>locked</b>: encrypted with a key that only works for a few seconds after the user passed
 * a fingerprint, face or screen lock check. The app asks for it before each use.</li>
 * <li><b>unlocked</b>: encrypted with a device-bound key that needs no check. Needed for things
 * that run without a screen, such as SFTP servers in the system file picker.</li>
 * </ul>
 * The encrypted blobs live in the app's private shared preferences, never in the Termux home.
 * The Keystore key never leaves secure hardware where the device has it, so a copy of the
 * preferences file is useless on another device.
 */
public class SshSecretStore {

    private static final String PREFS = "ssh_secrets";
    private static final String KEY_LOCKED = "termux_app_secrets_locked";
    private static final String KEY_UNLOCKED = "termux_app_secrets";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final int AUTH_VALIDITY_SECONDS = 20;

    public interface UnlockCallback {
        void onUnlocked();
        void onFailed(@NonNull CharSequence reason);
    }

    private SshSecretStore() {}

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.M)
    public static boolean isSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M;
    }

    public static boolean has(@NonNull Context context, @NonNull String id) {
        return prefs(context).contains(id);
    }

    public static boolean isLocked(@NonNull Context context, @NonNull String id) {
        return prefs(context).getBoolean(id + ".locked", false);
    }

    /**
     * Encrypt and store. For a locked secret, call {@link #unlock} first: the Keystore refuses the
     * locked key until the user has just authenticated.
     */
    @RequiresApi(api = Build.VERSION_CODES.M)
    public static void put(@NonNull Context context, @NonNull String id, @NonNull String secret, boolean locked)
        throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(locked));
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
        byte[] blob = new byte[1 + iv.length + ct.length];
        blob[0] = (byte) iv.length;
        System.arraycopy(iv, 0, blob, 1, iv.length);
        System.arraycopy(ct, 0, blob, 1 + iv.length, ct.length);
        prefs(context).edit()
            .putString(id, Base64.encodeToString(blob, Base64.NO_WRAP))
            .putBoolean(id + ".locked", locked)
            .apply();
    }

    /**
     * Decrypt a stored secret, or null if there is none.
     *
     * @throws UserNotAuthenticatedException for a locked secret when {@link #unlock} has not just succeeded.
     */
    @Nullable
    @RequiresApi(api = Build.VERSION_CODES.M)
    public static String get(@NonNull Context context, @NonNull String id) throws GeneralSecurityException {
        String encoded = prefs(context).getString(id, null);
        if (encoded == null) return null;
        byte[] blob = Base64.decode(encoded, Base64.NO_WRAP);
        int ivLen = blob[0];
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(isLocked(context, id)), new GCMParameterSpec(128, blob, 1, ivLen));
        byte[] pt = cipher.doFinal(blob, 1 + ivLen, blob.length - 1 - ivLen);
        return new String(pt, StandardCharsets.UTF_8);
    }

    public static void delete(@NonNull Context context, @NonNull String id) {
        prefs(context).edit().remove(id).remove(id + ".locked").apply();
    }

    /** Whether the device has a fingerprint/face or a screen lock that can unlock locked secrets. */
    public static boolean canLock(@NonNull Context context) {
        return BiometricManager.from(context).canAuthenticate(authenticators()) == BiometricManager.BIOMETRIC_SUCCESS;
    }

    /** Ask for fingerprint, face or screen lock. Locked secrets can be used for a few seconds after. */
    public static void unlock(@NonNull FragmentActivity activity, @NonNull CharSequence title, @NonNull UnlockCallback callback) {
        BiometricPrompt prompt = new BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
            new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                    callback.onUnlocked();
                }

                @Override
                public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                    callback.onFailed(errString);
                }
            });
        BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(authenticators())
            .build();
        prompt.authenticate(info);
    }

    private static int authenticators() {
        // Strong biometrics together with the screen lock is only allowed from Android 11.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            return BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
        return BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
    }

    @NonNull
    @RequiresApi(api = Build.VERSION_CODES.M)
    private static SecretKey getOrCreateKey(boolean locked) throws GeneralSecurityException {
        String alias = locked ? KEY_LOCKED : KEY_UNLOCKED;
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        try {
            ks.load(null);
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException(e);
        }
        KeyStore.Entry entry = ks.getEntry(alias, null);
        if (entry instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) entry).getSecretKey();

        KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256);
        if (locked) {
            spec.setUserAuthenticationRequired(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                spec.setUserAuthenticationParameters(AUTH_VALIDITY_SECONDS,
                    KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL);
            } else {
                //noinspection deprecation
                spec.setUserAuthenticationValidityDurationSeconds(AUTH_VALIDITY_SECONDS);
            }
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        kg.init(spec.build());
        return kg.generateKey();
    }

    @NonNull
    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
