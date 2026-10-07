package com.virtheart.palink.core.k8s;

/**
 * 凭据加密或解密失败的包装。
 *
 * <p>调用方一律按"这条集群记录不可用"处理，不当作可重试的错误：
 * 解不开只有三种原因（密文被改、主密钥换了、库里存的是明文），加密失败则来自 JDK provider，
 * 重试哪种都治不了。
 */
public class CipherFailure extends RuntimeException {

    public CipherFailure(Throwable cause) {
        super("集群凭据加解密失败", cause);
    }
}
