package com.virtheart.palink.core.file;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 对象 key 与公有直链之间的唯一换算点。
 *
 * <p>RustFS 只能 path-style（{@code forcePathStyle(true)}），所以形状固定是
 * {@code {endpoint}/{bucket}/{key}}。这段拼法原先住在 {@code FileServiceImpl} 的私有方法里，
 * 现在头像与列表也要展 URL，抽出来免得规则落第二份。
 */
@Component
public class ObjectUrl {

    private final String base;

    /**
     * 把 endpoint 与 bucket 定成一段不变的 base，之后每次换算只接 key。
     *
     * @param endpoint 服务地址，如 {@code https://oss.virtheart.com}；结尾的斜杠会被去掉，免得拼出双斜杠
     * @param bucket   桶名，path-style 下它是路径的第一段
     */
    public ObjectUrl(@Value("${rustfs.endpoint}") String endpoint, @Value("${rustfs.bucket}") String bucket) {
        String trimmed = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.base = trimmed + "/" + bucket;
    }

    /**
     * 把对象 key 展成可直接放进 img src 的公有地址。
     *
     * @param key 对象键，不含前导斜杠
     * @return path-style 直链
     */
    public String publicUrl(String key) {
        return base + "/" + key;
    }
}
