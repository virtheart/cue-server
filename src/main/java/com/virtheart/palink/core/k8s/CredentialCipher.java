package com.virtheart.palink.core.k8s;

import com.virtheart.palink.core.sandbox.SandboxProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 集群凭据的加解密：AES-256-GCM，每次随机 12 字节 IV，密文形态 {@code base64(iv || ct || tag)}。
 *
 * <p>三个刻意的选择：
 * <ul>
 *   <li>显式写 {@code AES/GCM/NoPadding}。hutool 的 {@code SecureUtil.aes()} 没有 GCM 重载，
 *       32 字节密钥会退化成 AES/ECB/PKCS5Padding——无认证标签、相同明文相同密文。这条不能省。</li>
 *   <li>IV 每次重采样。GCM 重用 IV 等于直接泄露明文异或差。</li>
 *   <li>主密钥为空就拒绝构造。不做"开发期先明文"的降级——那种代码到上线那天还在。</li>
 * </ul>
 */
@Component
public class CredentialCipher {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private static final String ALGORITHM = "AES";

    /** GCM 标准 IV 长度，字节。 */
    private static final int IV_BYTES = 12;

    /** 认证标签长度，位。 */
    private static final int TAG_BITS = 128;

    /** 主密钥长度，字节（AES-256）。 */
    private static final int KEY_BYTES = 32;

    private final SecretKeySpec key;

    private final SecureRandom random = new SecureRandom();

    /**
     * @param properties 提供 {@code palink.sandbox.master-key}
     * @throws IllegalStateException 主密钥缺失、不是合法 base64、或解码后不是 32 字节
     */
    public CredentialCipher(SandboxProperties properties) {
        this.key = new SecretKeySpec(requireKey(properties.getMasterKey()), ALGORITHM);
    }

    private static byte[] requireKey(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            throw new IllegalStateException("palink.sandbox.master-key 未配置：集群凭据无法加密。"
                + "生成命令 openssl rand -base64 32，写进 .env 的 K8S_MASTER_KEY");
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(encoded.trim());
        }
        catch (IllegalArgumentException ex) {
            throw new IllegalStateException("palink.sandbox.master-key 不是合法 base64", ex);
        }
        if (raw.length != KEY_BYTES) {
            throw new IllegalStateException(
                "palink.sandbox.master-key 解码后必须是 " + KEY_BYTES + " 字节，当前 " + raw.length);
        }
        return raw;
    }

    /**
     * 加密。
     *
     * @param plain 明文（kubeconfig 原文），不得为 null
     * @return {@code base64(iv || ct || tag)}
     * @throws CipherFailure 明文为 null，或 JDK 的 AES/GCM provider 用不了（装配问题，不是数据问题）
     */
    public String encrypt(byte[] plain) {
        if (plain == null) {
            throw new CipherFailure(new IllegalArgumentException("明文为 null，无法加密"));
        }
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] body = cipher.doFinal(plain);
            byte[] out = new byte[iv.length + body.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(body, 0, out, iv.length, body.length);
            return Base64.getEncoder().encodeToString(out);
        }
        catch (GeneralSecurityException ex) {
            throw new CipherFailure(ex);
        }
    }

    /**
     * 解密并校验认证标签。
     *
     * @param cipherText {@link #encrypt(byte[])} 产出的串，不得为 null
     * @return 明文
     * @throws CipherFailure 密文为 null、base64 不合法、长度装不下 IV 与认证标签（不足
     *         {@code IV_BYTES + TAG_BITS/8} 字节）、密文被改写（认证标签对不上）、或密钥不匹配
     */
    public byte[] decrypt(String cipherText) {
        if (cipherText == null) {
            throw new CipherFailure(new IllegalArgumentException("密文为 null，无法解密"));
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(cipherText);
        }
        catch (IllegalArgumentException ex) {
            throw new CipherFailure(ex);
        }
        if (raw.length < IV_BYTES + TAG_BITS / 8) {
            throw new CipherFailure(new IllegalArgumentException("密文长度不足，装不下 IV 与认证标签"));
        }
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES));
            return cipher.doFinal(raw, IV_BYTES, raw.length - IV_BYTES);
        }
        catch (GeneralSecurityException ex) {
            throw new CipherFailure(ex);
        }
    }
}
