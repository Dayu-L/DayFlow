package com.dayflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 学号 + 学校密码的本机存储（用于后台自动续期）。
 *
 * 密码本身不可逆地用不了——SSO 登录必须提交明文密码（AES 加密只是传输层），
 * 所以必须能还原。这里用 AndroidKeyStore 里的 AES-256-GCM 密钥加密后存
 * SharedPreferences：
 *   · 密钥不落盘、不出安全硬件（支持的机型上），应用卸载即失效；
 *   · 密文即使被 root 读走，换一台设备也解不开（密钥在里面）；
 *   · 从不上传、不写日志，退出登录时 clear() 一并删掉。
 *
 * 设备不支持 Keystore（极旧/异常 ROM）时 open() 返回 null，登录仍可用，
 * 只是不保存密码、后台不会自动续期。
 */
final class DdlCreds {

    private static final String PREF = "ddl_creds";
    private static final String KEY_ALIAS = "dayflow_ddl_creds";
    private static final String K_SID = "sid";
    private static final String K_PWD = "pwd";
    private static final int GCM_TAG_BITS = 128;

    private final SharedPreferences sp;
    private SecretKey key;

    private DdlCreds(Context ctx) {
        this.sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 打不开（Keystore 不可用）时返回 null。 */
    static DdlCreds open(Context ctx) {
        try {
            DdlCreds c = new DdlCreds(ctx);
            c.key = c.loadKey();
            return c.key == null ? null : c;
        } catch (Throwable t) {
            return null;
        }
    }

    boolean has() {
        return sp.contains(K_SID) && sp.contains(K_PWD);
    }

    String sid() {
        String v = decrypt(sp.getString(K_SID, ""));
        return v == null ? "" : v;
    }

    String password() {
        String v = decrypt(sp.getString(K_PWD, ""));
        return v == null ? "" : v;
    }

    void save(String sid, String pwd) {
        String es = encrypt(sid == null ? "" : sid);
        String ep = encrypt(pwd == null ? "" : pwd);
        if (es == null || ep == null) {
            return;
        }
        sp.edit().putString(K_SID, es).putString(K_PWD, ep).apply();
    }

    void clear() {
        sp.edit().remove(K_SID).remove(K_PWD).apply();
    }

    // ---------------------------------------------------------------- 加解密

    private SecretKey loadKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        java.security.KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    /** 返回 base64(iv) + "." + base64(密文)；失败返回 null。 */
    private String encrypt(String plain) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, randomIv()));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return b64(c.getIV()) + "." + b64(ct);
        } catch (Throwable t) {
            return null;
        }
    }

    private String decrypt(String enc) {
        if (enc == null || enc.isEmpty()) {
            return null;
        }
        int dot = enc.indexOf('.');
        if (dot <= 0) {
            return null;
        }
        try {
            byte[] iv = Base64.decode(enc.substring(0, dot), Base64.NO_WRAP);
            byte[] ct = Base64.decode(enc.substring(dot + 1), Base64.NO_WRAP);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(c.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            // 密钥被清（换机/恢复备份/用户清数据）时解不开：按没有保存处理
            return null;
        }
    }

    private byte[] randomIv() {
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        return iv;
    }

    private static String b64(byte[] b) {
        return Base64.encodeToString(b, Base64.NO_WRAP);
    }
}
