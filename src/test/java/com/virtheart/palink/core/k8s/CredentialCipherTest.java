package com.virtheart.palink.core.k8s;

import com.virtheart.palink.core.sandbox.SandboxProperties;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * kubeconfig 的加密做法只有一种是对的：显式 AES/GCM/NoPadding，每次随机 12 字节 IV，
 * 密文带 IV 与认证标签。
 *
 * <p>最容易被省掉的是"为什么不用 hutool 的 SecureUtil.aes()"——它没有 GCM 重载，
 * 传 32 字节密钥会退化成 AES/ECB/PKCS5Padding：没有认证标签（密文可被无声改写），
 * 而且相同明文产出相同密文（能被比较）。下面两条断言就是分别钉这两点的：
 * 「同一明文两次密文不同」排掉 ECB，「改一个字节必须解不开」排掉无 MAC。
 */
class CredentialCipherTest {

    private static final String KEY_32 = Base64.getEncoder().encodeToString(new byte[32]);

    private static CredentialCipher cipher(String base64Key) {
        SandboxProperties properties = new SandboxProperties();
        properties.setMasterKey(base64Key);
        return new CredentialCipher(properties);
    }

    @Test
    void 加解密往返一致() {
        CredentialCipher cipher = cipher(KEY_32);
        String plain = "apiVersion: v1\nkind: Config\n";

        assertThat(new String(cipher.decrypt(cipher.encrypt(plain.getBytes(StandardCharsets.UTF_8))),
            StandardCharsets.UTF_8)).isEqualTo(plain);
    }

    @Test
    void 同一明文两次加密的密文不同() {
        CredentialCipher cipher = cipher(KEY_32);
        byte[] plain = "same".getBytes(StandardCharsets.UTF_8);

        assertThat(cipher.encrypt(plain)).isNotEqualTo(cipher.encrypt(plain));
    }

    @Test
    void 密文被改一个字节就解不开() {
        CredentialCipher cipher = cipher(KEY_32);
        String cipherText = cipher.encrypt("kubeconfig".getBytes(StandardCharsets.UTF_8));
        byte[] raw = Base64.getDecoder().decode(cipherText);
        raw[raw.length - 1] ^= 0x01;

        assertThatThrownBy(() -> cipher.decrypt(Base64.getEncoder().encodeToString(raw)))
            .isInstanceOf(CipherFailure.class);
    }

    @Test
    void 主密钥不是32字节时拒绝构造() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);

        // 断言长度专属文案，不能只断 "32"："未配置"那条消息里也有 openssl rand -base64 32 这个 32，
        // 万一长度校验被并进"未配置"分支，只断 "32" 会因错误的原因通过。
        assertThatThrownBy(() -> cipher(shortKey)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("解码后必须是 32 字节");
    }

    @Test
    void 主密钥没配时拒绝工作而不是退回明文() {
        assertThatThrownBy(() -> cipher("")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher(null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 密文不是合法base64时报包装异常而不是裸IllegalArgumentException() {
        CredentialCipher cipher = cipher(KEY_32);

        assertThatThrownBy(() -> cipher.decrypt("!!!not base64!!!")).isInstanceOf(CipherFailure.class);
    }

    /**
     * 两个入口都不许冒裸 JDK 异常：调用方（Task 5 的客户端工厂）只 catch {@code CipherFailure}。
     * 列是 NOT NULL 不等于 Java 值非 null——记录查不到、Task 4 的校验顺序变了，都能把 null 递进来。
     */
    @Test
    void 入口传null时报包装异常而不是裸NPE与裸IllegalArgumentException() {
        CredentialCipher cipher = cipher(KEY_32);

        assertThatThrownBy(() -> cipher.decrypt(null)).isInstanceOf(CipherFailure.class);
        assertThatThrownBy(() -> cipher.encrypt(null)).isInstanceOf(CipherFailure.class);
    }
}
